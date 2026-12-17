package io.github.neutronlyrichook

import android.app.ActivityManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.os.UserManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal object PrivateDatabaseBackup {
    private const val TAG = "NLH-DatabaseBackup"
    private const val WORK_DIR = "nlh-db-backup"
    private const val FORMAT = "neutron-private-sqlite"
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private val sqliteHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private val savedSuffixes = listOf("", "-wal", "-journal")
    private val allSuffixes = savedSuffixes + "-shm"
    private val excludedDirectories = setOf(WORK_DIR, "nlh-library", "code_cache", "lib", "shared_prefs")

    data class Database(val key: String, val source: File) {
        val label get() = displayName(key)
    }

    data class Entry(val key: String, val size: Long, val digest: String) {
        val label get() = displayName(key)
    }

    data class Import(val directory: File, val entries: List<Entry>)

    private fun displayName(key: String): String {
        val name = key.substringAfterLast('/')
        val module = name.startsWith("nlh-") || name == "neutron_lyric_ai_cache.db"
        val storage = if (key.startsWith("de/")) " · 设备存储" else ""
        return if (module) "$name · 模块$storage" else "$name · 中子 · ${key.substringAfter('/').substringBeforeLast('/')}$storage"
    }

    private fun roots(context: Context): Map<String, File> = mapOf(
        "ce" to context.dataDir.canonicalFile,
        "de" to context.createDeviceProtectedStorageContext().dataDir.canonicalFile
    )

    internal fun validKey(key: String): Boolean {
        val parts = key.split('/')
        return parts.size >= 2 && parts.first() in setOf("ce", "de") &&
            parts.none { it.isEmpty() || it == "." || it == ".." || it in excludedDirectories } &&
            key.none { it == '\\' || it == '\u0000' } &&
            allSuffixes.drop(1).none { key.endsWith(it) }
    }

    private fun target(roots: Map<String, File>, key: String): File {
        require(validKey(key)) { "备份中存在无效的数据库路径" }
        val root = roots.getValue(key.substringBefore('/'))
        val file = File(root, key.substringAfter('/'))
        require(file.absolutePath == file.canonicalPath) { "数据库路径经过链接，无法安全恢复" }
        return file
    }

    fun discover(context: Context): List<Database> = buildList {
        for ((storage, root) in roots(context)) {
            for (file in root.walkTopDown().onEnter {
                it.name !in excludedDirectories && it.absolutePath == it.canonicalPath
            }) {
                if (!file.isFile || file.absolutePath != file.canonicalPath) continue
                val key = "$storage/${file.relativeTo(root).invariantSeparatorsPath}"
                if (validKey(key) && isSqlite(file)) add(Database(key, file))
            }
        }
    }.sortedBy { it.key }

    private fun isSqlite(file: File): Boolean = runCatching {
        file.inputStream().use { input -> sqliteHeader.all { input.read() == it.toInt() } }
    }.getOrDefault(false)

    private fun work(context: Context): File =
        File(context.noBackupFilesDir, WORK_DIR).apply {
            if (!isDirectory && !mkdirs()) throw IOException("无法创建备份目录")
        }

    private fun newTemp(context: Context): File =
        Files.createTempDirectory(work(context).toPath(), "transfer-").toFile()

    private fun syncCopy(source: File, destination: File) {
        source.inputStream().use { input ->
            FileOutputStream(destination).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
    }

    private data class Stamp(val size: Long, val modified: Long)
    private fun stamp(file: File): Stamp? = if (file.exists()) Stamp(file.length(), file.lastModified()) else null
    private fun sidecar(database: File, suffix: String) = File(database.path + suffix)

    private fun snapshot(source: File, copy: File) {
        repeat(3) {
            val files = savedSuffixes.map { sidecar(source, it) }
            val before = files.map(::stamp)
            try {
                savedSuffixes.forEach { sidecar(copy, it).delete() }
                files.forEachIndexed { index, file ->
                    if (before[index] != null) syncCopy(file, sidecar(copy, savedSuffixes[index]))
                }
            } catch (error: IOException) {
                if (before == files.map(::stamp)) throw error
                return@repeat
            }
            if (before != files.map(::stamp)) return@repeat
            val identical = try {
                files.indices.all { index ->
                    before[index] == null || sha256(files[index]) == sha256(sidecar(copy, savedSuffixes[index]))
                }
            } catch (error: IOException) {
                if (before == files.map(::stamp)) throw error
                false
            }
            if (!identical || before != files.map(::stamp)) return@repeat

            SQLiteDatabase.openDatabase(
                copy.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ).use { db ->
                db.disableWriteAheadLogging()
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use {
                    check(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true)) {
                        "无法整理数据库日志"
                    }
                }
                checkIntegrity(db)
            }
            check(savedSuffixes.drop(1).none { sidecar(copy, it).length() > 0L }) { "数据库日志未合并" }
            return
        }
        throw IOException("数据库正在写入，请暂停播放或等待曲库扫描完成后再导出")
    }

    private fun verify(file: File) {
        require(isSqlite(file)) { "备份文件不是 SQLite 数据库" }
        SQLiteDatabase.openDatabase(
            file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        ).use(::checkIntegrity)
    }

    private fun checkIntegrity(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA quick_check", null).use {
            check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) { "数据库完整性校验失败" }
        }
    }

    private fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(bytes)
                if (size < 0) break
                hash.update(bytes, 0, size)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private fun manifest(entries: List<Entry>): ByteArray = JSONObject()
        .put("format", FORMAT).put("version", 1)
        .put("databases", JSONArray().apply {
            entries.forEach { entry ->
                put(JSONObject().put("key", entry.key).put("size", entry.size).put("sha256", entry.digest))
            }
        }).toString().toByteArray(Charsets.UTF_8)

    private fun parseManifest(bytes: ByteArray): List<Entry> {
        require(bytes.size <= MAX_MANIFEST_BYTES) { "备份清单过大" }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        require(json.getString("format") == FORMAT && json.getInt("version") == 1) { "不支持的数据库备份格式" }
        val array = json.getJSONArray("databases")
        val keys = hashSetOf<String>()
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            val entry = Entry(item.getString("key"), item.getLong("size"), item.getString("sha256"))
            require(validKey(entry.key) && keys.add(entry.key) && entry.size >= 100 && entry.digest.matches(Regex("[0-9a-f]{64}"))) {
                "备份清单中的数据库条目无效"
            }
            entry
        }.also { require(it.isNotEmpty()) { "备份包没有数据库" } }
    }

    private fun payload(index: Int) = "db-$index.sqlite"

    fun export(context: Context, databases: List<Database>, output: OutputStream) {
        require(databases.isNotEmpty())
        val directory = newTemp(context)
        try {
            val entries = databases.mapIndexed { index, database ->
                val copy = File(directory, payload(index))
                snapshot(database.source, copy)
                Entry(database.key, copy.length(), sha256(copy))
            }
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest(entries))
                zip.closeEntry()
                entries.indices.forEach { index ->
                    zip.putNextEntry(ZipEntry(payload(index)))
                    File(directory, payload(index)).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun copyBounded(input: InputStream, output: OutputStream, limit: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return total
            total += count
            require(total <= limit) { "备份条目大小与清单不符" }
            output.write(buffer, 0, count)
        }
    }

    fun inspect(context: Context, input: InputStream): Import {
        val directory = newTemp(context)
        try {
            return ZipInputStream(input).use { zip ->
                require(zip.nextEntry?.name == "manifest.json") { "请选择模块导出的数据库备份包" }
                val raw = java.io.ByteArrayOutputStream()
                copyBounded(zip, raw, MAX_MANIFEST_BYTES.toLong())
                val entries = parseManifest(raw.toByteArray())
                val roots = roots(context)
                entries.forEachIndexed { index, entry ->
                    target(roots, entry.key)
                    require(zip.nextEntry?.name == payload(index)) { "备份包缺少数据库条目" }
                    val copy = File(directory, payload(index))
                    require(entry.size <= directory.usableSpace) { "存储空间不足" }
                    copy.outputStream().use {
                        require(copyBounded(zip, it, entry.size) == entry.size) { "备份数据库不完整" }
                    }
                    require(sha256(copy) == entry.digest) { "备份数据库校验和不匹配" }
                    verify(copy)
                }
                require(zip.nextEntry == null) { "备份包含未知条目" }
                Import(directory, entries)
            }
        } catch (failure: Exception) {
            directory.deleteRecursively()
            throw failure
        }
    }

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use {
            it.write(bytes)
            it.fd.sync()
        }
        syncDirectory(requireNotNull(file.parentFile))
    }

    @Synchronized
    fun stage(context: Context, plan: Import, selected: List<Int>) {
        require(selected.isNotEmpty() && selected.distinct().size == selected.size)
        val pending = File(work(context), "pending")
        check(!pending.exists()) { "已有等待恢复的备份，请先完全退出并重新打开中子" }
        val staging = newTemp(context)
        try {
            val entries = selected.mapIndexed { newIndex, oldIndex ->
                val entry = plan.entries[oldIndex]
                syncCopy(File(plan.directory, payload(oldIndex)), File(staging, payload(newIndex)))
                entry
            }
            writeSynced(File(staging, "manifest.json"), manifest(entries))
            Files.move(staging.toPath(), pending.toPath(), ATOMIC_MOVE)
            syncDirectory(requireNotNull(pending.parentFile))
        } finally {
            staging.deleteRecursively()
        }
    }

    fun message(context: Context): String {
        val dir = work(context)
        return if (File(dir, "pending").exists()) {
            "有备份等待恢复。请完全退出中子（必要时在系统设置中强行停止），再重新打开。"
        } else File(dir, "result.txt").takeIf(File::isFile)?.readText().orEmpty()
    }

    private fun replace(source: File, destination: File) {
        val parent = requireNotNull(destination.parentFile)
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("无法创建数据库目录")
        val tmp = File.createTempFile(".nlh-restore-", ".tmp", parent)
        try {
            syncCopy(source, tmp)
            Files.move(tmp.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(parent)
        } finally {
            tmp.delete()
        }
    }

    private fun delete(file: File) {
        if (!file.exists()) return
        if (!file.delete()) throw IOException("无法清理数据库文件 ${file.name}")
        syncDirectory(requireNotNull(file.parentFile))
    }

    private fun rollback(backup: File, destinations: List<File>) {
        destinations.forEachIndexed { index, destination ->
            allSuffixes.forEach { suffix ->
                val original = File(backup, payload(index) + suffix)
                val file = sidecar(destination, suffix)
                if (original.isFile) replace(original, file) else delete(file)
            }
        }
    }

    /**
     * Called before Neutron's Application.attach. Never replace a live database.
     * The applying marker is durable before the first replacement, so an interrupted
     * startup restores all originals on the next attempt.
     */
    @Synchronized
    fun applyAtColdStart(context: Context) {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        val dir = File(context.noBackupFilesDir, WORK_DIR)
        val pending = File(dir, "pending")
        if (!pending.isDirectory) return
        if ((context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
                .orEmpty().any { it.uid == Process.myUid() && it.pid != Process.myPid() }) return

        val applying = File(pending, "applying")
        val committed = File(pending, "committed")
        val backup = File(pending, "rollback")
        val manifestFile = File(pending, "manifest.json")
        val result = File(dir, "result.txt")
        fun retire() {
            val retired = File(dir, "finished-${java.util.UUID.randomUUID()}")
            // Never delete files from a partially retired journal on the next startup.
            runCatching {
                Files.move(pending.toPath(), retired.toPath(), ATOMIC_MOVE)
                syncDirectory(dir)
                retired.deleteRecursively()
            }.onFailure { Log.w(TAG, "Unable to clean restored backup files", it) }
        }
        if (committed.isFile) {
            retire()
            return
        }
        var destinations: List<File> = emptyList()
        var opened = false
        try {
            val entries = parseManifest(manifestFile.readBytes())
            val roots = roots(context)
            destinations = entries.map { target(roots, it.key) }
            val targetPaths = destinations.flatMap { file -> allSuffixes.map { sidecar(file, it).absolutePath } }.toHashSet()
            opened = File("/proc/self/fd").listFiles().orEmpty().any { fd ->
                runCatching { File(Os.readlink(fd.path).removeSuffix(" (deleted)")).canonicalPath }.getOrNull() in targetPaths
            }
            if (opened && !applying.isFile) return
            check(!opened) { "数据库已打开，无法回滚" }
            if (applying.isFile) {
                rollback(backup, destinations)
                writeSynced(result, "上次恢复中断，已恢复原数据库。".toByteArray())
                writeSynced(committed, byteArrayOf(1))
                retire()
                return
            }

            entries.forEachIndexed { index, entry ->
                val source = File(pending, payload(index))
                require(source.length() == entry.size && sha256(source) == entry.digest) { "暂存备份校验失败" }
                val destination = destinations[index]
                require(!destination.exists() || isSqlite(destination)) { "目标文件不是 SQLite 数据库" }
                allSuffixes.forEach { suffix ->
                    val file = sidecar(destination, suffix)
                    require(file.canonicalPath == file.absolutePath) { "数据库文件经过链接" }
                }
            }

            if (backup.exists() && !backup.deleteRecursively()) throw IOException("无法清理上次的恢复暂存")
            if (!backup.mkdir()) throw IOException("无法备份现有数据库")
            destinations.forEachIndexed { index, file ->
                savedSuffixes.forEach { suffix ->
                    val original = sidecar(file, suffix)
                    if (original.isFile) syncCopy(original, File(backup, payload(index) + suffix))
                }
            }
            syncDirectory(backup)
            writeSynced(applying, byteArrayOf(1))
            destinations.forEachIndexed { index, file ->
                replace(File(pending, payload(index)), file)
                allSuffixes.drop(1).forEach { delete(sidecar(file, it)) }
            }
            writeSynced(result, "已恢复 ${entries.size} 个数据库。".toByteArray())
            writeSynced(committed, byteArrayOf(1))
            retire()
        } catch (failure: Exception) {
            Log.e(TAG, "Unable to restore database backup", failure)
            if (applying.isFile) {
                // Stop startup if rollback also fails; keep the originals for retry.
                if (opened || destinations.isEmpty()) throw failure
                rollback(backup, destinations)
            }
            writeSynced(result, "恢复失败，原数据库已保留。".toByteArray())
            writeSynced(committed, byteArrayOf(1))
            retire()
        }
    }
}
