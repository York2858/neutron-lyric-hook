package io.github.neutronlyrichook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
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
    private val tagProgressRegex = Regex("""(\d+)\s*/\s*(\d+)""")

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
        sourceSummary: String? = null,
        assets: HalcyonModuleAssets? = null
    ) {
        if (!activity.usable()) return
        val resolvedAssets = assets ?: HalcyonModuleAssets(activity)
        val modal = HalcyonModalDialog(activity, resolvedAssets, "确认上传到 115")

        val summaryCard = column(activity).apply {
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            background = HalcyonModalStyle.pillBackground(
                activity,
                fillColor = PopupColors.SURFACE_SUBTLE,
                radiusDp = 12f,
                strokeColor = PopupColors.HAIRLINE
            )
            addView(TextView(activity).apply {
                text = "目标目录：$destinationPath"
                typeface = resolvedAssets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(PopupColors.PRIMARY_SOFT)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            if (!sourceSummary.isNullOrBlank()) {
                addView(TextView(activity).apply {
                    text = sourceSummary
                    typeface = resolvedAssets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(PopupColors.SECONDARY)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(activity, 4), 0, 0)
                })
            }
            addView(TextView(activity).apply {
                text = "${plan.files.size} 首音频 · ${plan.directoryCount} 个目录 · " +
                    Formatter.formatFileSize(activity, plan.bytes)
                typeface = resolvedAssets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(PopupColors.ACTION)
                fontFeatureSettings = "tnum"
                setPadding(0, dp(activity, 6), 0, 0)
            })
        }
        modal.addBodyView(summaryCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(activity, 20)
            marginEnd = dp(activity, 20)
            bottomMargin = dp(activity, 12)
        })

        val skipCheck = HalcyonCheckRow(activity, resolvedAssets, "跳过同名同大小文件", initialChecked = true)
        modal.addBodyView(skipCheck.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(activity, 20)
            marginEnd = dp(activity, 20)
            bottomMargin = dp(activity, 14)
        })

        modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
        modal.addFooterButton("开始上传", ModalButtonStyle.PRIMARY) {
            async(activity, { state.setDestination(account, destinationCid, destinationPath) }, {}, {})
            state.uploads.start(plan, skipCheck.isChecked) { toast(activity, it) }
        }
        modal.show()
    }

    fun showScanProgress(activity: Activity, sync: Pan115SyncManager, assets: HalcyonModuleAssets? = null) {
        if (!activity.usable()) return
        val resolvedAssets = assets ?: HalcyonModuleAssets(activity)
        val modal = HalcyonModalDialog(
            activity = activity,
            assets = resolvedAssets,
            title = "115 曲库扫描",
            maxPortraitDp = 344,
            maxLandscapeDp = 396
        )
        val dot = HalcyonStatusDotView(activity)
        val badge = HalcyonModalStyle.createBadge(activity, resolvedAssets)
        modal.addHeaderLeading(dot)
        modal.addHeaderTrailing(badge)

        val bar = HalcyonCapsuleProgressBar(activity)
        modal.addBodyView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(activity, 6)).apply {
            marginStart = dp(activity, 20)
            marginEnd = dp(activity, 20)
            topMargin = dp(activity, 2)
            bottomMargin = dp(activity, 14)
        })

        val statusView = TextView(activity).apply {
            typeface = resolvedAssets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.PRIMARY_SOFT)
            setLineSpacing(HalcyonModalStyle.dpF(activity, 3f), 1f)
            setPadding(dp(activity, 20), 0, dp(activity, 20), dp(activity, 6))
        }
        val statsView = TextView(activity).apply {
            typeface = resolvedAssets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(PopupColors.SECONDARY)
            fontFeatureSettings = "tnum"
            setPadding(dp(activity, 20), 0, dp(activity, 20), dp(activity, 16))
        }
        modal.addBodyView(statusView)
        modal.addBodyView(statsView)

        val cancelBtn = modal.addFooterButton(
            label = "取消任务",
            style = ModalButtonStyle.DANGER,
            alignStart = true,
            autoDismiss = false
        ) { sync.cancel() }
        val closeBtn = modal.addFooterButton("收起", ModalButtonStyle.SUBTLE)

        modal.show()
        var firstTick = true
        periodic(statusView) {
            val status = sync.progress
            val running = sync.isRunning
            val message = status.message.ifBlank { if (running) "正在准备扫描…" else "任务已结束" }
            val completedOk = !running && message.contains("完成")
            val tint = when {
                running -> PopupColors.STATUS_PROGRESS
                completedOk -> PopupColors.STATUS_SUCCESS
                else -> PopupColors.STATUS_WARNING
            }
            dot.setState(tint, pulse = running)

            val ratioMatch = tagProgressRegex.find(message)
            val parsedDone = ratioMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            val parsedTotal = ratioMatch?.groupValues?.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 }
            val badgeText = when {
                running && parsedDone != null && parsedTotal != null -> "$parsedDone/$parsedTotal"
                running -> "进行中"
                completedOk -> "已完成"
                message.contains("取消") -> "已取消"
                else -> "已结束"
            }
            badge.text = badgeText
            HalcyonModalStyle.styleBadge(badge, tint)

            bar.setAccentColor(tint)
            if (running && parsedDone != null && parsedTotal != null) {
                bar.setIndeterminate(false)
                bar.setProgressFraction(parsedDone.toFloat() / parsedTotal.toFloat(), animate = !firstTick)
            } else if (running) {
                bar.setIndeterminate(true)
            } else {
                bar.setIndeterminate(false)
                bar.setProgressFraction(if (completedOk) 1f else 0f, animate = !firstTick)
            }
            firstTick = false

            statusView.text = message
            statsView.text = "${status.directories} 个目录 · ${status.tracks} 首音频"
            cancelBtn.visibility = if (running) View.VISIBLE else View.INVISIBLE
            HalcyonModalStyle.setButtonEnabled(cancelBtn, running)
            if (running) {
                closeBtn.text = "收起"
                HalcyonModalStyle.applyButtonStyle(closeBtn, ModalButtonStyle.SUBTLE)
            } else {
                closeBtn.text = "完成"
                HalcyonModalStyle.applyButtonStyle(closeBtn, ModalButtonStyle.PRIMARY)
            }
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
            action(auth, "退出 115 登录", textColor = PopupColors.STATUS_DANGER, click = ::signOut)

            val library = card("网盘音乐源与扫描")
            action(library, "添加 115 音乐源") {
                browse("选择要扫描的目录") { folder, _ ->
                    prompt(activity, "音乐源名称", folder.name.ifBlank { "115 网盘" }, assets) { name ->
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
                val modal = HalcyonModalDialog(activity, assets, "同时上传文件数", "设置将在下次上传任务生效")
                modal.addDivider()
                val list = column(activity).apply { setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6)) }
                for (count in 1..4) {
                    if (count > 1) list.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
                    val text = if (count == 3) "3 个（默认）" else "$count 个"
                    list.addView(HalcyonModalStyle.createChoiceRow(
                        context = activity,
                        assets = assets,
                        label = text,
                        selected = state.uploads.parallelism == count
                    ) {
                        state.uploads.parallelism = count
                        refreshParallel()
                        modal.dismiss()
                    })
                }
                modal.addBodyView(list)
                modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
                modal.show()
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
            val modal = HalcyonModalDialog(activity, assets, "导入 OpenList 令牌")
            val form = column(activity).apply {
                setPadding(dp(activity, 20), 0, dp(activity, 20), dp(activity, 14))
            }
            val access = tokenField("访问令牌 access_token，或粘贴 JSON")
            val refresh = tokenField("刷新令牌 refresh_token")
            form.addView(access, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            form.addView(refresh, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(activity, 10)
            })
            val helper = TextView(activity).apply {
                text = "打开 OpenList 令牌获取页  ↗"
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(PopupColors.ACTION)
                setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
                isClickable = true
                isFocusable = true
                background = HalcyonModalStyle.roundedRipple(
                    activity,
                    radiusDp = 10f,
                    fillColor = HalcyonModalStyle.withAlpha(PopupColors.ACTION, 0.12f)
                )
                setOnClickListener {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.oplist.org/"))) }
                        .onFailure { toast(activity, "无法打开 OpenList 页面") }
                }
            }
            form.addView(helper, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(activity, 12)
            })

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

            modal.addBodyView(form)
            modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
            lateinit var submit: TextView
            submit = modal.addFooterButton("验证并导入", ModalButtonStyle.PRIMARY, autoDismiss = false) {
                val a = access.text.toString()
                val r = refresh.text.toString()
                HalcyonModalStyle.setButtonEnabled(submit, false)
                async(activity, { state.client.importTokens(a, r) }, {
                    modal.dismiss()
                    Pan115Runtime.ensureStarted(activity)
                    complete("115 账号已授权")
                }, {
                    if (modal.isShowing) {
                        HalcyonModalStyle.setButtonEnabled(submit, true)
                        toast(activity, it)
                    }
                })
            }
            modal.show(needsKeyboard = true)
        }

        private fun tokenField(hint: String): EditText = HalcyonModalStyle.createInput(
            context = activity,
            assets = assets,
            hint = hint,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }

        private fun deviceAuth() {
            prompt(activity, "115 开放平台 AppID", "", assets) { appId ->
                val cancel = Pan115Cancellation()
                val modal = HalcyonModalDialog(activity, assets, "使用 115 扫码授权")
                val dot = HalcyonStatusDotView(activity).apply {
                    setState(PopupColors.STATUS_PROGRESS, pulse = true)
                }
                modal.addHeaderLeading(dot)

                val content = column(activity).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(activity, 20), dp(activity, 4), dp(activity, 20), dp(activity, 16))
                }
                val qrFrame = FrameLayout(activity).apply {
                    visibility = View.GONE
                    setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10))
                    background = HalcyonModalStyle.pillBackground(activity, Color.WHITE, radiusDp = 14f)
                }
                val status = TextView(activity).apply {
                    text = "正在获取二维码…"
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(PopupColors.SECONDARY)
                    gravity = Gravity.CENTER
                    setLineSpacing(HalcyonModalStyle.dpF(activity, 3f), 1f)
                }
                content.addView(qrFrame, LinearLayout.LayoutParams(dp(activity, 224), dp(activity, 224)).apply {
                    bottomMargin = dp(activity, 14)
                })
                content.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                modal.addBodyView(content)

                var qrTextToCopy: String? = null
                val copyBtn = modal.addFooterButton(
                    label = "复制扫码链接",
                    style = ModalButtonStyle.ACCENT,
                    alignStart = true,
                    autoDismiss = false
                ) {
                    val link = qrTextToCopy ?: return@addFooterButton
                    activity.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("115 扫码链接", link))
                    toast(activity, "已复制扫码链接")
                }
                HalcyonModalStyle.setButtonEnabled(copyBtn, false)
                modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
                modal.setOnDismissListener { cancel.cancel() }
                modal.show()

                async(activity, { state.client.beginDeviceAuth(appId, cancel) }, { device ->
                    if (!modal.isShowing) return@async
                    Pan115QrCode.encode(device.qrText)?.let { matrix ->
                        qrFrame.removeAllViews()
                        qrFrame.addView(QrView(activity, matrix), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                        qrFrame.visibility = View.VISIBLE
                    }
                    qrTextToCopy = device.qrText
                    HalcyonModalStyle.setButtonEnabled(copyBtn, true)
                    status.text = "请用 115 客户端扫码"
                    async(activity, {
                        val deadline = System.nanoTime() + 180_000_000_000L
                        while (System.nanoTime() < deadline) {
                            cancel.check()
                            when (state.client.pollDeviceStatus(device, cancel)) {
                                1 -> main.post { if (modal.isShowing) status.text = "请在 115 客户端确认" }
                                2 -> return@async state.client.completeDeviceAuth(device, cancel)
                            }
                            Thread.sleep(1000L)
                        }
                        throw Pan115Exception(Pan115Problem.EXPIRED)
                    }, {
                        modal.dismiss()
                        Pan115Runtime.ensureStarted(activity)
                        complete("115 账号已授权")
                    }, {
                        if (modal.isShowing) {
                            dot.setState(PopupColors.STATUS_WARNING, pulse = false)
                            status.text = it
                            status.setTextColor(PopupColors.STATUS_WARNING)
                        }
                    })
                }, {
                    if (modal.isShowing) {
                        dot.setState(PopupColors.STATUS_WARNING, pulse = false)
                        status.text = it
                        status.setTextColor(PopupColors.STATUS_WARNING)
                    }
                })
            }
        }

        private fun signOut() {
            val account = state.client.account() ?: return
            val modal = HalcyonModalDialog(
                activity,
                assets,
                "退出 115 登录",
                "退出后，这个账号的云端曲目将暂停播放。"
            )
            modal.addDivider()
            val list = column(activity).apply { setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6)) }
            list.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = "退出并保留音乐源",
                detail = "仅清除登录状态，保留曲库记录",
                showChevron = true
            ) {
                modal.dismiss()
                clearSession()
            })
            list.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
            list.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = "退出并移除音乐源",
                detail = "同时从中子曲库移除该账号的 115 音乐源",
                danger = true,
                showChevron = true
            ) {
                modal.dismiss()
                val confirm = HalcyonModalDialog(
                    activity,
                    assets,
                    "移除该账号的 115 音乐源",
                    "音乐源将从中子曲库移除，115 网盘文件会保留。"
                )
                confirm.addFooterButton("取消", ModalButtonStyle.SUBTLE)
                confirm.addFooterButton("移除并退出", ModalButtonStyle.DANGER) {
                    state.sync.removeAccountSources(account.id) { message ->
                        if (message == "115 曲库操作完成") clearSession() else complete(message)
                    }
                }
                confirm.show()
            })
            modal.addBodyView(list)
            modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
            modal.show()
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
            val modal = HalcyonModalDialog(activity, assets, source.name)
            modal.addDivider()
            val list = column(activity).apply { setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6)) }
            val items = listOf(
                Triple("增量同步", false, { state.sync.request(source.id, onDone = ::complete); Unit }),
                Triple("全量重扫", false, { state.sync.request(source.id, full = true, onDone = ::complete); Unit }),
                Triple("慢速读取云端标签", false, { state.sync.slowTags(source.id, ::complete); Unit }),
                Triple("重命名", false, {
                    prompt(activity, "音乐源名称", source.name, assets) { state.sync.rename(source.id, it, ::complete) }
                }),
                Triple("移除音乐源", true, {
                    val confirm = HalcyonModalDialog(
                        activity,
                        assets,
                        "移除 ${source.name}？",
                        "音乐源将从中子曲库移除，115 网盘文件会保留。"
                    )
                    confirm.addFooterButton("取消", ModalButtonStyle.SUBTLE)
                    confirm.addFooterButton("移除", ModalButtonStyle.DANGER) {
                        state.sync.remove(source.id, ::complete)
                    }
                    confirm.show()
                })
            )
            items.forEachIndexed { idx, (name, danger, action) ->
                if (idx > 0) list.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
                list.addView(HalcyonModalStyle.createChoiceRow(
                    context = activity,
                    assets = assets,
                    label = name,
                    danger = danger,
                    showChevron = !danger
                ) {
                    modal.dismiss()
                    action()
                })
            }
            modal.addBodyView(list)
            modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
            modal.show()
        }

        private fun browse(title: String, selected: (Pan115Folder, String) -> Unit) {
            if (!requireAccount()) return
            Pan115FolderBrowserModal(activity, assets, state.client, title, selected).show()
        }

        private fun chooseUploadDestination(title: String, onChosen: (String, String, String) -> Unit) {
            val account = state.client.account()?.id ?: return toast(activity, "请先授权 115 网盘")
            if (state.uploads.isRunning) return toast(activity, "请等待当前上传完成")
            val hasLast = state.hasLastDestination()
            val (lastCid, lastPath) = state.destination()
            val modal = HalcyonModalDialog(activity, assets, title)
            modal.addDivider()
            val list = column(activity).apply { setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6)) }
            list.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = if (hasLast) "使用上次路径" else "上传到根目录",
                detail = if (hasLast) lastPath else "/",
                accent = true,
                showChevron = true
            ) {
                modal.dismiss()
                onChosen(account, lastCid, lastPath)
            })
            list.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
            list.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = "自行选择 115 目录…",
                detail = "浏览网盘目录并指定上传位置",
                showChevron = true
            ) {
                modal.dismiss()
                browse("选择上传目录") { folder, path ->
                    async(activity, { state.setDestination(account, folder.id, path) }, {
                        onChosen(account, folder.id, path)
                    }, { toast(activity, it) })
                }
            })
            modal.addBodyView(list)
            modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
            modal.show()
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
                            confirmUpload(activity, state, account, cid, path, plan, "本地文件夹：${targetDir.name}", assets)
                        }, { toast(activity, it) })
                    } else {
                        state.uploads.fromLocalFile(file, cid, { plan ->
                            confirmUpload(activity, state, account, cid, path, plan, "本地文件：${file.name}", assets)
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
            page.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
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

    internal fun prompt(
        activity: Activity,
        title: String,
        initial: String,
        assets: HalcyonModuleAssets? = null,
        onPicked: (String) -> Unit
    ) {
        if (!activity.usable()) return
        val resolvedAssets = assets ?: HalcyonModuleAssets(activity)
        val modal = HalcyonModalDialog(activity, resolvedAssets, title)
        val field = HalcyonModalStyle.createInput(
            context = activity,
            assets = resolvedAssets,
            hint = title,
            initial = initial,
            imeOptions = EditorInfo.IME_ACTION_DONE
        ).apply {
            setSelectAllOnFocus(true)
            setSelection(text?.length ?: 0)
        }
        fun submit() {
            val text = field.text.toString().trim()
            if (text.isNotBlank()) {
                modal.dismiss()
                onPicked(text)
            }
        }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        modal.addBodyView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(activity, 20)
            marginEnd = dp(activity, 20)
            bottomMargin = dp(activity, 14)
        })
        modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
        modal.addFooterButton("确定", ModalButtonStyle.PRIMARY, autoDismiss = false) { submit() }
        modal.show(needsKeyboard = true)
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
            this@UploadPanel.addView(this, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        private fun bar() = HalcyonCapsuleProgressBar(activity).apply {
            setAccentColor(PopupColors.STATUS_PROGRESS)
            this@UploadPanel.addView(this, LayoutParams(MATCH_PARENT, dp(activity, 6)).apply {
                topMargin = dp(activity, 2)
                bottomMargin = dp(activity, 2)
            })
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
            totalBar.setProgressFraction(status.fraction.toFloat(), animate = false)
            summary.update(status.message.ifBlank { if (status.files.isEmpty()) "正在准备目录" else "正在上传" })
            for (i in 0 until count) {
                val row = rows[i]
                val file = status.files.firstOrNull { it.slot == i }
                row.name.update(file?.name ?: "等待任务")
                val frac = if (file == null) 0f else (file.bytes.toDouble() / file.size.coerceAtLeast(1)).toFloat()
                row.progress.setProgressFraction(frac, animate = false)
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
    private val assets: HalcyonModuleAssets,
    private val client: Pan115Client,
    private val title: String,
    private val selected: (Pan115Folder, String) -> Unit
) {
    private val account = client.account()?.id
    private val path = mutableListOf(Pan115Folder("0", "115 网盘"))
    private val breadcrumbs = Pan115SettingsViews.column(activity)
    private val rows = Pan115SettingsViews.column(activity).apply {
        setPadding(
            Pan115SettingsViews.dp(activity, 8),
            Pan115SettingsViews.dp(activity, 4),
            Pan115SettingsViews.dp(activity, 8),
            Pan115SettingsViews.dp(activity, 4)
        )
    }
    private val status = TextView(activity).apply {
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(PopupColors.SECONDARY)
        setPadding(
            Pan115SettingsViews.dp(activity, 20),
            Pan115SettingsViews.dp(activity, 6),
            Pan115SettingsViews.dp(activity, 20),
            Pan115SettingsViews.dp(activity, 10)
        )
    }
    private var cancellation = Pan115Cancellation()
    private val folders = LinkedHashMap<String, Pan115Folder>()
    private var offset: Int? = 0
    private var loading = false
    private lateinit var modal: HalcyonModalDialog
    private lateinit var createButton: TextView

    fun show() {
        modal = HalcyonModalDialog(
            activity = activity,
            assets = assets,
            title = title,
            maxPortraitDp = 360,
            maxLandscapeDp = 420
        )
        modal.addBodyView(breadcrumbs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = Pan115SettingsViews.dp(activity, 16)
            marginEnd = Pan115SettingsViews.dp(activity, 16)
            bottomMargin = Pan115SettingsViews.dp(activity, 8)
        })
        modal.addDivider()
        modal.addBodyView(
            ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(rows, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, Pan115SettingsViews.dp(activity, 248))
        )
        modal.addBodyView(status)

        createButton = modal.addFooterButton(
            label = "新建目录",
            style = ModalButtonStyle.ACCENT,
            alignStart = true,
            autoDismiss = false
        ) { create() }
        modal.addFooterButton("取消", ModalButtonStyle.SUBTLE)
        modal.addFooterButton("选择目录", ModalButtonStyle.PRIMARY, autoDismiss = false) {
            val folder = path.last()
            val display = "/" + path.drop(1).joinToString("/") { it.name }
            modal.dismiss()
            selected(folder, display)
        }
        modal.setOnDismissListener { cancellation.cancel() }
        modal.show()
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
        status.visibility = View.VISIBLE
        Pan115SettingsViews.async(activity, {
            client.listFiles(cid, position, accountId = account, cancel = request)
        }, { page ->
            if (!modal.isShowing || request !== cancellation) return@async
            for (entry in page.entries) if (entry.isDirectory) {
                folders[entry.id] = Pan115Folder(entry.id, entry.name)
            }
            offset = page.nextOffset
            loading = false
            val emptyMsg = if (folders.isEmpty() && offset == null) "此处没有子目录" else ""
            status.text = emptyMsg
            status.visibility = if (emptyMsg.isEmpty()) View.GONE else View.VISIBLE
            render()
        }, { error ->
            if (modal.isShowing && request === cancellation) {
                loading = false
                status.text = error
                status.visibility = View.VISIBLE
                render()
            }
        })
    }

    private fun render() {
        val dp = { v: Int -> Pan115SettingsViews.dp(activity, v) }
        breadcrumbs.removeAllViews()
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = HalcyonModalStyle.pillBackground(
                activity,
                fillColor = PopupColors.SURFACE_SUBTLE,
                radiusDp = 11f,
                strokeColor = PopupColors.HAIRLINE
            )
        }
        if (path.size > 1) {
            val backChip = TextView(activity).apply {
                text = "‹ 返回"
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(PopupColors.ACTION)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                isClickable = true
                isFocusable = true
                background = HalcyonModalStyle.roundedRipple(
                    activity,
                    radiusDp = 8f,
                    fillColor = HalcyonModalStyle.withAlpha(PopupColors.ACTION, 0.14f)
                )
                setOnClickListener {
                    path.removeAt(path.lastIndex)
                    load(reset = true)
                }
            }
            bar.addView(backChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        val trail = path.joinToString(" / ") { it.name }
        val trailView = TextView(activity).apply {
            text = trail
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (path.size > 1) PopupColors.PRIMARY_SOFT else PopupColors.SECONDARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            if (path.size > 1) {
                isClickable = true
                isFocusable = true
                setOnClickListener { showParentJumpModal() }
            }
        }
        bar.addView(trailView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        breadcrumbs.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        rows.removeAllViews()
        var idx = 0
        for (folder in folders.values) {
            if (idx++ > 0) rows.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
            rows.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = folder.name,
                showChevron = true
            ) {
                path.add(folder)
                load(reset = true)
            })
        }
        if (offset != null && !loading) {
            if (idx > 0) rows.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
            rows.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = "加载更多目录…",
                accent = true
            ) { load(reset = false) })
        }
        HalcyonModalStyle.setButtonEnabled(createButton, !loading)
    }

    private fun showParentJumpModal() {
        val jump = HalcyonModalDialog(activity, assets, "转到上级目录")
        jump.addDivider()
        val list = Pan115SettingsViews.column(activity).apply {
            setPadding(
                Pan115SettingsViews.dp(activity, 8),
                Pan115SettingsViews.dp(activity, 6),
                Pan115SettingsViews.dp(activity, 8),
                Pan115SettingsViews.dp(activity, 6)
            )
        }
        val parents = path.dropLast(1)
        parents.forEachIndexed { index, folder ->
            if (index > 0) list.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp = 12))
            list.addView(HalcyonModalStyle.createChoiceRow(
                context = activity,
                assets = assets,
                label = folder.name,
                showChevron = true
            ) {
                jump.dismiss()
                path.subList(index + 1, path.size).clear()
                load(reset = true)
            })
        }
        jump.addBodyView(list)
        jump.addFooterButton("取消", ModalButtonStyle.SUBTLE)
        jump.show()
    }

    private fun create() {
        val parent = path.last()
        Pan115SettingsViews.prompt(activity, "新建文件夹", "", assets) { name ->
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
                if (modal.isShowing && request === cancellation) {
                    path.add(folder)
                    load(reset = true)
                }
            }, {
                if (modal.isShowing && request === cancellation) {
                    loading = false
                    status.text = it
                    status.visibility = View.VISIBLE
                    render()
                }
            })
        }
    }
}
