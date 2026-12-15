package io.github.neutronlyrichook

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.WeakHashMap
import java.util.concurrent.Executors

internal object Pan115SettingsViews {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3) { Thread(it, "Pan115 settings").apply { isDaemon = true } }
    private class Destination(val account: String, val cid: String, val path: String)
    private val pickTargets = WeakHashMap<Activity, Destination>()
    private val handledPickerResults = WeakHashMap<Intent, Unit>()

    fun mount(activity: Activity, parent: LinearLayout, assets: HalcyonModuleAssets) {
        val page = column(activity)
        parent.addView(page)
        val waiting = label(activity, "正在加载 115 设置…", assets)
        page.addView(waiting)
        async(activity, { Pan115Runtime.get(activity) }, { state ->
            if (page.parent != null) {
                page.removeAllViews()
                Settings(activity, page, assets, state).build()
            }
        }, { waiting.text = it })
        Pan115Runtime.ensureStarted(activity)
    }

    fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_PAN115_PICK_FILES && requestCode != REQ_PAN115_PICK_FOLDER) return false
        if (data != null && handledPickerResults.put(data, Unit) != null) return true
        val picked = pickTargets.remove(activity)
        val state = Pan115Runtime.loaded()
        if (state != null && resultCode == Activity.RESULT_OK && data != null) {
            if (picked != null && state.client.account()?.id != picked.account) {
                toast(activity, Pan115Problem.EXPIRED.label)
                return true
            }
            val account = picked?.account ?: state.client.account()?.id
            if (account == null) {
                toast(activity, Pan115Problem.EXPIRED.label)
                return true
            }
            val (cid, pathname) = state.destination()
            val destination = picked?.cid ?: cid
            val path = picked?.path ?: pathname
            state.uploads.fromPicker(data, requestCode == REQ_PAN115_PICK_FOLDER, destination, { plan ->
                confirmUpload(activity, state, account, destination, path, plan)
            }, { toast(activity, it) })
        }
        return true
    }

    internal fun confirmUpload(
        activity: Activity,
        state: Pan115Runtime.State,
        account: String,
        destinationCid: String,
        destinationPath: String,
        plan: Pan115UploadPlan,
        sourceSummary: String? = null
    ) {
        if (!activity.usable()) return
        val checkbox = CheckBox(activity).apply { text = "跳过同名同大小文件"; isChecked = true }
        val stats = "${plan.files.size} 首音频 · ${plan.directoryCount} 个目录 · " +
            Formatter.formatFileSize(activity, plan.bytes)
        val details = buildString {
            append("目标目录：").append(destinationPath)
            if (!sourceSummary.isNullOrBlank()) append('\n').append(sourceSummary)
            append('\n').append(stats)
        }
        popupBuilder(activity).setTitle("确认上传到 115")
            .setMessage(details)
            .setView(checkbox).setNegativeButton("取消", null)
            .setPositiveButton("开始上传") { _, _ ->
                async(activity, { state.setDestination(account, destinationCid, destinationPath) }, {}, {})
                state.uploads.start(plan, checkbox.isChecked) { toast(activity, it) }
            }.showPopup()
    }

    fun showScanProgress(activity: Activity, sync: Pan115SyncManager) {
        val text = label(activity, "")
        val dialog = popupBuilder(activity).setTitle("115 曲库扫描").setView(text)
            .setNegativeButton("关闭", null).setNeutralButton("取消任务", null).showPopup()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { sync.cancel() }
        periodic(text) {
            val status = sync.progress
            text.text = "${status.message}\n${status.directories} 个目录 · ${status.tracks} 首音频"
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = sync.isRunning
        }
    }

    private class Settings(
        val activity: Activity, val page: LinearLayout, val assets: HalcyonModuleAssets, val state: Pan115Runtime.State
    ) {
        private lateinit var signedIn: TextView
        private lateinit var sources: LinearLayout

        fun build() {
            val auth = card("账号授权")
            signedIn = label(activity, "", assets)
            auth.addView(signedIn)
            action(auth, "导入 OpenList 令牌", click = ::importTokens)
            action(auth, "AppID 扫码授权", click = ::deviceAuth)
            action(auth, "退出 115 登录", textColor = 0xFFFF6B6B.toInt(), click = ::signOut)

            val library = card("网盘音乐源与扫描")
            action(library, "添加 115 音乐源") {
                browse("选择要扫描的目录") { folder, _ ->
                    prompt(activity, "音乐源名称", folder.name.ifBlank { "115 网盘" }) { name ->
                        state.sync.createSource(folder.id, name, ::complete)
                    }
                }
            }
            sources = column(activity)
            library.addView(sources)
            val scanning = label(activity, "", assets)
            library.addView(scanning)
            action(library, "取消扫描") { state.sync.cancel() }

            val upload = card("本地音频上传到 115")
            val destination = label(activity, "", assets)
            upload.addView(destination)
            action(upload, "上传当前歌曲") { uploadCurrent(folder = false) }
            action(upload, "上传当前歌曲所在文件夹") { uploadCurrent(folder = true) }
            action(upload, "选择本地音频文件") { pickWithDestination(tree = false) }
            action(upload, "选择本地文件夹") { pickWithDestination(tree = true) }
            action(upload, "更改默认上传目录") {
                val account = state.client.account()?.id ?: return@action toast(activity, "请先授权 115 网盘")
                browse("选择上传目录") { folder, path ->
                    async(activity, { state.setDestination(account, folder.id, path) }, {}, { toast(activity, it) })
                }
            }
            val parallel = label(activity, "", assets)
            fun refreshParallel() {
                parallel.text = "同时上传文件数 · ${state.uploads.parallelism}"
            }
            refreshParallel()
            upload.addView(parallel)
            parallel.setOnClickListener {
                popupBuilder(activity).setTitle("同时上传文件数（下次任务生效）")
                    .setItems((1..4).map { if (it == 3) "3 个（默认）" else "$it 个" }.toTypedArray()) { _, index ->
                        state.uploads.parallelism = index + 1
                        refreshParallel()
                    }.showPopup()
            }
            val uploading = UploadPanel(activity, assets)
            upload.addView(uploading)
            uploading.render(state.uploads.progress, state.uploads.isRunning)
            periodic(uploading, 100L) {
                if (uploading.isShown) uploading.render(state.uploads.progress, state.uploads.isRunning)
            }
            action(upload, "取消上传") { state.uploads.cancel() }
            action(upload, "重试失败或未完成项") {
                if (requireAccount()) state.uploads.retry { toast(activity, it) }
            }

            periodic(page) {
                val account = state.client.account()
                val port = state.port
                signedIn.text = if (account == null) "尚未授权" else
                    "${account.name.ifBlank { "115 网盘" }} · UID ${account.id}\n" +
                        (if (port == null) "本机代理尚未启动" else "本机代理端口 $port")
                destination.text = if (state.hasLastDestination()) "默认上传目录 · ${state.destination().second}"
                    else "默认上传目录 · 尚未设置（默认 /）"
                val scan = state.sync.progress
                scanning.text = if (scan.message.isBlank()) "暂无扫描任务"
                    else "${scan.message} · ${scan.directories} 个目录 · ${scan.tracks} 首"
            }
            refreshSources()
        }

        private fun requireAccount(): Boolean {
            if (state.client.account() != null) return true
            toast(activity, "请先授权 115 网盘")
            return false
        }

        private fun importTokens() {
            val form = column(activity).apply { setPadding(dp(activity, 20), 0, dp(activity, 20), 0) }
            val access = tokenField("访问令牌 access_token，或粘贴 JSON")
            val refresh = tokenField("刷新令牌 refresh_token")
            form.addView(access)
            form.addView(refresh)
            val helper = label(activity, "打开 OpenList 令牌获取页", assets).apply {
                setTextColor(PopupColors.PRIMARY)
                setOnClickListener {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.oplist.org/"))) }
                        .onFailure { toast(activity, "无法打开 OpenList 页面") }
                }
            }
            form.addView(helper)
            var splitting = false
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val pasted = s?.toString()?.trim().orEmpty()
                    if (splitting || !pasted.startsWith('{')) return
                    val parsed = runCatching { Pan115Client.parseImportedTokens(pasted, "") }.getOrNull() ?: return
                    splitting = true
                    access.setText(parsed.first)
                    refresh.setText(parsed.second)
                    splitting = false
                }
            }
            access.addTextChangedListener(watcher)
            refresh.addTextChangedListener(watcher)
            val dialog = popupBuilder(activity).setTitle("导入 OpenList 令牌")
                .setView(form).setNegativeButton("取消", null).setPositiveButton("验证并导入", null).showPopup()
            val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            submit.setOnClickListener {
                val a = access.text.toString()
                val r = refresh.text.toString()
                submit.isEnabled = false
                async(activity, { state.client.importTokens(a, r) }, {
                    dialog.dismiss()
                    Pan115Runtime.ensureStarted(activity)
                    complete("115 账号已授权")
                }, {
                    if (dialog.isShowing) {
                        submit.isEnabled = true
                        toast(activity, it)
                    }
                })
            }
        }

        private fun tokenField(hint: String) = EditText(activity).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine(true)
        }

        private fun deviceAuth() {
            prompt(activity, "115 开放平台 AppID", "") { appId ->
                val cancel = Pan115Cancellation()
                val content = column(activity).apply { gravity = Gravity.CENTER_HORIZONTAL }
                val status = label(activity, "正在获取二维码…")
                content.addView(status)
                val dialog = popupBuilder(activity).setTitle("使用 115 扫码授权")
                    .setView(content).setNegativeButton("取消", null).setNeutralButton("复制扫码链接", null).showPopup()
                val copy = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                copy.isEnabled = false
                dialog.setOnDismissListener { cancel.cancel() }
                async(activity, { state.client.beginDeviceAuth(appId, cancel) }, { device ->
                    if (!dialog.isShowing) return@async
                    Pan115QrCode.encode(device.qrText)?.let {
                        content.addView(QrView(activity, it), LinearLayout.LayoutParams(dp(activity, 220), dp(activity, 220)))
                    }
                    copy.isEnabled = true
                    copy.setOnClickListener {
                        activity.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("115 扫码链接", device.qrText))
                        toast(activity, "已复制扫码链接")
                    }
                    status.text = "请用 115 客户端扫码"
                    async(activity, {
                        val deadline = System.nanoTime() + 180_000_000_000L
                        while (System.nanoTime() < deadline) {
                            cancel.check()
                            when (state.client.pollDeviceStatus(device, cancel)) {
                                1 -> main.post { if (dialog.isShowing) status.text = "请在 115 客户端确认" }
                                2 -> return@async state.client.completeDeviceAuth(device, cancel)
                            }
                            Thread.sleep(1000L)
                        }
                        throw Pan115Exception(Pan115Problem.EXPIRED)
                    }, {
                        dialog.dismiss()
                        Pan115Runtime.ensureStarted(activity)
                        complete("115 账号已授权")
                    }, { if (dialog.isShowing) status.text = it })
                }, { if (dialog.isShowing) status.text = it })
            }
        }

        private fun signOut() {
            val account = state.client.account() ?: return
            popupBuilder(activity).setTitle("退出 115 登录")
                .setMessage("退出后，这个账号的云端曲目将暂停播放。")
                .setNeutralButton("取消", null)
                .setNegativeButton("退出并保留音乐源") { _, _ -> clearSession() }
                .setPositiveButton("退出并移除音乐源") { _, _ ->
                    popupBuilder(activity).setTitle("移除该账号的 115 音乐源")
                        .setMessage("音乐源将从中子曲库移除，115 网盘文件会保留。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("移除并退出") { _, _ ->
                            state.sync.removeAccountSources(account.id) { message ->
                                if (message == "115 曲库操作完成") clearSession() else complete(message)
                            }
                        }.showPopup()
                }.showPopup()
        }

        private fun clearSession() {
            state.uploads.cancel()
            async(activity, { state.client.signOut() }, { complete("已退出 115 登录") }, { toast(activity, it) })
        }

        private fun refreshSources() {
            async(activity, { state.db.sources() }, { rows ->
                sources.removeAllViews()
                for (source in rows) {
                    val label = if (source.accountId == state.client.account()?.id) source.name
                        else source.name + " · UID " + source.accountId
                    action(sources, label) { showSource(source) }
                }
            }, { toast(activity, it) })
        }

        private fun showSource(source: Pan115SourceRecord) {
            val choices = arrayOf("增量同步", "全量重扫", "慢速读取云端标签", "重命名", "移除音乐源")
            popupBuilder(activity).setTitle(source.name).setItems(choices) { _, which ->
                when (which) {
                    0 -> state.sync.request(source.id, onDone = ::complete)
                    1 -> state.sync.request(source.id, full = true, onDone = ::complete)
                    2 -> state.sync.slowTags(source.id, ::complete)
                    3 -> prompt(activity, "音乐源名称", source.name) { state.sync.rename(source.id, it, ::complete) }
                    4 -> popupBuilder(activity).setTitle("移除 ${source.name}？")
                        .setMessage("音乐源将从中子曲库移除，115 网盘文件会保留。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("移除") { _, _ -> state.sync.remove(source.id, ::complete) }.showPopup()
                }
            }.showPopup()
        }

        private fun browse(title: String, selected: (Pan115Folder, String) -> Unit) {
            if (!requireAccount()) return
            Pan115FolderBrowserModal(activity, state.client, title, selected).show()
        }

        private fun chooseUploadDestination(title: String, onChosen: (String, String, String) -> Unit) {
            val account = state.client.account()?.id ?: return toast(activity, "请先授权 115 网盘")
            if (state.uploads.isRunning) return toast(activity, "请等待当前上传完成")
            val hasLast = state.hasLastDestination()
            val (lastCid, lastPath) = state.destination()
            val options = if (hasLast) {
                arrayOf("使用上次路径：$lastPath", "自行选择 115 目录…")
            } else {
                arrayOf("上传到根目录（/）", "自行选择 115 目录…")
            }
            popupBuilder(activity).setTitle(title)
                .setItems(options) { _, which ->
                    if (which == 0) {
                        onChosen(account, lastCid, lastPath)
                    } else {
                        browse("选择上传目录") { folder, path ->
                            async(activity, { state.setDestination(account, folder.id, path) }, {
                                onChosen(account, folder.id, path)
                            }, { toast(activity, it) })
                        }
                    }
                }.setNegativeButton("取消", null).showPopup()
        }

        private fun uploadCurrent(folder: Boolean) {
            if (!requireAccount()) return
            if (state.uploads.isRunning) return toast(activity, "请等待当前上传完成")
            val snapshot = PlaybackStateStore.snapshot
            if (snapshot.guid == 0L) return toast(activity, "当前没有正在播放的歌曲")
            async(activity, {
                TrackCatalog.findAudioFilePathByGuid(activity.applicationContext, snapshot.guid)
            }, { trackPath ->
                if (trackPath.isNullOrBlank()) {
                    toast(activity, "找不到当前歌曲的文件路径")
                    return@async
                }
                if (isRemoteTrackPath(trackPath)) {
                    toast(activity, "当前歌曲已在 115 云端，无需上传")
                    return@async
                }
                val file = File(trackPath)
                if (!file.isFile) {
                    toast(activity, "当前歌曲的本地文件不存在")
                    return@async
                }
                val targetDir = file.parentFile
                if (folder && (targetDir == null || !targetDir.isDirectory)) {
                    toast(activity, "找不到当前歌曲所在的文件夹")
                    return@async
                }
                val title = if (folder) "上传当前文件夹：${targetDir!!.name}" else "上传当前歌曲：${file.name}"
                chooseUploadDestination(title) { account, cid, path ->
                    if (folder) {
                        state.uploads.fromLocalDirectory(targetDir!!, cid, { plan ->
                            confirmUpload(activity, state, account, cid, path, plan, "本地文件夹：${targetDir.name}")
                        }, { toast(activity, it) })
                    } else {
                        state.uploads.fromLocalFile(file, cid, { plan ->
                            confirmUpload(activity, state, account, cid, path, plan, "本地文件：${file.name}")
                        }, { toast(activity, it) })
                    }
                }
            }, { toast(activity, it) })
        }

        private fun pickWithDestination(tree: Boolean) {
            val title = if (tree) "选择本地文件夹上传位置" else "选择本地音频文件上传位置"
            chooseUploadDestination(title) { account, cid, path ->
                pick(tree, account, cid, path)
            }
        }

        private fun pick(tree: Boolean, account: String, cid: String, path: String) {
            if (state.uploads.isRunning) return toast(activity, "请等待当前上传完成")
            val intent = Intent(if (tree) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                if (!tree) {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
            pickTargets[activity] = Destination(account, cid, path)
            runCatching { activity.startActivityForResult(intent, if (tree) REQ_PAN115_PICK_FOLDER else REQ_PAN115_PICK_FILES) }
                .onFailure {
                    pickTargets.remove(activity)
                    toast(activity, "无法打开系统文件选择器")
                }
        }

        private fun complete(message: String) {
            toast(activity, message)
            if (page.isAttachedToWindow) refreshSources()
        }

        private fun card(title: String) = column(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = 18f * activity.resources.displayMetrics.density
                setColor(0x12FFFFFF)
            }
            page.addView(settingsSectionHeader(activity, assets, title, first = page.childCount == 0))
            page.addView(this, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        private fun action(parent: LinearLayout, title: String, textColor: Int = PopupColors.ACTION, click: () -> Unit) {
            parent.addView(label(activity, title, assets).apply {
                setTextColor(textColor)
                isClickable = true
                isFocusable = true
                minHeight = dp(activity, 44)
                setOnClickListener { click() }
            })
        }
    }

    internal fun prompt(activity: Activity, title: String, initial: String, onPicked: (String) -> Unit) {
        val field = EditText(activity).apply { setSingleLine(true); setText(initial); selectAll() }
        val frame = column(activity).apply {
            setPadding(dp(activity, 20), 0, dp(activity, 20), 0)
            addView(field)
        }
        popupBuilder(activity).setTitle(title).setView(frame).setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val text = field.text.toString().trim()
                if (text.isNotBlank()) onPicked(text)
            }.showPopup()
    }

    internal fun <T> async(activity: Activity, action: () -> T, success: (T) -> Unit, failed: (String) -> Unit) {
        io.execute {
            try {
                val result = action()
                main.post { if (activity.usable()) success(result) }
            } catch (error: Exception) {
                pan115Log("设置操作结束", error)
                main.post { if (activity.usable()) failed(pan115UserMessage(error)) }
            }
        }
    }

    private class UploadPanel(
        private val activity: Activity, private val assets: HalcyonModuleAssets
    ) : LinearLayout(activity) {
        init {
            orientation = VERTICAL
            setPadding(dp(activity, 16), dp(activity, 6), dp(activity, 16), dp(activity, 6))
        }

        private fun line(color: Int, sp: Float) = label(activity, "", assets).apply {
            setPadding(0, dp(activity, 3), 0, dp(activity, 3))
            setTextColor(color)
            textSize = sp
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            this@UploadPanel.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun bar() = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(PopupColors.ACTION)
            progressBackgroundTintList = ColorStateList.valueOf(PopupColors.DIVIDER)
            this@UploadPanel.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, dp(activity, 8)))
        }

        private val title = line(PopupColors.PRIMARY, 15f)
        private val totalBar = bar()
        private val speed = line(PopupColors.ACTION, 14f)
        private val summary = line(PopupColors.SECONDARY, 13f)
        private inner class Row {
            val name = line(PopupColors.PRIMARY, 14f).apply {
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(activity, 8), 0, dp(activity, 2))
            }
            val progress = bar()
            val detail = line(PopupColors.SECONDARY, 13f)
        }
        private val rows = List(4) { Row() }
        private var visibleSlots = -1

        private fun TextView.update(value: String) {
            if (text.toString() != value) text = value
        }

        fun render(status: Pan115UploadProgress, running: Boolean) {
            val count = status.slots
            if (count != visibleSlots) {
                visibleSlots = count
                title.setSingleLine(count > 0)
                title.maxLines = if (count > 0) 1 else Int.MAX_VALUE
                totalBar.visibility = if (count > 0) VISIBLE else GONE
                summary.visibility = totalBar.visibility
                rows.forEachIndexed { i, row ->
                    row.name.visibility = if (i < count) VISIBLE else GONE
                    row.progress.visibility = row.name.visibility
                    row.detail.visibility = row.name.visibility
                }
            }
            speed.visibility = if (running) VISIBLE else GONE
            if (running) {
                val rate = if (status.bytesPerSecond == 0L) "0 KB" else Formatter.formatFileSize(activity, status.bytesPerSecond)
                speed.update("合计速度 · $rate/s")
            }
            if (count == 0) {
                title.update(status.message.ifBlank { "暂无上传任务" })
                return
            }
            val percent = (status.fraction * 100).toInt().coerceAtMost(if (status.done < status.total) 99 else 100)
            title.update("总进度 $percent% · 已处理 ${status.done}/${status.total} 首")
            totalBar.progress = (status.fraction * totalBar.max).toInt()
            summary.update(status.message.ifBlank { if (status.files.isEmpty()) "正在准备目录" else "正在上传" })
            for (i in 0 until count) {
                val row = rows[i]
                val file = status.files.firstOrNull { it.slot == i }
                row.name.update(file?.name ?: "等待任务")
                row.progress.progress = if (file == null) 0 else
                    (file.bytes.toDouble() / file.size.coerceAtLeast(1) * row.progress.max).toInt()
                row.detail.update(if (file == null) "—" else {
                    val sent = Formatter.formatFileSize(activity, file.bytes)
                    val size = Formatter.formatFileSize(activity, file.size)
                    "${file.phase.label} · $sent / $size"
                })
            }
        }
    }

    private fun periodic(view: View, interval: Long = 350L, render: () -> Unit) {
        val tick = object : Runnable {
            override fun run() {
                if (!view.isAttachedToWindow) return
                render()
                view.postDelayed(this, interval)
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { tick.run() }
            override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(tick) }
        })
        if (view.isAttachedToWindow) tick.run()
    }

    internal fun column(context: Context) = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    internal fun label(context: Context, value: String, assets: HalcyonModuleAssets? = null) = TextView(context).apply {
        text = value
        assets?.let { typeface = it.sfRegular }
        setTextColor(PopupColors.ACTION)
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10))
    }
    internal fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    internal fun toast(activity: Activity, text: String) {
        if (activity.usable()) Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }
    private fun Activity.usable() = !isFinishing && !isDestroyed

    private class QrView(context: Context, private val code: Array<BooleanArray>) : View(context) {
        private val paint = Paint().apply { color = Color.BLACK }
        init { contentDescription = "115 扫码授权二维码" }
        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.WHITE)
            val scale = (minOf(width, height) / (code.size + 8)).coerceAtLeast(1)
            val offsetX = (width - code.size * scale) / 2
            val offsetY = (height - code.size * scale) / 2
            for (y in code.indices) for (x in code[y].indices) if (code[y][x]) {
                val left = offsetX + x * scale
                val top = offsetY + y * scale
                canvas.drawRect(left.toFloat(), top.toFloat(), (left + scale).toFloat(), (top + scale).toFloat(), paint)
            }
        }
    }
}

internal class Pan115FolderBrowserModal(
    private val activity: Activity,
    private val client: Pan115Client,
    private val title: String,
    private val selected: (Pan115Folder, String) -> Unit
) {
    private val account = client.account()?.id
    private val path = mutableListOf(Pan115Folder("0", "115 网盘"))
    private val wrapper = Pan115SettingsViews.column(activity)
    private val rows = Pan115SettingsViews.column(activity)
    private val breadcrumbs = Pan115SettingsViews.column(activity)
    private val status = Pan115SettingsViews.label(activity, "")
    private var cancellation = Pan115Cancellation()
    private val folders = LinkedHashMap<String, Pan115Folder>()
    private var offset: Int? = 0
    private var loading = false
    private lateinit var dialog: AlertDialog

    fun show() {
        wrapper.addView(breadcrumbs)
        wrapper.addView(ScrollView(activity).apply {
            addView(rows, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, Pan115SettingsViews.dp(activity, 230)))
        wrapper.addView(status)
        dialog = popupBuilder(activity).setTitle(title).setView(wrapper)
            .setNegativeButton("取消", null).setNeutralButton("新建文件夹", null)
            .setPositiveButton("选择当前目录", null).showPopup()
        dialog.setOnDismissListener { cancellation.cancel() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val folder = path.last()
            val display = "/" + path.drop(1).joinToString("/") { it.name }
            dialog.dismiss()
            selected(folder, display)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { create() }
        load(reset = true)
    }

    private fun load(reset: Boolean) {
        if (reset) {
            cancellation.cancel()
            cancellation = Pan115Cancellation()
            folders.clear()
            offset = 0
            loading = false
        }
        val position = offset ?: return
        if (loading) return
        val cid = path.last().id
        val request = cancellation
        loading = true
        render()
        status.text = "正在读取目录…"
        Pan115SettingsViews.async(activity, {
            client.listFiles(cid, position, accountId = account, cancel = request)
        }, { page ->
            if (!dialog.isShowing || request !== cancellation) return@async
            for (entry in page.entries) if (entry.isDirectory) {
                folders[entry.id] = Pan115Folder(entry.id, entry.name)
            }
            offset = page.nextOffset
            loading = false
            status.text = if (folders.isEmpty() && offset == null) "此处没有子目录" else ""
            render()
        }, { error ->
            if (dialog.isShowing && request === cancellation) {
                loading = false
                status.text = error
                render()
            }
        })
    }

    private fun render() {
        breadcrumbs.removeAllViews()
        if (path.size > 1) {
            val up = Pan115SettingsViews.label(activity, "‹ 返回 ${path[path.lastIndex - 1].name}")
            breadcrumbs.addView(up)
            up.setOnClickListener { path.removeAt(path.lastIndex); load(reset = true) }
        }
        val trail = path.joinToString(" / ") { it.name }
        breadcrumbs.addView(Pan115SettingsViews.label(activity, trail).apply {
            maxLines = 2
            if (path.size > 1) setOnClickListener {
                popupBuilder(activity).setTitle("转到上级目录")
                    .setItems(path.dropLast(1).map { it.name }.toTypedArray()) { _, index ->
                        path.subList(index + 1, path.size).clear()
                        load(reset = true)
                    }.showPopup()
            }
        })
        rows.removeAllViews()
        for (folder in folders.values) rows.addView(Pan115SettingsViews.label(activity, folder.name + "  ›").apply {
            setOnClickListener { path.add(folder); load(reset = true) }
        })
        if (offset != null && !loading) rows.addView(Pan115SettingsViews.label(activity, "加载更多").apply {
            setOnClickListener { load(reset = false) }
        })
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = !loading
    }

    private fun create() {
        val parent = path.last()
        Pan115SettingsViews.prompt(activity, "新建文件夹", "") { name ->
            val request = cancellation
            loading = true
            render()
            Pan115SettingsViews.async(activity, {
                var offset: Int? = 0
                while (offset != null) {
                    val page = client.listFiles(parent.id, offset, accountId = account, cancel = request)
                    val existing = page.entries.firstOrNull { it.isDirectory && it.name == name }
                    if (existing != null) return@async Pan115Folder(existing.id, existing.name)
                    offset = page.nextOffset
                }
                client.createFolder(parent.id, name, account, request)
            }, { folder ->
                if (dialog.isShowing && request === cancellation) {
                    path.add(folder)
                    load(reset = true)
                }
            }, {
                if (dialog.isShowing && request === cancellation) {
                    loading = false
                    status.text = it
                    render()
                }
            })
        }
    }
}

private fun popupBuilder(activity: Activity) =
    AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)

private fun AlertDialog.Builder.showPopup(): AlertDialog = show().also { dialog ->
    val window = dialog.window ?: return@also
    window.setBackgroundDrawable(GradientDrawable().apply {
        cornerRadius = 12f * context.resources.displayMetrics.density
        setColor(PopupColors.BACKGROUND)
    })
    fun style(view: View) {
        when (view) {
            is TextView -> {
                view.setHintTextColor(PopupColors.SECONDARY)
                view.setTextColor(when {
                    view is EditText -> PopupColors.PRIMARY
                    view.id == android.R.id.message -> PopupColors.SECONDARY
                    view is android.widget.Button || view.isClickable || view.id == android.R.id.text1 -> PopupColors.ACTION
                    else -> PopupColors.PRIMARY
                })
            }
            is ViewGroup -> for (i in 0 until view.childCount) style(view.getChildAt(i))
        }
    }
    style(window.decorView)
    dialog.listView?.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View, child: View) = style(child)
        override fun onChildViewRemoved(parent: View, child: View) = Unit
    })
}
