package io.github.neutronlyrichook

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import org.json.JSONObject

/** The ColorOS 17 lockscreen card gives the Bridge action and the heart the same slot. */
internal object LockscreenFavoriteHook {
    private const val TAG = "NeutronLyricHook"
    private const val SYSTEM_UI = "com.android.systemui"
    private const val PLUGIN = "com.oplus.systemui.plugins"
    private const val SECTION = "$PLUGIN.shared.template.section.media."
    private const val MODEL = "$PLUGIN.shared.data.media.model."
    private const val TRANSLATION_ON = "翻译：开启"
    private const val TRANSLATION_OFF = "翻译：关闭"
    // Lyricon checks this tag before taking over the same lockscreen slot.
    private const val HEART_VIEW_TAG = "io.github.neutronlyrichook.lockscreen.heart"
    private val main = Handler(Looper.getMainLooper())
    private val resolving = Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val nextProbeAt = WeakHashMap<ClassLoader, Long>()
    private val sessions = mutableMapOf<String, Session>()
    private val bindings = WeakHashMap<View, WeakReference<Binding>>()
    private val translationActions = WeakHashMap<View, Boolean>()
    private val pendingFluidCards = WeakHashMap<View, View.OnAttachStateChangeListener>()
    private var observedSessions: MediaSessionManager? = null
    private val activeSessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener {
        bindings.values.mapNotNull { it.get() }.forEach(Binding::refresh)
    }

    private data class Session(val id: String, val token: MediaSession.Token)
    private data class Card(val id: String, val title: String, val artist: String)
    private data class Selection(val token: MediaSession.Token, val track: LockscreenMediaCommand.Track)
    private data class HiddenAction(val alpha: Float, val accessibility: Int)

    fun install(loader: ClassLoader) {
        log("initializing ColorOS lockscreen heart hooks")
        // ColorOS 17 populates the OPlus loader's package filter in its factory.
        observePluginLoader(loader, "PluginFactory", "createClassLoader")
        observePluginLoader(loader, "PluginContextWrapper", "getClassLoader")
        runCatching {
            val data = loader.loadClass("com.oplus.systemui.seedlingservice.mediaControl.SeedlingMediaData")
            val host = loader.loadClass("com.oplus.systemui.media.seedling.OplusSeedlingMediaDataCombineLatest")
            val getPackage = data.getMethod("getPackageName")
            val getPlayerId = data.getMethod("getPlayerId")
            val getToken = data.getMethod("getToken")
            val onLoaded = host.getDeclaredMethod(
                "onMediaDataLoaded", String::class.java, data, Int::class.javaPrimitiveType
            )
            val onRemoved = host.getDeclaredMethod("onMediaDataRemoved", String::class.java)
            after(onLoaded) { call ->
                val key = call.args[0] as? String ?: return@after
                val item = call.args[1]
                val session = if (item != null && getPackage.invoke(item) == HookEntry.TARGET_PKG) {
                    val id = getPlayerId.invoke(item) as? String
                    val token = getToken.invoke(item) as? MediaSession.Token
                    if (!id.isNullOrBlank() && token != null) Session(id, token) else null
                } else null
                onMain { rememberSession(key, session) }
            }
            after(onRemoved) { call ->
                val key = call.args[0] as? String ?: return@after
                onMain { rememberSession(key, null) }
            }
        }.onFailure { log("lockscreen session index unavailable", it) }
        installCardHooks(loader)
    }

    private fun observePluginLoader(loader: ClassLoader, owner: String, method: String) {
        runCatching {
            val type = loader.loadClass("com.android.systemui.shared.plugins.PluginInstance\$$owner")
            after(type.getDeclaredMethod(method)) { call ->
                val pluginLoader = call.result as? ClassLoader ?: return@after
                installCardHooks(pluginLoader, factoryReady = owner == "PluginFactory")
            }
        }.onFailure { log("lockscreen plugin loader hook unavailable: $owner", it) }
    }

    @Synchronized
    private fun installCardHooks(loader: ClassLoader, factoryReady: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!factoryReady && now < (nextProbeAt[loader] ?: 0L)) return
        if (!resolving.add(loader)) return
        nextProbeAt[loader] = now + 1_000L
        try {
            val adapter = runCatching { loader.loadClass(SECTION + "b1") }.getOrNull() ?: return
            if (adapter in installed) return
            val holder = loader.loadClass(SECTION + "c1")
            val section = loader.loadClass(SECTION + "s1")
            val action = loader.loadClass(MODEL + "o")
            val holderSection = holder.field("b")
            val holderModel = holder.field("d")
            val leftField = section.field("v")
            val modelClass = loader.loadClass(MODEL + "k")
            val cardData = modelClass.field("c")
            val cardInfo = loader.loadClass(MODEL + "u").field("a")
            val info = loader.loadClass(MODEL + "t")
            val id = info.field("a")
            val title = info.field("h")
            val artist = info.field("i")
            val player = info.field("m")

            fun leftFor(row: Any): View? = holderSection.get(row)?.let { leftField.get(it) as? View }
            fun readModel(model: Any?): Card? {
                if (model == null || !modelClass.isInstance(model)) return null
                val data = cardData.get(model) ?: return null
                val song = cardInfo.get(data) ?: return null
                if (player.get(song) != HookEntry.TARGET_PKG) return null
                return Card(id.get(song) as? String ?: return null,
                    title.get(song)?.toString().orEmpty(), artist.get(song)?.toString().orEmpty())
            }

            // Seedling's expanded window constructs this section without the lockscreen adapter.
            val fluidModel = runCatching {
                val sectionModel = section.field("k")
                val flow = sectionModel.type.field("f")
                val getValue = flow.type.getMethod("getValue")
                val read: (Any) -> Any? = { owner ->
                    sectionModel.get(owner)?.let(flow::get)?.let { getValue.invoke(it) }
                }
                read
            }.getOrNull()

            fun refreshFluidCard(owner: Any, left: View) {
                val read = fluidModel ?: return
                if (left.isAttachedToWindow) {
                    if (isFluidCloud(left)) bindCard(left, readModel(read(owner)), fluidCloud = true)
                    return
                }
                if (pendingFluidCards.containsKey(left)) return
                val ownerRef = WeakReference(owner)
                val attach = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) {
                        view.removeOnAttachStateChangeListener(this)
                        pendingFluidCards.remove(view)
                        runCatching { ownerRef.get()?.let { refreshFluidCard(it, view) } }
                            .onFailure { log("Fluid Cloud favorite binding failed", it) }
                    }

                    override fun onViewDetachedFromWindow(view: View) = Unit
                }
                pendingFluidCards[left] = attach
                left.addOnAttachStateChangeListener(attach)
            }

            val bind = adapter.declaredMethods.single { it.name == "onBindViewHolder" && it.parameterCount == 2 }
            val recycle = adapter.declaredMethods.single { it.name == "onViewRecycled" && it.parameterCount == 1 }
            val updateIcon = section.getDeclaredMethod("H", leftField.type, action, Boolean::class.javaPrimitiveType)
            val updateClick = section.getDeclaredMethod("t", View::class.java, action, action,
                loader.loadClass(SECTION + "j1"))
            val actionId = action.field("a")
            after(bind) { call ->
                val row = call.args.firstOrNull()?.takeIf(holder::isInstance) ?: return@after
                val left = leftFor(row) ?: return@after
                val card = readModel(holderModel.get(row))
                onMain { if (!isFluidCloud(left)) bindCard(left, card, fluidCloud = false) }
            }
            before(recycle) { call ->
                val row = call.args.firstOrNull()?.takeIf(holder::isInstance) ?: return@before
                val left = leftFor(row) ?: return@before
                onMain { bindings[left]?.get()?.dispose() }
            }
            for (method in listOf(updateIcon, updateClick)) after(method) { call ->
                val left = call.args[0] as? View ?: return@after
                val model = call.args[1]
                val translation = model != null && actionId.get(model) == LockscreenMediaCommand.BRIDGE_TRANSLATION
                val owner = call.thisObject
                onMain {
                    if (method == updateClick) translationActions[left] = translation
                    if (owner != null && leftField.get(owner) === left && isFluidCloud(left)) {
                        refreshFluidCard(owner, left)
                    } else {
                        bindings[left]?.get()?.refresh()
                    }
                }
            }
            if (fluidModel != null) after(section.getDeclaredMethod("b")) { call ->
                val owner = call.thisObject ?: return@after
                val left = leftField.get(owner) as? View ?: return@after
                onMain { refreshFluidCard(owner, left) }
            }
            installed.add(adapter)
            log("ColorOS lockscreen heart hooks installed")
        } catch (error: Throwable) {
            log("ColorOS lockscreen card unavailable", error)
        } finally {
            resolving.remove(loader)
        }
    }

    private fun isFluidCloud(view: View): Boolean =
        (view.rootView.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "SeedlingCard"

    private fun bindCard(left: View, card: Card?, fluidCloud: Boolean) {
        val previous = bindings[left]?.get()
        if (card != null && previous != null && previous.fluidCloud == fluidCloud) {
            previous.bind(card)
            return
        }
        previous?.dispose()
        if (card != null) Binding(left, card, fluidCloud).also {
            bindings[left] = WeakReference(it)
        }.start()
    }

    private fun rememberSession(key: String, session: Session?) {
        val old = if (session == null) sessions.remove(key) else sessions.put(key, session)
        if (old == session) return
        bindings.values.mapNotNull { it.get() }.forEach {
            if (it.card.id == old?.id || it.card.id == session?.id) it.refresh()
        }
    }

    private fun controllerFor(context: Context, card: Card): MediaController? {
        val known = sessions.values.filter { it.id == card.id }.map { it.token }.distinct()
        val manager = observedSessions ?: context.getSystemService(MediaSessionManager::class.java)?.also {
            it.addOnActiveSessionsChangedListener(activeSessionsChanged, null, main)
            observedSessions = it
        } ?: return null
        val active = manager.getActiveSessions(null).filter { it.packageName == HookEntry.TARGET_PKG }
        val linked = active.filter { it.sessionToken in known }
        val candidates = linked.ifEmpty { active }
        // The Seedling playerId identifies the session even when the card's visible title is
        // a lyric line. Title and artist only disambiguate multiple live Neutron sessions.
        return candidates.singleOrNull() ?: candidates.singleOrNull { media ->
            media.metadata?.let(LockscreenMediaCommand::track)?.let { card.matches(it) } == true
        }
    }

    private fun Card.matches(track: LockscreenMediaCommand.Track): Boolean =
        title.trim().equals(track.title.trim(), ignoreCase = true) &&
            (artist.isBlank() || artist.trim().equals(track.artist.trim(), ignoreCase = true))

    private fun systemUiContext(view: View): Context? {
        view.context.applicationContext?.takeIf { it.packageName == SYSTEM_UI }?.let { return it }
        // The plugin's view context has another package name and UID. MediaSession validates
        // the package supplied by MediaController against the actual Binder caller (SystemUI).
        val activityThread = XposedHelpers.findClass("android.app.ActivityThread", null)
        return (XposedHelpers.callStaticMethod(activityThread, "currentApplication") as? Context)
            ?.takeIf { it.packageName == SYSTEM_UI }
    }

    private class Binding(private val native: View, var card: Card, val fluidCloud: Boolean) :
        View.OnAttachStateChangeListener {
        private var hostContext: Context? = null
        private var controller: MediaController? = null
        private var registeredSelection: Selection? = null
        private var button: HeartView? = null
        private var hiddenAction: HiddenAction? = null
        private var slotVisibility: Int? = null
        private var pressed: Selection? = null
        private var layoutObserver: ViewTreeObserver? = null
        private var lastBindingStatus: String? = null
        private val refreshAfterBind = Runnable { refresh() }
        private val maintainSlot = ViewTreeObserver.OnPreDrawListener {
            val heart = button
            val slot = heart?.parent as? FrameLayout
            if (heart != null && slot != null && native.parent === slot) {
                maintainHeart(slot, heart)
            }
            true
        }
        private val updates = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
            override fun onSessionDestroyed() {
                setController(null)
                registeredSelection = null
                button?.showUnavailable()
                scheduleRefresh()
            }
        }

        fun start() {
            native.addOnAttachStateChangeListener(this)
            if (native.isAttachedToWindow) onViewAttachedToWindow(native)
        }

        fun bind(next: Card) {
            card = next
            refresh()
            scheduleRefresh()
        }

        override fun onViewAttachedToWindow(v: View) {
            stopObservingLayout()
            layoutObserver = native.viewTreeObserver.also { it.addOnPreDrawListener(maintainSlot) }
            refresh()
            scheduleRefresh()
        }

        override fun onViewDetachedFromWindow(v: View) {
            stopObservingLayout()
            main.removeCallbacks(refreshAfterBind)
            unbind()
        }

        private fun scheduleRefresh() {
            main.removeCallbacks(refreshAfterBind)
            if (native.isAttachedToWindow) main.postDelayed(refreshAfterBind, 200L)
        }

        private fun stopObservingLayout() {
            layoutObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(maintainSlot)
            layoutObserver = null
        }

        fun dispose() {
            native.removeOnAttachStateChangeListener(this)
            bindings.remove(native)
            onViewDetachedFromWindow(native)
        }

        private fun unbind() {
            setController(null)
            removeHeart()
            pressed = null
            registeredSelection = null
            lastBindingStatus = null
        }

        private fun setController(next: MediaController?) {
            if (controller === next) return
            controller?.unregisterCallback(updates)
            controller = null
            next?.registerCallback(updates, main)
            controller = next
        }

        fun refresh() {
            val parent = native.parent as? FrameLayout
            if (!native.isAttachedToWindow || parent == null || (fluidCloud && !isFluidCloud(native))) return unbind()
            runCatching {
                if (button?.parent !== parent) removeHeart()
                val heart = button ?: addHeart(parent)
                maintainHeart(parent, heart)
                val context = hostContext ?: systemUiContext(native)?.also { hostContext = it }
                    ?: return@runCatching waitingFor(heart, "SystemUI context")
                val candidate = controllerFor(context, card) ?: return@runCatching waitingFor(heart, "session token")
                val media = controller?.takeIf { it.sessionToken == candidate.sessionToken }
                    ?: candidate.also(::setController)
                val selection = selection() ?: return@runCatching waitingFor(heart, "matching track metadata")
                val favorited = media.metadata?.let(::heartRating)?.hasHeart() == true
                lastBindingStatus = null
                heart.showFavorite(favorited)
                if (!fluidCloud && registeredSelection != selection) {
                    media.transportControls.sendCustomAction(LockscreenMediaCommand.BIND_HEART, selection.track.toExtras())
                    if (registeredSelection?.token != selection.token) log("lockscreen heart bound to Neutron session")
                    registeredSelection = selection
                }
            }.onFailure { log("lockscreen heart refresh failed", it) }
        }

        private fun waitingFor(heart: HeartView, reason: String) {
            heart.showUnavailable()
            if (lastBindingStatus != reason) {
                lastBindingStatus = reason
                log("lockscreen heart waiting for $reason")
            }
        }

        private fun selection(): Selection? {
            val media = controller ?: return null
            if (media.packageName != HookEntry.TARGET_PKG) return null
            val track = media.metadata?.let(LockscreenMediaCommand::track) ?: return null
            return Selection(media.sessionToken, track)
        }

        private fun gestureSelection(): Selection? {
            if (button?.let { it.isShown && it.isEnabled } != true || !native.isAttachedToWindow) return null
            val context = hostContext ?: return null
            if (fluidCloud) {
                if (!isFluidCloud(native)) return null
            } else if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true) {
                return null
            }
            return selection()?.takeIf {
                (pressed == null || pressed == it) && controllerFor(context, card)?.sessionToken == it.token
            }
        }

        private fun addHeart(parent: FrameLayout): HeartView = HeartView(native.context).also { heart ->
            val width = native.layoutParams?.width?.takeIf { it > 0 } ?: FrameLayout.LayoutParams.MATCH_PARENT
            val height = native.layoutParams?.height?.takeIf { it > 0 } ?: FrameLayout.LayoutParams.MATCH_PARENT
            heart.tag = HEART_VIEW_TAG
            parent.addView(heart, FrameLayout.LayoutParams(width, height, Gravity.CENTER))
            button = heart
            heart.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> pressed = selection()
                    MotionEvent.ACTION_UP -> {
                        val ending = pressed
                        heart.postDelayed({ if (pressed === ending) pressed = null }, 100L)
                    }
                    MotionEvent.ACTION_CANCEL -> pressed = null
                }
                false
            }
            heart.setOnClickListener {
                runCatching {
                    val target = gestureSelection() ?: return@runCatching
                    val media = controller ?: return@runCatching
                    media.transportControls.sendCustomAction(LockscreenMediaCommand.TOGGLE_HEART, target.track.toExtras())
                }.onFailure { log("lockscreen rating failed", it) }
            }
            if (!fluidCloud) {
                heart.setOnLongClickListener {
                    runCatching { toggleTranslation() }.onFailure { log("lockscreen translation failed", it) }
                    true
                }
            }
        }

        private fun showSlot(slot: FrameLayout) {
            if (slot.visibility == View.VISIBLE) return
            slotVisibility = slot.visibility
            slot.visibility = View.VISIBLE
        }

        private fun maintainHeart(slot: FrameLayout, heart: HeartView) {
            showSlot(slot)
            hideNativeAction()
            // The hidden native view still has its click listener for the translation proxy.
            if (heart.z <= native.z) heart.z = native.z + 1f
        }

        private fun hideNativeAction() {
            val previous = hiddenAction
            if (previous == null || native.alpha != 0f) {
                hiddenAction = HiddenAction(
                    native.alpha,
                    previous?.accessibility ?: native.importantForAccessibility
                )
            }
            // Reassert at pre-draw after vendor animations. Keep the original dimensions and
            // click listener so a long press can still invoke the Bridge action.
            if (native.alpha != 0f) native.alpha = 0f
            if (native.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                native.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }

        private fun removeHeart() {
            val heart = button ?: return
            button = null
            val slot = heart.parent as? FrameLayout
            slot?.removeView(heart)
            slotVisibility?.let { if (slot?.visibility == View.VISIBLE) slot.visibility = it }
            slotVisibility = null
            val previous = hiddenAction ?: return
            hiddenAction = null
            if (native.alpha == 0f) native.alpha = previous.alpha
            if (native.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                native.importantForAccessibility = previous.accessibility
            }
        }

        private fun toggleTranslation() {
            val target = gestureSelection() ?: return
            val media = controller ?: return
            val context = hostContext ?: return
            val payload = media.metadata?.getString(LockscreenMediaCommand.LYRIC_INFO).orEmpty()
            val translated = runCatching { JSONObject(payload).optString("translationLyric").isNotBlank() }
                .getOrDefault(false)
            if (!translated) {
                media.transportControls.sendCustomAction(LockscreenMediaCommand.REQUEST_TRANSLATION, target.track.toExtras())
                return
            }
            val label = native.contentDescription?.toString()
            if ((translationActions[native] == true || label == TRANSLATION_ON || label == TRANSLATION_OFF) &&
                native.isEnabled && native.hasOnClickListeners() && native.performClick()
            ) {
                val message = when (label) {
                    TRANSLATION_ON -> "已隐藏译文"
                    TRANSLATION_OFF -> "已显示译文"
                    else -> null
                }
                message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                log("lockscreen heart invoked the Bridge translation action")
                return
            }
            Toast.makeText(context, "当前翻译开关不可用，请检查 Bridge 的锁屏翻译按钮设置",
                Toast.LENGTH_SHORT).show()
        }
    }

    private fun heartRating(meta: MediaMetadata): Rating? =
        meta.getRating(MediaMetadata.METADATA_KEY_USER_RATING)?.takeIf { it.ratingStyle == Rating.RATING_HEART }

    private class HeartView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 1.6f
            strokeJoin = Paint.Join.ROUND
        }
        private val heart = Path().apply {
            moveTo(12f, 20.5f)
            cubicTo(10f, 19.2f, 2.4f, 13.6f, 2.4f, 8.7f)
            cubicTo(2.4f, 3.8f, 8.4f, 2f, 12f, 6.4f)
            cubicTo(15.6f, 2f, 21.6f, 3.8f, 21.6f, 8.7f)
            cubicTo(21.6f, 13.6f, 14f, 19.2f, 12f, 20.5f)
            close()
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
        }

        fun showFavorite(favorite: Boolean) {
            isEnabled = true
            isSelected = favorite
            contentDescription = if (favorite) "取消收藏，长按切换翻译" else "收藏，长按切换翻译"
            invalidate()
        }

        fun showUnavailable() {
            if (!isEnabled) return
            isEnabled = false
            isSelected = false
            contentDescription = "收藏，正在连接播放器"
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val size = minOf(width, height, (24 * resources.displayMetrics.density).toInt()).toFloat()
            canvas.save()
            canvas.translate((width - size) / 2f, (height - size) / 2f)
            canvas.scale(size / 24f, size / 24f)
            paint.style = if (isSelected) Paint.Style.FILL else Paint.Style.STROKE
            canvas.drawPath(heart, paint)
            canvas.restore()
        }
    }

    private fun Class<*>.field(name: String): Field = getDeclaredField(name).apply { isAccessible = true }

    private fun after(method: Method, block: (XC_MethodHook.MethodHookParam) -> Unit) {
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!param.hasThrowable()) runCatching { block(param) }.onFailure { log("card hook failed", it) }
            }
        })
    }

    private fun before(method: Method, block: (XC_MethodHook.MethodHookParam) -> Unit) {
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { block(param) }.onFailure { log("card recycle hook failed", it) }
            }
        })
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else main.post { runCatching(block).onFailure { log("card update failed", it) } }
    }

    private fun log(message: String, error: Throwable? = null) {
        XposedBridge.log("$TAG: $message" + (error?.let { ": ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }
}
