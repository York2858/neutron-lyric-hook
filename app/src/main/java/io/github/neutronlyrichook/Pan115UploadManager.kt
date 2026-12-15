package io.github.neutronlyrichook

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

internal class Pan115UploadPlan(val files: List<Pan115UploadItem>, val directoryCount: Int, val bytes: Long)

internal class Pan115UploadManager(
    context: Context,
    private val db: Pan115IndexDb,
    private val client: Pan115Client,
    private val afterUpload: (String, Map<String, List<String>>) -> Unit
) {
    private val resolver = context.contentResolver
    private val preferences = context.getSharedPreferences("pan115_upload", Context.MODE_PRIVATE)
    var parallelism: Int
        get() = preferences.getInt("parallelism", 3).coerceIn(1, 4)
        set(value) { preferences.edit().putInt("parallelism", value.coerceIn(1, 4)).apply() }
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Pan115 upload").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicReference<Pan115Cancellation?>()
    private var recovered = false
    @Volatile private var status = Pan115UploadProgress()
    @Volatile private var meter: Pan115UploadMeter? = null
    val progress: Pan115UploadProgress get() = meter?.snapshot(status.total) ?: status

    val isRunning: Boolean get() = active.get() != null
    fun cancel() = active.get()?.cancel()

    fun fromPicker(
        intent: Intent, tree: Boolean, destination: String, accept: (Pan115UploadPlan) -> Unit, failed: (String) -> Unit
    ) {
        val account = client.account()?.id
        if (account == null || !pan115CidPattern.matches(destination)) {
            main.post { failed(Pan115Problem.EXPIRED.label) }
            return
        }
        val uris = (0 until (intent.clipData?.itemCount ?: 0)).mapNotNull { intent.clipData?.getItemAt(it)?.uri }
            .ifEmpty { listOfNotNull(intent.data) }.distinct()
        if (uris.isEmpty()) return
        val grant = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        for (uri in uris) if (grant != 0) runCatching { resolver.takePersistableUriPermission(uri, grant) }
        worker.execute {
            try {
                val files = if (tree) scanTree(uris.first(), account, destination)
                    else uris.mapNotNull { fileInfo(it, account, destination) }
                if (files.isEmpty()) {
                    main.post { failed("没有找到可上传的音频文件") }
                    return@execute
                }
                val paths = HashSet<List<String>>()
                files.forEach { file -> for (end in 1..file.directories.size) paths += file.directories.take(end) }
                val bytes = files.fold(0L) { size, file -> Math.addExact(size, file.size) }
                main.post { accept(Pan115UploadPlan(files, paths.size, bytes)) }
            } catch (error: Exception) {
                pan115Log("读取 SAF 目录失败", error)
                main.post { failed(pan115UserMessage(error)) }
            }
        }
    }

    fun fromLocalFile(
        file: File, destination: String, accept: (Pan115UploadPlan) -> Unit, failed: (String) -> Unit
    ) {
        val account = client.account()?.id
        if (account == null || !pan115CidPattern.matches(destination)) {
            main.post { failed(Pan115Problem.EXPIRED.label) }
            return
        }
        worker.execute {
            try {
                val plan = buildLocalFilePlan(file, account, destination, Uri.fromFile(file).toString())
                main.post { accept(plan) }
            } catch (error: Exception) {
                pan115Log("读取当前歌曲文件失败", error)
                main.post { failed(error.message?.takeIf { it.isNotBlank() } ?: pan115UserMessage(error)) }
            }
        }
    }

    fun fromLocalDirectory(
        dir: File, destination: String, accept: (Pan115UploadPlan) -> Unit, failed: (String) -> Unit
    ) {
        val account = client.account()?.id
        if (account == null || !pan115CidPattern.matches(destination)) {
            main.post { failed(Pan115Problem.EXPIRED.label) }
            return
        }
        worker.execute {
            try {
                val plan = buildLocalDirectoryPlan(dir, account, destination) { Uri.fromFile(it).toString() }
                main.post { accept(plan) }
            } catch (error: Exception) {
                pan115Log("读取当前歌曲所在文件夹失败", error)
                main.post { failed(error.message?.takeIf { it.isNotBlank() } ?: pan115UserMessage(error)) }
            }
        }
    }

    fun start(plan: Pan115UploadPlan, skip: Boolean, onDone: (String) -> Unit) = run(onDone) { account ->
        if (plan.files.any { it.accountId != account }) throw Pan115Exception(Pan115Problem.EXPIRED)
        db.addUploads(plan.files.map { it.copy(skipExisting = skip) })
    }

    fun retry(onDone: (String) -> Unit) = run(onDone) { account ->
        for (item in db.uploads(account, setOf(Pan115UploadState.FAILED))) {
            db.setUploadState(item.id, Pan115UploadState.PENDING)
        }
    }

    private fun run(onDone: (String) -> Unit, prepare: (String) -> Unit): Boolean {
        val cancel = Pan115Cancellation()
        if (!active.compareAndSet(null, cancel)) {
            main.post { onDone("已有 115 上传任务正在运行") }
            return false
        }
        status = Pan115UploadProgress(message = "正在准备")
        val limit = parallelism
        worker.execute {
            val account = client.account()?.id
            val touched = LinkedHashMap<String, List<String>>()
            val message = try {
                if (account == null) throw Pan115Exception(Pan115Problem.EXPIRED)
                if (!recovered) {
                    db.recoverUploads()
                    recovered = true
                }
                prepare(account)
                process(account, cancel, touched, limit)
            } catch (error: Exception) {
                pan115Log("上传队列结束", error)
                pan115UserMessage(error)
            }
            status = Pan115UploadProgress(progress.done, status.total, message)
            meter = null
            try {
                if (account != null) afterUpload(account, touched)
            } catch (error: Exception) {
                pan115Log("上传后刷新失败", error)
            } finally {
                active.compareAndSet(cancel, null)
            }
            main.post { onDone(message) }
        }
        return true
    }

    private class Listing(
        val folders: MutableMap<String, String>, val files: MutableSet<Pair<String, Long>>, val ancestors: List<String>
    )

    private fun process(
        account: String, cancel: Pan115Cancellation, touched: MutableMap<String, List<String>>, limit: Int
    ): String {
        val version = client.accountVersion()
        val cache = HashMap<String, Listing>()
        fun check() {
            cancel.check()
            client.checkGeneration(version, account)
        }
        fun load(cid: String): Listing = cache.getOrPut(cid) {
            var offset: Int? = 0
            var ancestors = listOf("0")
            val folders = HashMap<String, String>()
            val files = HashSet<Pair<String, Long>>()
            while (offset != null) {
                check()
                val page = client.listFiles(cid, offset, requireComplete = true, accountId = account, cancel = cancel)
                if (offset == 0) ancestors = (listOf("0") + page.path.map { it.id }).distinct().filter { it != cid }
                for (entry in page.entries) {
                    if (entry.isDirectory) folders.putIfAbsent(entry.name, entry.id)
                    else files += entry.name to entry.size
                }
                offset = page.nextOffset
            }
            Listing(folders, files, ancestors)
        }
        fun destination(item: Pan115UploadItem): Pair<String, List<String>> {
            var parent = item.rootCid
            val ancestorChain = load(parent).ancestors.toMutableList()
            for (directory in item.directories) {
                check()
                val parentListing = load(parent)
                val next = parentListing.folders[directory] ?: run {
                    val created = client.createFolder(parent, directory, account, cancel)
                    touched[parent] = ancestorChain.toList()
                    parentListing.folders[directory] = created.id
                    cache[created.id] = Listing(HashMap(), HashSet(), ancestorChain + parent)
                    created.id
                }
                ancestorChain += parent
                parent = next
            }
            return parent to ancestorChain
        }
        val items = db.uploads(account, setOf(Pan115UploadState.PENDING))
        if (items.isEmpty()) return "没有待上传的音频文件"
        var success = 0
        var instantCount = 0
        var skipped = 0
        var failed = 0
        val stats = Pan115UploadMeter(minOf(limit, items.size), items.sumOf { it.size })
        status = status.copy(total = items.size)
        meter = stats
        fun failure(item: Pan115UploadItem, error: Exception) {
            db.setUploadState(item.id, Pan115UploadState.FAILED, pan115UserMessage(error))
            failed++
            stats.finish(item, Pan115UploadState.FAILED)
        }

        val batch = Pan115UploadBatch(limit, cancel)
        try {
            batch.use {
                for (item in items) {
                    batch.drainReady()
                    check()
                    db.setUploadState(item.id, Pan115UploadState.RUNNING)
                    try {
                        val (target, ancestorChain) = destination(item)
                        val listing = load(target)
                        val reservation = target to item.name
                        batch.awaitName(reservation)
                        val key = item.name to item.size
                        if (item.skipExisting && key in listing.files) {
                            skipped++
                            db.setUploadState(item.id, Pan115UploadState.SKIPPED)
                            stats.finish(item, Pan115UploadState.SKIPPED)
                            continue
                        }
                        stats.begin(item)
                        val uri = Uri.parse(item.uri)
                        val started = System.nanoTime()
                        val hashes = try {
                            open(uri).use { input -> Pan115UploadProtocol.hashes(input, item.size, ::check) }
                        } catch (_: java.io.IOException) {
                            throw Pan115Exception(Pan115Problem.LOCAL_FILE, stage = Pan115UploadStage.HASH)
                        }
                        val hashed = System.nanoTime()
                        stats.phase(item.id, Pan115UploadStage.WAITING)
                        batch.submit(reservation, send = {
                            check()
                            transfer(item, target, uri, hashes, stats, cancel, started, hashed)
                        }, complete = { result ->
                            result.fold(onSuccess = { instant ->
                                touched[target] = ancestorChain.toList()
                                listing.files += key
                                db.setUploadState(item.id, Pan115UploadState.DONE)
                                success++
                                if (instant) instantCount++
                                stats.finish(item, Pan115UploadState.DONE, instant)
                            }, onFailure = { failure(item, it as Exception) })
                        })
                    } catch (error: Exception) {
                        failure(item, error)
                        if (error is Pan115Exception && error.stopsPan115Upload()) {
                            batch.stop(error)
                            throw error
                        }
                    }
                }
            }
        } catch (error: Exception) {
            batch.checkActive()
            throw error
        }
        db.pruneUploads(account)
        return "上传 $success 首（秒传 $instantCount 首） · 跳过 $skipped 首 · 失败 $failed 首"
    }

    private fun transfer(
        item: Pan115UploadItem, target: String, uri: Uri, hashes: Pan115UploadHashes,
        stats: Pan115UploadMeter, cancel: Pan115Cancellation, started: Long, hashed: Long
    ): Boolean {
        var last = hashed
        val timing = StringBuilder("hash=${(hashed - started) / 1_000_000}ms")
        var phase = "queue"
        fun record() {
            val now = System.nanoTime()
            timing.append(" $phase=${(now - last) / 1_000_000}ms")
            last = now
        }
        try {
            return client.uploadFile(item.accountId, target, item.name, item.size, { open(uri) }, cancel, hashes,
                onStage = { stage ->
                    record()
                    phase = stage.name
                    stats.phase(item.id, stage)
                }) { position -> stats.sent(item.id, position) }
        } finally {
            record()
            pan115Log("upload bytes=${item.size} $timing")
        }
    }

    private fun fileInfo(uri: Uri, account: String, target: String): Pan115UploadItem? {
        val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
                cursor.getString(0).orEmpty() to if (cursor.isNull(1)) -1L else cursor.getLong(1)
            } ?: throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        if (!isPan115Audio(name)) return null
        val bytes = fileSize(uri, size)
        if (bytes <= 0) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        return Pan115UploadItem(accountId = account, rootCid = target, uri = uri.toString(), name = name,
            directories = emptyList(), size = bytes, skipExisting = true)
    }

    private fun scanTree(tree: Uri, account: String, target: String): List<Pan115UploadItem> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE)
        val name = resolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }?.takeIf { it.isNotBlank() }
            ?: throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        val todo = ArrayDeque<Pair<String, List<String>>>()
        todo.add(rootId to listOf(name))
        val seen = HashSet<String>()
        val files = ArrayList<Pan115UploadItem>()
        while (todo.isNotEmpty()) {
            val (id, path) = todo.removeFirst()
            if (!seen.add(id)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(0) ?: continue
                    val child = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        todo.add(documentId to path + child)
                    } else if (isPan115Audio(child)) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
                        val size = fileSize(uri, if (cursor.isNull(3)) -1L else cursor.getLong(3))
                        if (size <= 0) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
                        files += Pan115UploadItem(accountId = account, rootCid = target, uri = uri.toString(),
                            name = child, directories = path, size = size, skipExisting = true)
                    }
                }
            } ?: throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        }
        return files
    }

    private fun fileSize(uri: Uri, known: Long): Long {
        if (known >= 0) return known
        resolver.openAssetFileDescriptor(uri, "r")?.use { if (it.length >= 0) return it.length }
        return open(uri).use { input ->
            var size = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                size += read
            }
            size
        }
    }

    private fun open(uri: Uri): InputStream {
        if (uri.scheme == "file") {
            val path = uri.path?.takeIf { it.isNotBlank() } ?: throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            val file = File(path)
            if (!file.isFile) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            return FileInputStream(file)
        }
        return resolver.openInputStream(uri) ?: throw Pan115Exception(Pan115Problem.LOCAL_FILE)
    }

    internal companion object {
        private val forbiddenRoots = setOf("/", "/storage", "/storage/emulated", "/storage/emulated/0", "/sdcard")

        fun buildLocalFilePlan(file: File, account: String, target: String, uri: String): Pan115UploadPlan {
            if (!file.isFile || !file.canRead()) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            val name = file.name.trim()
            if (!isPan115Audio(name)) throw IllegalArgumentException("当前文件不是支持的音频格式")
            val size = file.length()
            if (size <= 0L) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            val item = Pan115UploadItem(
                accountId = account,
                rootCid = target,
                uri = uri,
                name = name,
                directories = emptyList(),
                size = size,
                skipExisting = true
            )
            return Pan115UploadPlan(listOf(item), 0, size)
        }

        fun buildLocalDirectoryPlan(
            dir: File,
            account: String,
            target: String,
            uriForFile: (File) -> String
        ): Pan115UploadPlan {
            if (!dir.isDirectory || !dir.canRead()) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            val canonicalRoot = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }.trimEnd('/', '\\')
            if (canonicalRoot.isEmpty() || canonicalRoot in forbiddenRoots) {
                throw IllegalArgumentException("不能直接上传存储根目录，请选择具体音乐文件夹")
            }
            val rootName = dir.name.trim()
            if (rootName.isBlank()) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
            val todo = ArrayDeque<Pair<File, List<String>>>()
            todo.add(dir to listOf(rootName))
            val seen = HashSet<String>()
            val files = ArrayList<Pan115UploadItem>()
            while (todo.isNotEmpty()) {
                val (current, relPath) = todo.removeFirst()
                val key = runCatching { current.canonicalPath }.getOrElse { current.absolutePath }
                if (!seen.add(key)) continue
                val children = current.listFiles()?.sortedBy { it.name.lowercase() } ?: continue
                for (child in children) {
                    val childName = child.name.trim()
                    if (childName.isBlank() || childName.startsWith('.')) continue
                    if (child.isDirectory) {
                        todo.add(child to (relPath + childName))
                    } else if (child.isFile && isPan115Audio(childName)) {
                        val size = child.length()
                        if (size <= 0L) continue
                        files += Pan115UploadItem(
                            accountId = account,
                            rootCid = target,
                            uri = uriForFile(child),
                            name = childName,
                            directories = relPath,
                            size = size,
                            skipExisting = true
                        )
                    }
                }
            }
            if (files.isEmpty()) throw IllegalArgumentException("当前文件夹中没有可上传的音频文件")
            val paths = HashSet<List<String>>()
            files.forEach { file -> for (end in 1..file.directories.size) paths += file.directories.take(end) }
            val bytes = files.fold(0L) { total, file -> Math.addExact(total, file.size) }
            return Pan115UploadPlan(files, paths.size, bytes)
        }
    }
}
