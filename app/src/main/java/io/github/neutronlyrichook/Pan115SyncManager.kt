package io.github.neutronlyrichook

import android.os.Handler
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

internal class Pan115SyncManager(
    private val db: Pan115IndexDb,
    private val client: Pan115Client,
    private val writer: Pan115LibraryWriter,
    private val executor: Executor,
    private val main: () -> Handler,
    private val ensureStreaming: () -> Pan115StreamServer,
    private val updateProtection: () -> Unit,
    private val invalidateMetadata: (Long) -> Unit,
    private val saveMetadata: (Long, Pan115ParsedMetadata) -> Unit,
    private val publishMetadata: (Pan115FileRecord, Boolean) -> Unit,
    private val updateDirectories: (Pan115SourceRecord, Collection<Pan115DirRecord>, Collection<Long>, Boolean) -> Unit,
    private val resetEnrichment: () -> Unit
) {
    private class Directory(
        val id: String, val names: List<String>, val route: String, val parent: Long, val existing: Pan115DirRecord? = null
    )

    private val cancellation = AtomicReference<Pan115Cancellation?>()
    @Volatile var progress = Pan115SyncProgress(0)
        private set

    val isRunning: Boolean get() = cancellation.get() != null
    fun cancel() = cancellation.get()?.cancel()

    fun createSource(cid: String, name: String, onDone: (String) -> Unit) {
        submit(0, onDone) { cancel ->
            val account = client.account() ?: throw Pan115Exception(Pan115Problem.EXPIRED)
            val label = name.trim().ifBlank { "115 网盘" }
            if (!pan115CidPattern.matches(cid) || db.sources(true).any { it.rootCid == cid }) {
                throw Pan115Exception(Pan115Problem.REJECTED)
            }
            ensureStreaming()
            val source = Pan115SourceRecord(writer.nextSourceId(), account.id, cid, label)
            val route = "r/$cid"
            val guid = writer.pathGuid(route)
            val root = Pan115DirRecord(source.id, cid, route, guid, guid, source.name)
            db.addSource(source, root)
            updateDirectories(source, listOf(root), emptyList(), false)
            updateProtection()
            writer.apply(source)
            try {
                scan(source, null, true, cancel, notify = false)
            } finally {
                PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
            }
        }
    }

    fun request(sourceId: Int, full: Boolean = false, localCid: String? = null, onDone: (String) -> Unit = {}) =
        submit(sourceId, onDone) { cancel -> scan(source(sourceId), localCid, full, cancel) }

    fun requestMany(sourceIds: List<Int>, full: Boolean, onDone: (String) -> Unit) =
        submit(sourceIds.first(), onDone) { cancel ->
            try {
                for (id in sourceIds) scan(source(id), null, full, cancel, notify = false)
            } finally {
                PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
            }
        }

    fun rename(id: Int, name: String, onDone: (String) -> Unit) = submit(id, onDone) {
        val current = source(id)
        val renamed = current.copy(name = name.trim().ifBlank { current.name })
        db.renameSource(renamed)
        updateDirectories(renamed, listOfNotNull(db.dir(id, renamed.rootCid)), emptyList(), false)
        ensureStreaming()
        writer.apply(renamed)
        PlaybackStateStore.notifyExternalLibraryChanged()
    }

    fun remove(id: Int, onDone: (String) -> Unit) = submit(id, onDone) {
        removeSource(source(id))
    }

    fun removeAccountSources(accountId: String, onDone: (String) -> Unit) = submit(0, onDone) {
        for (source in db.sources().filter { it.accountId == accountId }) removeSource(source)
    }

    private fun removeSource(source: Pan115SourceRecord) {
        ensureStreaming()
        val guids = db.files(source.id).map { it.guid }
        val dirs = db.dirs(source.id).map { it.guid }
        db.stageRemoval(source.id)
        updateDirectories(source, emptyList(), dirs, true)
        guids.filterNot(db::hasActiveGuid).forEach(invalidateMetadata)
        writer.apply(source)
        updateProtection()
        PlaybackStateStore.notifyExternalLibraryChanged()
    }

    fun recover() {
        var changed = false
        var recoverableError: Pan115Exception? = null
        for (source in db.sources(true)) {
            try {
                changed = writer.apply(source) || changed
            } catch (error: Exception) {
                if (error is Pan115Exception && error.problem == Pan115Problem.HOST_DATABASE) recoverableError = error
                else pan115Log("扫描记录恢复失败", error)
            }
        }
        updateProtection()
        if (changed) PlaybackStateStore.notifyExternalLibraryChanged()
        recoverableError?.let { throw it }
    }

    fun slowTags(id: Int, onDone: (String) -> Unit) = submit(id, onDone) { cancel ->
        resetEnrichment()
        val source = source(id)
        val version = client.accountVersion()
        val server = ensureStreaming()
        val files = db.files(id).filter {
            it.enrichState != PAN115_PARSED_TAGS_OK || it.metadata.durationMs <= 0 || it.metadata.sampleRate <= 0
        }
        var checked = 0
        try {
            for (file in files) {
                cancel.check()
                client.checkGeneration(version, source.accountId)
                val parsed = server.readTags(file, source.accountId, cancel)
                enrich(file, parsed, notify = false)
                progress = Pan115SyncProgress(id, tracks = ++checked, message = "读取标签 $checked/${files.size}")
                Thread.sleep(1000)
            }
        } finally {
            PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
        }
    }

    fun enrich(file: Pan115FileRecord, parsed: Pan115ParsedMetadata, notify: Boolean = true): Boolean {
        val current = db.fileByGuid(file.guid) ?: return false
        if (current.fileId != file.fileId || current.sourceId != file.sourceId || !sameContent(file, current)) return false
        if (notify && current.enrichState != PAN115_UNENRICHED) return false
        val source = source(current.sourceId)
        val tags = parsed.tags
        val state = if (tags.artist.isNotBlank() || tags.album.isNotBlank() || tags.title.isNotBlank() ||
            tags.durationMs > 0 && tags.codec.isNotBlank()) PAN115_PARSED_TAGS_OK else PAN115_PARSED_NO_TAGS
        val metadata = if (current.enrichState == PAN115_UNENRICHED && current.cid == source.rootCid &&
            current.metadata.album == source.name) current.metadata.copy(album = "") else current.metadata
        saveMetadata(file.guid, parsed)
        val updated = current.copy(metadata = metadata.withTags(tags), enriched = true, enrichState = state)
        db.stageEnriched(updated)
        publishMetadata(updated, state == PAN115_PARSED_TAGS_OK || parsed.cover != null || parsed.lyrics != null)
        writer.apply(source)
        if (notify) {
            PlaybackStateStore.notifyExternalLibraryChanged(
                reloadHost = !BpmAnalysis.deferHostReload(), immediate = false
            )
        }
        return true
    }

    fun afterUpload(account: String, touched: Map<String, List<String>>) {
        if (touched.isEmpty()) return
        executor.execute {
            var scanned = false
            for (source in db.sources().filter { it.accountId == account }) {
                val known = db.dirs(source.id).associateBy { it.cid }
                val selected = touched.entries.mapNotNull { (cid, ancestors) ->
                    known[cid] ?: ancestors.asReversed().firstNotNullOfOrNull(known::get)
                }.distinctBy { it.cid }.sortedBy { it.route.length }.fold(mutableListOf<Pan115DirRecord>()) { reduced, dir ->
                    if (reduced.none { dir.route.startsWith(it.route + "/") }) reduced.add(dir)
                    reduced
                }
                for (dir in selected) {
                    try {
                        scan(source, dir.cid, false, Pan115Cancellation(), notify = false)
                        scanned = true
                    } catch (error: Exception) {
                        pan115Log("上传后刷新失败", error)
                    }
                }
            }
            if (scanned) PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
        }
    }

    private fun scan(
        source: Pan115SourceRecord, localCid: String?, full: Boolean, cancel: Pan115Cancellation, notify: Boolean = true
    ) {
        ensureStreaming()
        val version = client.accountVersion()
        client.checkGeneration(version, source.accountId)
        val allDirs = db.dirs(source.id).associateBy { it.cid }
        val allFiles = db.files(source.id).associateBy { it.fileId }
        val existingFileGuids = allFiles.values.associate { it.guid to it.fileId }.toMutableMap()
        val existingDirGuids = allDirs.values.associate { it.guid to it.cid }.toMutableMap()
        fun stableGuid(existing: Long?, route: String, id: String, used: MutableMap<Long, String>): Long {
            existing?.let { return it }
            val pathGuid = writer.pathGuid(route)
            val guid = if (pathGuid !in used || used[pathGuid] == id) pathGuid
                else pan115Fnv64("${source.accountId}\u001f${source.id}\u001f$route\u001f$id")
            if (used[guid] != null && used[guid] != id) pan115Invalid()
            used[guid] = id
            return guid
        }
        val start = allDirs[localCid ?: source.rootCid]
        if (localCid != null && start == null) pan115Invalid()
        val root = "r/${source.rootCid}"
        val startRoute = start?.route ?: root
        val dirsByRoute = allDirs.values.associateBy { it.route }
        var path = root
        val startNames = if (startRoute == root) emptyList() else startRoute.removePrefix("$root/").split('/').map { segment ->
            path += "/$segment"
            dirsByRoute[path]?.name?.takeIf { it.isNotBlank() } ?: pan115DecodeSegment(segment)
        }
        val pending = ArrayDeque<Directory>()
        pending.add(Directory(start?.cid ?: source.rootCid, startNames, startRoute, start?.parent ?: 0, start))
        val discoveredDirs = LinkedHashMap<String, Pan115DirRecord>()
        val discoveredFiles = LinkedHashMap<String, Pan115FileRecord>()
        val discoveredLyrics = ArrayList<Pan115LyricRecord>()
        val claimedRoutes = HashSet<String>()
        val changedCovers = HashSet<Long>()
        val priority = Pan115Priority.BACKGROUND
        fun report(message: String) {
            progress = Pan115SyncProgress(source.id, discoveredDirs.size, discoveredFiles.size, message)
        }
        while (pending.isNotEmpty()) {
            cancel.check()
            client.checkGeneration(version, source.accountId)
            val directory = pending.removeFirst()
            val dirGuid = stableGuid(directory.existing?.guid ?: allDirs[directory.id]?.guid,
                directory.route, directory.id, existingDirGuids)
            val dir = Pan115DirRecord(source.id, directory.id, directory.route, dirGuid,
                directory.parent.takeIf { it != 0L } ?: dirGuid, directory.names.lastOrNull() ?: source.name)
            if (discoveredDirs.put(dir.cid, dir) != null) pan115Invalid()
            val allEntries = ArrayList<Pan115Entry>()
            val seen = HashSet<Pair<Boolean, String>>()
            var offset: Int? = 0
            var total: Int? = null
            while (offset != null) {
                cancel.check()
                val page = client.listFiles(dir.cid, offset, requireComplete = true, priority = priority,
                    accountId = source.accountId, cancel = cancel)
                if (offset == 0) total = page.total else if (page.total != total) pan115Invalid()
                for (entry in page.entries) if (!seen.add(entry.isDirectory to entry.id)) pan115Invalid()
                allEntries.addAll(page.entries)
                offset = page.nextOffset
            }
            if (total != null && allEntries.size != total) pan115Invalid()
            for (entry in allEntries) {
                if (!entry.isDirectory && isPan115Lyric(entry.name)) {
                    if (entry.size in 1..(2L * 1024 * 1024) && Regex("[A-Za-z0-9]+").matches(entry.pickCode)) {
                        val stem = pan115StemKey(entry.name)
                        if (stem.isNotEmpty()) {
                            discoveredLyrics += Pan115LyricRecord(
                                sourceId = source.id,
                                fileId = entry.id,
                                cid = dir.cid,
                                stemKey = stem,
                                name = entry.name,
                                ext = pan115Extension(entry.name),
                                pickCode = entry.pickCode,
                                size = entry.size,
                                modified = entry.modified
                            )
                        }
                    }
                    continue
                }
                if (!entry.isDirectory && !isPan115Audio(entry.name)) continue
                var route = dir.route + "/" + pan115RouteSegment(entry.name)
                if (!claimedRoutes.add(route)) {
                    val base = entry.name.substringBeforeLast('.')
                    val ext = entry.name.substringAfterLast('.', "")
                    val named = if (!entry.isDirectory && ext.isNotEmpty()) "$base (${entry.id}).$ext"
                        else "${entry.name} (${entry.id})"
                    route = dir.route + "/" + pan115RouteSegment(named)
                    if (!claimedRoutes.add(route)) pan115Invalid()
                }
                if (entry.isDirectory) {
                    pending.add(Directory(entry.id, directory.names + entry.name, route, dir.guid))
                    continue
                }
                val previous = allFiles[entry.id]
                val guid = stableGuid(previous?.guid, route, entry.id, existingFileGuids)
                val same = previous != null && previous.size == entry.size &&
                    if (previous.sha1.isNotEmpty() && entry.sha1.isNotEmpty()) previous.sha1.equals(entry.sha1, true)
                    else previous.modified == entry.modified && previous.pickCode == entry.pickCode
                val guess = Pan115MetadataParser.guess(entry.name, directory.names)
                val state = if (same) previous.enrichState else PAN115_UNENRICHED
                val enriched = state != PAN115_UNENRICHED
                val metadata = previous?.metadata?.takeIf { enriched } ?: guess
                if (!same) changedCovers += guid
                val file = Pan115FileRecord(source.id, entry.id, dir.cid, route, guid, dir.guid, entry.name, entry.pickCode,
                    entry.size, entry.modified, entry.sha1, metadata, enriched, state)
                if (discoveredFiles.put(file.fileId, file) != null) pan115Invalid()
            }
            report("正在扫描")
        }

        // A failed, partial or cancelled listing never produces deletion records.
        cancel.check()
        client.checkGeneration(version, source.accountId)
        fun inScope(path: String) = path == startRoute || path.startsWith("$startRoute/")
        val removedDirs = allDirs.values.filter { inScope(it.route) && it.cid !in discoveredDirs }.map { it.cid }
        val removedFiles = allFiles.values.filter { inScope(it.route) && it.fileId !in discoveredFiles }
        val changedDirs = discoveredDirs.values.filter { full || allDirs[it.cid] != it }
        val changedFiles = discoveredFiles.values.filter { full || allFiles[it.fileId] != it }
        report("正在写入中子曲库")
        changedCovers.forEach(invalidateMetadata)
        db.stageScan(source.id, changedDirs, changedFiles, removedDirs, removedFiles.map { it.fileId })
        removedFiles.map { it.guid }.filterNot(db::hasActiveGuid).forEach(invalidateMetadata)
        updateDirectories(source, changedDirs, removedDirs.mapNotNull { allDirs[it]?.guid }, false)
        changedFiles.forEach { publishMetadata(it, false) }
        db.replaceLyricsForDirs(source.id, discoveredDirs.keys, removedDirs, discoveredLyrics)
        writer.apply(source)
        if (notify) PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
        report("扫描完成")
    }

    private fun source(id: Int) = db.sources(true).firstOrNull { it.id == id }
        ?: throw Pan115Exception(Pan115Problem.INVALID_RESPONSE)

    private fun submit(id: Int, onDone: (String) -> Unit, work: (Pan115Cancellation) -> Unit): Boolean {
        val cancel = Pan115Cancellation()
        if (!cancellation.compareAndSet(null, cancel)) {
            main().post { onDone("已有 115 曲库任务正在运行") }
            return false
        }
        progress = Pan115SyncProgress(id, message = "正在准备")
        executor.execute {
            val message = try {
                cancel.check()
                work(cancel)
                if (progress.message == "扫描完成") "扫描完成 · ${progress.tracks} 首" else "115 曲库操作完成"
            } catch (error: Exception) {
                pan115Log("曲库操作结束", error)
                pan115UserMessage(error)
            } finally {
                cancellation.compareAndSet(cancel, null)
            }
            progress = progress.copy(message = message)
            main().post { onDone(message) }
        }
        return true
    }

    private fun sameContent(a: Pan115FileRecord, b: Pan115FileRecord) =
        a.pickCode == b.pickCode && a.size == b.size && a.modified == b.modified && a.sha1 == b.sha1
}

internal fun pan115RouteSegment(name: String) = when (name) {
    "." -> "%2E"
    ".." -> "%2E%2E"
    else -> pan115EncodeSegment(name)
}
