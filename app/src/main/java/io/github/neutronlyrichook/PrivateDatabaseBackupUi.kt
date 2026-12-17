package io.github.neutronlyrichook

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal object PrivateDatabaseBackupUi {
    private const val REQUEST_EXPORT = 0x4E44
    private const val REQUEST_IMPORT = 0x4E45
    private val exports = WeakHashMap<Activity, List<PrivateDatabaseBackup.Database>>()
    private val imports = WeakHashMap<Activity, Unit>()
    private val worker = Executors.newSingleThreadExecutor { job ->
        Thread(job, "NLH-DatabaseBackup").apply { isDaemon = true }
    }

    fun show(activity: Activity) {
        val status = runCatching { PrivateDatabaseBackup.message(activity) }.getOrElse { it.message.orEmpty() }
        val message = listOf(status, "包含中子和模块保存在中子私有目录中的 SQLite 数据库。")
            .filter { it.isNotBlank() }.joinToString("\n\n")
        showDialog(activity, "数据库备份与恢复", message) { panel, dialog ->
            panel.addOptions(listOf(
                panel.row("导出").apply {
                    setOnClickListener {
                        dialog.dismiss()
                        chooseExport(activity)
                    }
                },
                panel.row("导入").apply {
                    setOnClickListener {
                        dialog.dismiss()
                        chooseImport(activity)
                    }
                },
                panel.row("取消").apply { setOnClickListener { dialog.dismiss() } }
            ))
        }
    }

    private fun chooseExport(activity: Activity) {
        background(activity, { PrivateDatabaseBackup.discover(activity.applicationContext) }) { databases ->
            if (databases.isEmpty()) {
                message(activity, "没有发现可导出的数据库")
                return@background
            }
            choose(activity, "选择要导出的数据库", databases.map { it.label }, "选择保存位置") { indices ->
                val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                exports[activity] = indices.map(databases::get)
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip")
                    .putExtra(Intent.EXTRA_TITLE, "Neutron-数据库-$timestamp.zip")
                try {
                    activity.startActivityForResult(intent, REQUEST_EXPORT)
                } catch (error: Exception) {
                    exports.remove(activity)
                    message(activity, error.message ?: "无法打开文件选择器")
                }
            }
        }
    }

    private fun chooseImport(activity: Activity) {
        imports[activity] = Unit
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        try {
            activity.startActivityForResult(intent, REQUEST_IMPORT)
        } catch (error: Exception) {
            imports.remove(activity)
            message(activity, error.message ?: "无法打开文件选择器")
        }
    }

    fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK }
        when (requestCode) {
            REQUEST_EXPORT -> {
                val databases = exports.remove(activity)
                if (uri != null && databases != null) export(activity, uri, databases)
            }
            REQUEST_IMPORT -> {
                if (imports.remove(activity) != null && uri != null) inspect(activity, uri)
            }
            else -> return false
        }
        return true
    }

    private fun export(activity: Activity, uri: Uri, databases: List<PrivateDatabaseBackup.Database>) {
        val context = activity.applicationContext
        background(activity, {
            val archive = File.createTempFile("nlh-database-export-", ".zip", context.cacheDir)
            try {
                archive.outputStream().use { PrivateDatabaseBackup.export(context, databases, it) }
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("无法写入所选位置")
                output.use { target -> archive.inputStream().use { it.copyTo(target) } }
            } finally {
                archive.delete()
            }
        }) { message(activity, "已导出 ${databases.size} 个数据库") }
    }

    private fun inspect(activity: Activity, uri: Uri) {
        val context = activity.applicationContext
        background(
            activity,
            {
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取备份包")
                input.use { PrivateDatabaseBackup.inspect(context, it) }
            },
            onAbandoned = { backup -> worker.execute { backup.directory.deleteRecursively() } }
        ) { backup ->
            choose(
                activity, "选择要覆盖恢复的数据库", backup.entries.map { it.label }, "确认并暂存恢复",
                onCancel = { worker.execute { backup.directory.deleteRecursively() } }
            ) { indices ->
                background(activity, {
                    try {
                        PrivateDatabaseBackup.stage(context, backup, indices)
                    } finally {
                        backup.directory.deleteRecursively()
                    }
                }) {
                    message(activity, "已暂存 ${indices.size} 个库。完全退出并重新打开中子后，选中的本机库会被该备份替换。")
                }
            }
        }
    }

    private fun choose(
        activity: Activity,
        title: String,
        labels: List<String>,
        confirm: String,
        onCancel: () -> Unit = {},
        onSelected: (List<Int>) -> Unit
    ) {
        val checked = BooleanArray(labels.size) { true }
        var accepted = false
        showDialog(activity, title) { panel, dialog ->
            dialog.setOnDismissListener { if (!accepted) onCancel() }
            panel.addOptions(labels.mapIndexed { index, label ->
                panel.row(label, selected = true).apply {
                    setOnClickListener {
                        checked[index] = !checked[index]
                        panel.styleRow(this, label, checked[index], selectable = true)
                    }
                }
            })
            panel.addView(panel.row(confirm).apply {
                setOnClickListener {
                    val selected = checked.indices.filter { checked[it] }
                    if (selected.isEmpty()) {
                        Toast.makeText(activity, "请至少勾选一个数据库", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    accepted = true
                    dialog.dismiss()
                    onSelected(selected)
                }
            })
            panel.addView(panel.row("取消").apply { setOnClickListener { dialog.dismiss() } })
        }
    }

    private fun <T> background(
        activity: Activity,
        action: () -> T,
        onAbandoned: (T) -> Unit = {},
        onSuccess: (T) -> Unit
    ) {
        Toast.makeText(activity, "正在处理数据库…", Toast.LENGTH_SHORT).show()
        worker.execute {
            val result = runCatching(action)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) result.onSuccess(onAbandoned)
                else result.onSuccess(onSuccess).onFailure { message(activity, it.message ?: "操作失败") }
            }
        }
    }

    private fun message(activity: Activity, text: String) {
        showDialog(activity, "数据库备份与恢复", text) { panel, dialog ->
            panel.addView(panel.row("确定").apply { setOnClickListener { dialog.dismiss() } })
        }
    }

    private fun showDialog(
        activity: Activity,
        title: String,
        message: String? = null,
        content: (SettingsChoicePanel, Dialog) -> Unit
    ) {
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
        }
        val panel = SettingsChoicePanel(activity, HalcyonModuleAssets(activity), title, message)
        content(panel, dialog)
        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(166f / 255f)
            setGravity(Gravity.CENTER)
        }
        dialog.show()
        val metrics = activity.resources.displayMetrics
        val available = (metrics.widthPixels - (48 * metrics.density).roundToInt()).coerceAtLeast(1)
        val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val width = if (landscape) minOf(available, (420 * metrics.density).roundToInt()) else available
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
