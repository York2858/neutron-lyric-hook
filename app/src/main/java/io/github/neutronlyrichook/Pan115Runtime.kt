package io.github.neutronlyrichook

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun pan115Log(operation: String, error: Exception? = null) {
    val detail = when (error) {
        null -> ""
        is Pan115Exception -> " " + listOfNotNull(error.problem.name, error.code, error.stage?.name).joinToString("/")
        else -> " " + error.javaClass.simpleName
    }
    XposedBridge.log("NeutronLyricHook: [Pan115] $operation$detail")
}

internal fun pan115UserMessage(error: Exception) =
    if (error is Pan115Exception) error.message.orEmpty() else "115 操作失败"

internal object Pan115Runtime {
    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "Pan115 library").apply { isDaemon = true } }
    private val enrichExecutor = Executors.newSingleThreadExecutor { Thread(it, "Pan115 metadata").apply { isDaemon = true } }
    private val serviceEpoch = AtomicLong()
    @Volatile private var state: State? = null

    fun ensureStarted(context: Context) {
        val app = context.applicationContext
        val epoch = serviceEpoch.get()
        executor.execute { start(app, epoch, 0) }
    }

    private fun start(context: Context, epoch: Long, attempt: Int) {
        if (serviceEpoch.get() != epoch) return
        try {
            get(context).startIfNeeded()
        } catch (error: Exception) {
            if (error is Pan115Exception && error.problem == Pan115Problem.HOST_DATABASE && attempt < 5) {
                executor.schedule({ start(context, epoch, attempt + 1) }, 600, TimeUnit.MILLISECONDS)
            } else {
                pan115Log("代理或曲库初始化失败", error)
            }
        }
    }

    fun onServiceDestroy() {
        serviceEpoch.incrementAndGet()
        executor.execute { state?.stop() }
    }

    fun getCachedCoverFile(guid: Long): File? = state?.getCover(guid)
    fun getCachedEmbeddedLyrics(guid: Long): String? = state?.getLyrics(guid)
    fun getCachedComment(guid: Long): String? = state?.getCachedComment(guid)
    fun fetchComment(guid: Long): String? = state?.fetchComment(guid)
    fun getExternalLyrics(guid: Long): Pair<String, String>? = state?.getExternalLyrics(guid)
    fun getCodec(guid: Long): String? = state?.db?.fileByGuid(guid)?.metadata?.codec
    internal fun getAudioMeta(guid: Long): Pan115Metadata? = state?.db?.fileByGuid(guid)?.metadata
    fun loaded(): State? = state

    @Synchronized fun get(context: Context): State {
        state?.let { return it }
        return State(context.applicationContext).also { state = it }
    }

    internal class State(val context: Context) {
        val credentials = Pan115CredentialStore(context)
        val db = Pan115IndexDb(context)
        val client = Pan115Client(credentials)
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val metadataDir = File(context.cacheDir, "nlh-pan115-covers")
        private val enriching = ConcurrentHashMap.newKeySet<Long>()
        private val attemptedGuids = ConcurrentHashMap.newKeySet<Long>()
        private val failedCooldownMs = ConcurrentHashMap<Long, Long>()
        private val dirNameByGuid = ConcurrentHashMap<Long, String>()
        private val sourceNameByRootCid = ConcurrentHashMap<String, String>()
        private val sourceNameById = ConcurrentHashMap<Long, String>()
        private val metaCacheByGuid = ConcurrentHashMap<Long, Pan115CachedMeta>()
        private val knownTrackGuids = ConcurrentHashMap.newKeySet<Long>()
        private val loadingMeta = ConcurrentHashMap.newKeySet<Long>()
        private val lyricMemory = object : LinkedHashMap<Long, String>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?) = size > 32
        }
        private val commentMemory = object : LinkedHashMap<Long, String>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?) = size > 32
        }
        private val extLyricMemory = object : LinkedHashMap<Long, Triple<String, String, String>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Triple<String, String, String>>?) = size > 32
        }
        @Volatile var config = credentials.loadRuntime()
            private set
        @Volatile private var server: Pan115StreamServer? = null
        private var reconciled = false
        private val writer = Pan115LibraryWriter(context, db) {
            val current = config
            "http://127.0.0.1:${current.preferredPort}/p115/${current.streamSecret}/"
        }
        val sync = Pan115SyncManager(db, client, writer, executor, { main }, { requireServer() }, ::updateProtection,
            ::invalidateMetadata, ::saveMetadata, ::publishMetadata, ::updateDirectories, ::resetEnrichment)
        val uploads = Pan115UploadManager(context, db, client, sync::afterUpload)

        val port: Int? get() = server?.port
        fun hasLastDestination(): Boolean {
            val account = client.account()?.id ?: return false
            val saved = config
            return saved.lastUploadAccount == account && saved.lastUploadCid.isNotBlank() && saved.lastUploadPath.isNotBlank()
        }
        fun destination(): Pair<String, String> {
            val saved = config
            return if (saved.lastUploadAccount == client.account()?.id) saved.lastUploadCid to saved.lastUploadPath
                else "0" to "/"
        }

        fun startIfNeeded() {
            val sources = db.sources(true)
            for (source in db.sources()) updateDirectories(source, emptyList(), emptyList(), false)
            dirNameByGuid.putAll(db.allDirNames())
            knownTrackGuids.addAll(db.allTrackGuids())
            // Release Android SQLite handle during Neutron's native startup window;
            // SQLiteOpenHelper transparently reopens on first playback/UI/sync access.
            db.close()
            HookEntry.setPan115Sources(sources.map { it.id }.toIntArray())
            if (client.account() != null || sources.isNotEmpty()) requireServer(sources.isNotEmpty())
            if (sources.isNotEmpty() && !reconciled) {
                reconciled = true
                executor.schedule({
                    runCatching { sync.recover() }.onFailure { pan115Log("恢复曲库同步失败", it as? Exception) }
                }, 5, TimeUnit.SECONDS)
            }
        }

        @Synchronized fun setDestination(account: String, cid: String, path: String) {
            if (client.account()?.id != account) throw Pan115Exception(Pan115Problem.EXPIRED)
            val previous = config
            val next = Pan115RuntimeConfig(previous.streamSecret, previous.preferredPort, cid, path,
                account, previous.portMigrationPending)
            credentials.saveRuntime(next)
            config = next
        }

        @Synchronized private fun requireServer(hasSourcesOverride: Boolean? = null): Pan115StreamServer {
            server?.let {
                if (it.isListening) return it
                it.close()
                server = null
            }
            val previous = config
            val running = Pan115StreamServer.bind(previous.preferredPort, previous.streamSecret, db::findRoute, client,
                onPrefix = ::onPrefix, shouldSniff = ::shouldSniff)
            try {
                val hasSources = hasSourcesOverride ?: db.sources(true).isNotEmpty()
                val needsPortUpdate = previous.preferredPort != running.port || previous.portMigrationPending
                if (hasSources && needsPortUpdate) {
                    val pending = previous.withPort(previous.preferredPort, true)
                    credentials.saveRuntime(pending)
                    config = pending
                    writer.migratePort(previous.streamSecret, running.port)
                }
                if (needsPortUpdate) {
                    val next = previous.withPort(running.port, false)
                    credentials.saveRuntime(next)
                    config = next
                }
                running.start()
                server = running
                if (hasSources && needsPortUpdate) PlaybackStateStore.notifyExternalLibraryChanged()
                return running
            } catch (error: Exception) {
                running.close()
                throw error
            }
        }

        @Synchronized fun stop() {
            server?.close()
            server = null
            reconciled = false
        }

        private fun updateProtection() = HookEntry.setPan115Sources(db.sources(true).map { it.id }.toIntArray())

        fun ensureStreaming(): Boolean {
            if (client.account() == null) return false
            return runCatching { requireServer().isListening }
                .onFailure { pan115Log("分析代理启动失败", it as? Exception) }.getOrDefault(false)
        }

        fun hasSources(): Boolean = db.sources().isNotEmpty()
        fun isStreamingReady(): Boolean = client.account() != null &&
            server?.let { it.isListening && !it.hasExpiredSession } == true

        fun resolveDisplayDirName(dirGuid: Long?, rawPathOrName: String?): String? =
            dirGuid?.let(dirNameByGuid::get) ?: pan115DirectoryDisplayName(rawPathOrName, sourceNameByRootCid::get)

        fun sourceDisplayName(sourceGuid: Long): String? = sourceNameById[sourceGuid]

        fun isPan115Track(guid: Long): Boolean = guid in knownTrackGuids

        fun cachedMetadata(guid: Long, maybePan115: Boolean = false, loadIfMissing: Boolean = true): Pan115CachedMeta? {
            metaCacheByGuid[guid]?.let { return it }
            if (loadIfMissing && guid != 0L && (maybePan115 || isPan115Track(guid)) && loadingMeta.add(guid)) {
                executor.execute {
                    try {
                        if (metaCacheByGuid[guid] == null) {
                            db.fileByGuid(guid)?.let { publishMetadata(it, notifyPlayback = true) }
                        }
                    } catch (error: Exception) {
                        pan115Log("读取标签缓存失败", error)
                    } finally {
                        loadingMeta.remove(guid)
                    }
                }
            }
            return null
        }

        private fun updateDirectories(
            source: Pan115SourceRecord, changed: Collection<Pan115DirRecord>, removed: Collection<Long>, removing: Boolean
        ) {
            removed.forEach(dirNameByGuid::remove)
            changed.forEach { dirNameByGuid[it.guid] = it.name }
            if (removing) {
                sourceNameByRootCid.remove(source.rootCid)
                sourceNameById.remove(source.id.toLong())
            } else {
                sourceNameByRootCid[source.rootCid] = source.name
                sourceNameById[source.id.toLong()] = source.name
            }
        }

        private fun publishMetadata(file: Pan115FileRecord, notifyPlayback: Boolean) {
            val meta = file.cachedMeta()
            knownTrackGuids.add(meta.guid)
            metaCacheByGuid[meta.guid] = meta
            if (notifyPlayback) PlaybackStateStore.onPan115TrackEnriched(meta.guid, meta, getCover(meta.guid))
        }

        private fun resetEnrichment() {
            attemptedGuids.clear()
            failedCooldownMs.clear()
        }

        private fun shouldSniff(file: Pan115FileRecord): Boolean =
            file.guid !in attemptedGuids && file.guid !in enriching &&
                (failedCooldownMs[file.guid] ?: 0L) <= SystemClock.elapsedRealtime()

        private fun onPrefix(file: Pan115FileRecord, data: ByteArray) {
            if (!shouldSniff(file) || enriching.size >= 16 || !enriching.add(file.guid)) return
            enrichExecutor.execute {
                try {
                    val account = client.account()?.id ?: throw Pan115Exception(Pan115Problem.EXPIRED)
                    val version = client.accountVersion()
                    val stream = server ?: throw Pan115Exception(Pan115Problem.UNAVAILABLE)
                    val parsed = if (data.size.toLong() < minOf(file.size, PAN115_META_BYTES.toLong())) {
                        stream.readTags(file, account, Pan115Cancellation())
                    } else stream.parseTags(file, account, data)
                    executor.execute {
                        try {
                            client.checkGeneration(version, account)
                            if (sync.enrich(file, parsed)) {
                                attemptedGuids.add(file.guid)
                                failedCooldownMs.remove(file.guid)
                            }
                        } catch (error: Exception) {
                            markEnrichFailure(file.guid, error)
                        } finally {
                            enriching.remove(file.guid)
                        }
                    }
                } catch (error: Exception) {
                    markEnrichFailure(file.guid, error)
                    enriching.remove(file.guid)
                }
            }
        }

        private fun markEnrichFailure(guid: Long, error: Exception) {
            failedCooldownMs[guid] = SystemClock.elapsedRealtime() + 60_000L
            pan115Log("播放期间标签补全失败", error)
        }

        fun getCover(guid: Long): File? = cover(guid).takeIf { it.isFile }

        fun getLyrics(guid: Long): String? = synchronized(lyricMemory) {
            lyricMemory[guid] ?: runCatching {
                val file = lyrics(guid)
                if (file.length() !in 1..PAN115_META_BYTES.toLong()) null
                else file.readText().also { lyricMemory[guid] = it }
            }.getOrNull()
        }

        fun getCachedComment(guid: Long): String? = synchronized(commentMemory) {
            commentMemory[guid]?.takeIf { it.isNotEmpty() } ?: run {
                val file = commentFile(guid)
                if (!file.isFile) return null
                val text = runCatching {
                    if (file.length() > PAN115_META_BYTES.toLong()) "" else file.readText().trim()
                }.getOrDefault("")
                commentMemory[guid] = text
                text.takeIf { it.isNotEmpty() }
            }
        }

        fun fetchComment(guid: Long): String? {
            synchronized(commentMemory) {
                if (commentMemory.containsKey(guid)) return commentMemory[guid]?.takeIf { it.isNotEmpty() }
            }
            val diskFile = commentFile(guid)
            if (diskFile.isFile) return getCachedComment(guid)
            val record = runCatching { db.fileByGuid(guid) }.getOrNull() ?: return null
            val account = client.account()?.id ?: return null
            val stream = server ?: return null
            val parsed = runCatching { stream.readTags(record, account, Pan115Cancellation()) }.getOrNull() ?: return null
            val clean = parsed.comment?.trim().orEmpty()
            synchronized(commentMemory) { commentMemory[guid] = clean }
            runCatching {
                if (metadataDir.isDirectory || metadataDir.mkdirs()) {
                    saveAtomic(diskFile, clean.toByteArray(Charsets.UTF_8))
                }
            }
            return clean.takeIf { it.isNotEmpty() }
        }

        fun getExternalLyrics(guid: Long): Pair<String, String>? {
            val file = runCatching { db.fileByGuid(guid) }.getOrNull() ?: return null
            val stem = pan115StemKey(file.name)
            val best = runCatching { db.lyricsForTrack(file.sourceId, file.cid, stem) }.getOrNull()
                ?.maxWithOrNull(compareBy<Pan115LyricRecord>({ pan115LyricPriority(it.ext) }, { it.modified }))
            if (best == null) {
                synchronized(extLyricMemory) {
                    extLyricMemory[guid]?.takeIf { it.first.startsWith("pending|") }?.let {
                        return it.second to "115 外部歌词 (.${it.third})"
                    }
                }
                return null
            }
            val stamp = "${best.fileId}|${best.modified}|${best.size}|${best.ext}"
            synchronized(extLyricMemory) {
                extLyricMemory[guid]?.takeIf { it.first == stamp }?.let {
                    return it.second to "115 外部歌词 (.${it.third})"
                }
            }
            readCachedExternalLyrics(guid, stamp)?.let { cached ->
                synchronized(extLyricMemory) { extLyricMemory[guid] = Triple(stamp, cached, best.ext) }
                return cached to "115 外部歌词 (.${best.ext})"
            }
            val account = client.account()?.id ?: return null
            val bytes = runCatching {
                client.downloadSmallFile(best.pickCode, account, maxBytes = 2 * 1024 * 1024)
            }.onFailure { pan115Log("读取 115 外部歌词失败", it as? Exception) }.getOrNull() ?: return null
            val text = decodeLyricBytes(bytes).takeIf { it.isNotBlank() } ?: return null
            writeCachedExternalLyrics(guid, stamp, text, best.ext)
            return text to "115 外部歌词 (.${best.ext})"
        }

        fun saveExternalLyrics(guid: Long, text: String, ext: String, record: Pan115LyricRecord? = null) {
            val cleanExt = ext.lowercase().ifBlank { "lrc" }
            if (record != null) runCatching { db.upsertLyric(record) }
            val stamp = if (record != null) "${record.fileId}|${record.modified}|${record.size}|$cleanExt"
                else "pending|${System.currentTimeMillis()}|$cleanExt"
            writeCachedExternalLyrics(guid, stamp, text, cleanExt)
            PlaybackStateStore.refreshPan115Lyrics(guid)
        }

        private fun readCachedExternalLyrics(guid: Long, expectedStamp: String): String? = runCatching {
            val meta = extLyricsMeta(guid)
            val data = extLyrics(guid)
            if (!meta.isFile || !data.isFile || data.length() !in 1..(2L * 1024 * 1024)) return null
            if (meta.readText().trim() != expectedStamp) return null
            data.readText().takeIf { it.isNotBlank() }
        }.getOrNull()

        private fun writeCachedExternalLyrics(guid: Long, stamp: String, text: String, ext: String) {
            synchronized(extLyricMemory) { extLyricMemory[guid] = Triple(stamp, text, ext) }
            runCatching {
                if (!metadataDir.isDirectory && !metadataDir.mkdirs()) return
                saveAtomic(extLyrics(guid), text.toByteArray(Charsets.UTF_8))
                saveAtomic(extLyricsMeta(guid), stamp.toByteArray(Charsets.UTF_8))
            }
        }

        private fun saveAtomic(file: File, bytes: ByteArray) {
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
        }

        private fun decodeLyricBytes(bytes: ByteArray): String {
            if (bytes.size >= 2) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if (b0 == 0xFF && b1 == 0xFE) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                if (b0 == 0xFE && b1 == 0xFF) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
            if (bytes.size >= 3 && (bytes[0].toInt() and 0xFF) == 0xEF &&
                (bytes[1].toInt() and 0xFF) == 0xBB && (bytes[2].toInt() and 0xFF) == 0xBF
            ) {
                return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            }
            return String(bytes, Charsets.UTF_8)
        }

        private fun cover(guid: Long) = File(metadataDir, "$guid.img")
        private fun lyrics(guid: Long) = File(metadataDir, "$guid.lrc")
        private fun commentFile(guid: Long) = File(metadataDir, "$guid.cmt")
        private fun extLyrics(guid: Long) = File(metadataDir, "$guid.ext.lrc")
        private fun extLyricsMeta(guid: Long) = File(metadataDir, "$guid.ext.meta")

        private fun invalidateMetadata(guid: Long) {
            metaCacheByGuid.remove(guid)
            knownTrackGuids.remove(guid)
            attemptedGuids.remove(guid)
            failedCooldownMs.remove(guid)
            cover(guid).delete()
            synchronized(lyricMemory) {
                lyricMemory.remove(guid)
                lyrics(guid).delete()
            }
            synchronized(commentMemory) {
                commentMemory.remove(guid)
                commentFile(guid).delete()
            }
            synchronized(extLyricMemory) {
                extLyricMemory.remove(guid)
                extLyrics(guid).delete()
                extLyricsMeta(guid).delete()
            }
            QueueCoverRepository.invalidatePan115(guid)
        }

        private fun saveMetadata(guid: Long, parsed: Pan115ParsedMetadata) {
            if (parsed.cover == null && parsed.lyrics == null && parsed.comment == null) return
            if (!metadataDir.isDirectory && !metadataDir.mkdirs()) return
            parsed.cover?.takeIf(::imageBytes)?.let {
                saveAtomic(cover(guid), it)
                QueueCoverRepository.invalidatePan115(guid)
            }
            parsed.lyrics?.takeIf { it.isNotBlank() }?.let {
                synchronized(lyricMemory) {
                    saveAtomic(lyrics(guid), it.toByteArray())
                    lyricMemory[guid] = it
                }
                PlaybackStateStore.refreshPan115Lyrics(guid)
            }
            parsed.comment?.takeIf { it.isNotBlank() }?.let {
                synchronized(commentMemory) {
                    saveAtomic(commentFile(guid), it.toByteArray(Charsets.UTF_8))
                    commentMemory[guid] = it
                }
            }
        }

        private fun imageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            return (bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()) ||
                (bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.US_ASCII) == "PNG") ||
                (String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP")
        }
    }
}
