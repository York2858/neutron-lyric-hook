package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSession
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.util.WeakHashMap

class HookEntry : IXposedHookLoadPackage {
    companion object {
        private const val TAG = "NeutronLyricHook"
        private const val MODULE_PKG = "io.github.neutronlyrichook"
        private const val TARGET_PKG = "com.neutroncode.mp"
        private val controllers = WeakHashMap<Activity, LyricOverlayController>()

        @Volatile
        private var nativeLoaded = false

        @Volatile
        private var nativeHooked = false

        @JvmStatic
        external fun nativeInstall(): Boolean

        @JvmStatic
        external fun nativeGetActiveContainer(outGuidTypeShuffle: LongArray): Boolean

        @JvmStatic
        external fun nativeIsLyricsWidgetOpen(): Boolean

        @JvmStatic
        external fun nativeGetActiveQueueGuids(outMeta: LongArray): LongArray?

        @JvmStatic
        external fun nativeApplyShuffleOrder(
            orderedGuids: LongArray?,
            currentGuid: Long,
            forceFreshShuffle: Boolean
        ): Boolean

        @JvmStatic
        external fun nativeMoveActiveQueueTrack(
            fromGuid: Long,
            toGuid: Long,
            placeAfter: Boolean
        ): Boolean

        fun isNativeHookReady(): Boolean = nativeHooked

        fun getLiveActiveContainer(): Triple<Long, Int, Boolean>? {
            if (!nativeHooked) return null
            return runCatching {
                val out = LongArray(3)
                if (nativeGetActiveContainer(out)) {
                    Triple(out[0], out[1].toInt(), out[2] != 0L)
                } else null
            }.getOrNull()
        }

        fun isNativeLyricsWidgetOpen(): Boolean {
            if (!nativeHooked) return false
            return runCatching { nativeIsLyricsWidgetOpen() }.getOrDefault(false)
        }

        fun getLiveActiveQueue(): LiveActiveQueue? {
            if (!nativeHooked) return null
            return runCatching {
                val meta = LongArray(5)
                val raw = nativeGetActiveQueueGuids(meta) ?: return null
                if (raw.isEmpty()) return null
                LiveActiveQueue(
                    pGuid = meta[0],
                    pType = meta[1].toInt(),
                    isShuffled = meta[2] != 0L,
                    currentGuid = meta[3],
                    currentIndex = meta[4].toInt(),
                    guids = raw.toList()
                )
            }.getOrNull()
        }

        fun applyDeterministicShuffleOrder(
            orderedGuids: LongArray?,
            currentGuid: Long,
            forceFreshShuffle: Boolean
        ): Boolean {
            if (!nativeHooked) return false
            return runCatching {
                nativeApplyShuffleOrder(orderedGuids, currentGuid, forceFreshShuffle)
            }.getOrDefault(false)
        }

        fun moveLiveActiveQueueTrack(fromGuid: Long, toGuid: Long, placeAfter: Boolean): Boolean {
            if (!nativeHooked) return false
            return runCatching {
                nativeMoveActiveQueueTrack(fromGuid, toGuid, placeAfter)
            }.getOrDefault(false)
        }

        @JvmStatic
        fun onNativeLyricsOpenChanged(open: Boolean) {
            PlaybackStateStore.setNativeLyricsOpen(open)
        }

        @SuppressLint("UnsafeDynamicallyLoadedCode")
        @Synchronized
        fun ensureNativeHookInstalled(context: Context?) {
            if (nativeHooked) return
            if (!nativeLoaded && context != null) {
                try {
                    val appInfo = context.packageManager.getApplicationInfo(MODULE_PKG, 0)
                    val soFile = File(appInfo.nativeLibraryDir, "libneutronlyrichook.so")
                    if (soFile.exists()) {
                        System.load(soFile.absolutePath)
                    } else {
                        System.load("${appInfo.sourceDir}!/lib/arm64-v8a/libneutronlyrichook.so")
                    }
                    nativeLoaded = true
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: Failed to load native hook lib: ${t.message}")
                    return
                }
            }
            if (nativeLoaded && !nativeHooked) {
                try {
                    nativeHooked = nativeInstall()
                    XposedBridge.log("$TAG: nativeInstall() -> $nativeHooked")
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: nativeInstall() exception: ${t.message}")
                }
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PKG) return
        XposedBridge.log("$TAG: Loaded in ${lpparam.packageName} (${lpparam.processName})")

        hookService(lpparam.classLoader)
        hookCoreActivity(lpparam.classLoader)
        hookMediaSessionMetadata()
    }

    private fun hookMediaSessionMetadata() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaSession::class.java,
                "setMetadata",
                MediaMetadata::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val meta = param.args[0] as? MediaMetadata ?: return
                        val lyricInfo = runCatching { meta.getString("lyricInfo") }.getOrNull()
                        if (!lyricInfo.isNullOrBlank()) {
                            val titleHint = runCatching {
                                meta.getString(MediaMetadata.METADATA_KEY_TITLE)
                            }.getOrNull().orEmpty()
                            PlaybackStateStore.onLocalProviderMetadataJson(titleHint, lyricInfo)
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: MediaSession.setMetadata hook failed: ${it.message}")
        }
    }

    private fun hookService(cl: ClassLoader) {
        val serviceCls = XposedHelpers.findClassIfExists("com.neutroncode.mp.NeutronMPService", cl) ?: run {
            XposedBridge.log("$TAG: NeutronMPService not found")
            return
        }

        XposedHelpers.findAndHookMethod(serviceCls, "onCreate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val service = param.thisObject
                ensureNativeHookInstalled(service as? Context)
                PlaybackStateStore.attachService(service)
            }
        })

        XposedHelpers.findAndHookMethod(serviceCls, "onDestroy", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                PlaybackStateStore.detachService(param.thisObject)
            }
        })

        XposedHelpers.findAndHookMethod(
            serviceCls,
            "A3",
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val state = param.args[0] as Int
                    val guid = param.args[1] as Long
                    val artist = (param.args[2] as? String).orEmpty()
                    val album = (param.args[4] as? String).orEmpty()
                    val title = (param.args[5] as? String).orEmpty()
                    val posMs = param.args[6] as Long
                    val remMs = param.args[7] as Long
                    PlaybackStateStore.onTrackState(
                        service = param.thisObject,
                        state = state,
                        guid = guid,
                        artist = artist,
                        album = album,
                        title = title,
                        posMs = posMs,
                        durationMs = (posMs + remMs).coerceAtLeast(0L)
                    )
                }
            }
        )

        val progressInfoCls = XposedHelpers.findClassIfExists("com.neutroncode.mp.NeutronMPService\$p0", cl)
        if (progressInfoCls != null) {
            XposedHelpers.findAndHookMethod(serviceCls, "y3", progressInfoCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val p0 = param.args[0] ?: return
                    val posMs = XposedHelpers.getLongField(p0, "h")
                    val remMs = XposedHelpers.getLongField(p0, "i")
                    PlaybackStateStore.onProgress(posMs, remMs)
                }
            })
        }

        val artInfoCls = XposedHelpers.findClassIfExists("com.neutroncode.mp.NeutronMPService\$o0", cl)
        if (artInfoCls != null) {
            XposedHelpers.findAndHookMethod(serviceCls, "x3", artInfoCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val bmp = runCatching { XposedHelpers.callMethod(param.thisObject, "q2") as? Bitmap }.getOrNull()
                        ?: runCatching { XposedHelpers.getObjectField(param.thisObject, "m0") as? Bitmap }.getOrNull()
                    PlaybackStateStore.onAlbumArtUpdated(bmp)
                }
            })
        }

        for (methodName in listOf("z3", "K2")) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    serviceCls,
                    methodName,
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val guid = param.args[0] as Long
                            val rating = param.args[1] as Int
                            PlaybackStateStore.onRatingUpdated(param.thisObject, guid, rating)
                        }
                    }
                )
            }
        }

        for (modeMethod in listOf("T4", "S4")) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    serviceCls,
                    modeMethod,
                    Boolean::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            PlaybackStateStore.refreshModes(param.thisObject)
                        }
                    }
                )
            }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                serviceCls,
                "v3",
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args[0] as? String
                        if (key == "Shuffle" || key == "Loop" || key == "LoopMode") {
                            PlaybackStateStore.refreshModes(param.thisObject)
                        }
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                serviceCls,
                "U3",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cmd = param.args[0] as Int
                        val value = param.args[1] as Int
                        if (cmd == 33) {
                            PlaybackStateStore.onUserRatingCommand(param.thisObject, value)
                        }
                    }
                }
            )
        }
    }

    private fun hookCoreActivity(cl: ClassLoader) {
        val coreCls = XposedHelpers.findClassIfExists("com.neutroncode.mp.NeutronMPCore", cl) ?: run {
            XposedBridge.log("$TAG: NeutronMPCore not found")
            return
        }

        fun getOrCreateController(activity: Activity): LyricOverlayController {
            return controllers.getOrPut(activity) { LyricOverlayController(activity) }
        }

        val initRenderMethod = coreCls.declaredMethods.firstOrNull {
            (it.name == "f0" || it.name == "g0") &&
                it.parameterCount == 0 &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        if (initRenderMethod != null) {
            XposedBridge.hookMethod(initRenderMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as Activity
                    ensureNativeHookInstalled(activity)
                    activity.runOnUiThread {
                        val controller = getOrCreateController(activity)
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            controller.onResume()
                        }
                    }
                }
            })
        } else {
            XposedBridge.log("$TAG: No zero-arg boolean f0/g0 found on NeutronMPCore")
        }

        XposedHelpers.findAndHookMethod(coreCls, "onResume", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as Activity
                ensureNativeHookInstalled(activity)
                getOrCreateController(activity).onResume()
            }
        })

        XposedHelpers.findAndHookMethod(coreCls, "onPause", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as Activity
                controllers[activity]?.onPause()
            }
        })

        XposedHelpers.findAndHookMethod(coreCls, "onDestroy", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as Activity
                controllers.remove(activity)?.onDestroy()
            }
        })

        XposedHelpers.findAndHookMethod(
            coreCls,
            "onConfigurationChanged",
            Configuration::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as Activity
                    val cfg = param.args[0] as? Configuration ?: return
                    controllers[activity]?.onConfigurationChanged(cfg)
                }
            }
        )
    }
}
