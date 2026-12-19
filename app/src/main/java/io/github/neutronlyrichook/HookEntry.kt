package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

class HookEntry : IXposedHookLoadPackage {
    companion object {
        private const val TAG = "NeutronLyricHook"
        private const val MODULE_PKG = "io.github.neutronlyrichook"
        internal const val TARGET_PKG = "com.neutroncode.mp"
        private const val SYSTEMUI_PKG = "com.android.systemui"
        private const val OPLUS_LYRIC_ENTRANCE_ALL = 52
        private val controllers = WeakHashMap<Activity, LyricOverlayController>()

        @Volatile
        private var nativeLoaded = false

        @Volatile
        private var nativeHooked = false

        private val isInternalMediaSessionUpdate = ThreadLocal.withInitial { false }
        private val hookedCallbackOnSetRating = Collections.synchronizedSet(HashSet<Method>())
        private val hookedCustomActionMethods = Collections.synchronizedSet(HashSet<Method>())
        private val callbackSessions =
            Collections.synchronizedMap(WeakHashMap<MediaSession.Callback, WeakReference<MediaSession>>())

        fun pushHeartRatingToMediaSession(session: MediaSession, metadata: MediaMetadata) {
            isInternalMediaSessionUpdate.set(true)
            try {
                runCatching { session.setRatingType(Rating.RATING_HEART) }
                runCatching { session.setMetadata(metadata) }
            } finally {
                isInternalMediaSessionUpdate.set(false)
            }
        }

        /**
         * Publishes a metadata object carrying our `lyricInfo` payload while keeping
         * every host field (title, artist, cover, rating, custom fields) untouched.
         */
        fun pushLyricInfoToMediaSession(session: MediaSession, metadata: MediaMetadata, json: String): Boolean {
            isInternalMediaSessionUpdate.set(true)
            return try {
                session.setMetadata(metadata)
                val applied = session.controller.metadata?.getString(PlaybackMediaSession.LYRIC_INFO_KEY) == json
                if (!applied) XposedBridge.log("$TAG: lyricInfo missing from the player session after publication")
                applied
            } catch (error: Exception) {
                XposedBridge.log("$TAG: lyricInfo publication failed: ${error.javaClass.simpleName}")
                false
            } finally {
                isInternalMediaSessionUpdate.remove()
            }
        }

        fun applyHeartRatingType(session: MediaSession) {
            isInternalMediaSessionUpdate.set(true)
            try {
                runCatching { session.setRatingType(Rating.RATING_HEART) }
            } finally {
                isInternalMediaSessionUpdate.set(false)
            }
        }

        @JvmStatic
        external fun nativeInstall(): Boolean

        @JvmStatic
        private external fun nativeSetPan115Sources(sourceIds: IntArray)

        @JvmStatic
        private external fun nativeHashPath(path: ByteArray): Long

        @JvmStatic
        private external fun nativeExecHostSqlBatch(statements: Array<ByteArray>): Boolean

        internal fun setPan115Sources(sourceIds: IntArray) {
            if (nativeLoaded) runCatching { nativeSetPan115Sources(sourceIds) }
        }

        internal fun hashNeutronPath(path: String): Long =
            if (nativeHooked) runCatching { nativeHashPath(path.toByteArray()) }.getOrDefault(0L) else 0L

        internal fun execHostSqlBatch(statements: List<String>): Boolean =
            nativeHooked && runCatching { nativeExecHostSqlBatch(statements.map { it.toByteArray() }.toTypedArray()) }
                .getOrDefault(false)

        @JvmStatic
        private external fun nativeRequestLibraryUpdate(sourceIds: IntArray, incremental: Boolean): Boolean

        @JvmStatic
        private external fun nativeReloadMetadata(source: Int, guid: Long, path: ByteArray, size: Long, modified: Long): Boolean

        @JvmStatic
        private external fun nativeRefreshSourceMetadata(
            source: Int,
            roots: Array<ByteArray>,
            prevGuids: LongArray,
            prevSizes: LongArray,
            prevModifieds: LongArray,
            prevWholeSecOnly: Boolean,
            skipGuids: LongArray,
            outCounts: IntArray
        ): LongArray?

        @Volatile
        private var activeMetadataProgressListener: ((Int, Int, Int) -> Unit)? = null

        @JvmStatic
        fun onNativeMetadataRefreshProgress(checked: Int, updated: Int, failed: Int) {
            activeMetadataProgressListener?.invoke(checked, updated, failed)
        }

        internal fun reloadMetadata(source: Long, guid: Long, path: String, stamp: TrackStamp): Boolean =
            nativeHooked && runCatching {
                nativeReloadMetadata(source.toInt(), guid, path.toByteArray(), stamp.size, stamp.modified)
            }.getOrDefault(false)

        internal class NativeSourceRefreshResult(
            val checked: Int,
            val updated: Int,
            val failed: Int,
            val cacheChanged: Boolean,
            val packedStamps: LongArray
        )

        internal fun refreshSourceMetadata(
            source: Long,
            roots: List<String>,
            prevGuids: LongArray,
            prevSizes: LongArray,
            prevModifieds: LongArray,
            prevWholeSecOnly: Boolean,
            skipGuids: LongArray,
            onProgress: (checked: Int, updated: Int, failed: Int) -> Unit
        ): NativeSourceRefreshResult? {
            if (!nativeHooked || roots.isEmpty()) return null
            val outCounts = IntArray(4)
            val rootBytes = Array(roots.size) { roots[it].toByteArray(Charsets.UTF_8) }
            activeMetadataProgressListener = onProgress
            return try {
                val packed = runCatching {
                    nativeRefreshSourceMetadata(
                        source.toInt(),
                        rootBytes,
                        prevGuids,
                        prevSizes,
                        prevModifieds,
                        prevWholeSecOnly,
                        skipGuids,
                        outCounts
                    )
                }.getOrNull() ?: return null
                NativeSourceRefreshResult(
                    checked = outCounts[0],
                    updated = outCounts[1],
                    failed = outCounts[2],
                    cacheChanged = outCounts[3] != 0,
                    packedStamps = packed
                )
            } finally {
                activeMetadataProgressListener = null
            }
        }

        @JvmStatic
        private external fun nativeAnalysis(guid: Long, path: ByteArray?, mode: Int, album: Long, genre: Int, directory: Long): Int

        @JvmStatic
        private external fun nativeReadBpms(ids: LongArray): IntArray?

        @JvmStatic
        private external fun nativeTakeAnalysis(guid: Long): DoubleArray?

        @JvmStatic
        private external fun nativeGainMode(): Int

        @JvmStatic
        private external fun nativeSetPlaybackGainEnabled(enabled: Boolean)

        @JvmStatic
        private external fun nativeReloadHostLibrary(): Boolean

        @JvmStatic
        private external fun nativeSetLoopbackNetworkAnalysis(mode: Int, enable: Boolean): Boolean

        @JvmStatic
        private external fun nativeSupportsParallelAnalysis(): Boolean

        @JvmStatic
        private external fun nativeCancelParallelAnalysis()

        @JvmStatic
        private external fun nativeAnalyzeTrackParallel(
            guid: Long, path: ByteArray, mode: Int, album: Long, genre: Int, directory: Long,
            allowNetwork: Boolean, outStatus: IntArray
        ): DoubleArray?

        fun supportsParallelAnalysis(): Boolean =
            nativeHooked && runCatching { nativeSupportsParallelAnalysis() }.getOrDefault(false)

        fun cancelParallelAnalysis() {
            if (nativeHooked) runCatching { nativeCancelParallelAnalysis() }
        }

        internal fun analyzeTrackParallel(
            mode: AnalysisMode, track: AnalysisTrack, allowNetwork: Boolean
        ): ParallelAnalysisOutcome {
            if (!nativeHooked) return ParallelAnalysisOutcome(-1, null)
            val status = intArrayOf(-1)
            return runCatching {
                val raw = nativeAnalyzeTrackParallel(
                    track.guid, track.path.toByteArray(Charsets.UTF_8), mode.code, track.album,
                    track.genre, track.directory, allowNetwork, status
                )
                ParallelAnalysisOutcome(status[0], raw)
            }.getOrElse { ParallelAnalysisOutcome(-1, null) }
        }

        fun reloadHostLibrary(): Boolean =
            nativeHooked && runCatching { nativeReloadHostLibrary() }.getOrDefault(false)

        fun setLoopbackNetworkAnalysis(mode: Int, enable: Boolean): Boolean =
            nativeHooked && runCatching { nativeSetLoopbackNetworkAnalysis(mode, enable) }.getOrDefault(false)

        internal fun gainMode(): Int =
            if (!nativeHooked) -1 else runCatching { nativeGainMode() }.getOrDefault(-1)

        internal fun setPlaybackGainEnabled(enabled: Boolean) {
            if (nativeHooked) runCatching { nativeSetPlaybackGainEnabled(enabled) }
                .onFailure { XposedBridge.log("$TAG: playback gain failed: $it") }
        }

        internal fun takeAnalysis(guid: Long): DoubleArray? =
            if (!nativeHooked) null else runCatching { nativeTakeAnalysis(guid) }.getOrNull()

        internal fun readBpms(ids: List<Long>): IntArray? =
            if (!nativeHooked) null else runCatching { nativeReadBpms(ids.toLongArray()) }.getOrNull()

        internal fun analysisRemaining(mode: AnalysisMode, track: AnalysisTrack? = null): Int =
            if (!nativeHooked) -1 else runCatching {
                nativeAnalysis(track?.guid ?: 0L, track?.path?.toByteArray(Charsets.UTF_8),
                    mode.code, track?.album ?: 0L, track?.genre ?: 0, track?.directory ?: 0L)
            }.getOrDefault(-1)

        fun requestLibraryUpdate(sourceIds: IntArray, incremental: Boolean): Boolean =
            nativeHooked && runCatching { nativeRequestLibraryUpdate(sourceIds, incremental) }.getOrDefault(false)

        @JvmStatic
        external fun nativeGetActiveContainer(outGuidTypeShuffle: LongArray): Boolean

        @JvmStatic
        external fun nativeIsLyricsWidgetOpen(): Boolean

        @JvmStatic
        private external fun nativeInsertActiveQueueTracks(
            guids: LongArray, playLater: Boolean, expectedType: Int, expectedGuid: Long, expectedCurrent: Long
        ): Int

        fun insertActiveQueueTracks(guids: LongArray, playLater: Boolean, queue: LiveActiveQueue): Int {
            return runCatching {
                nativeInsertActiveQueueTracks(guids, playLater, queue.pType, queue.pGuid, queue.currentGuid)
            }.getOrElse {
                XposedBridge.log("NeutronLyricHook: queue insertion failed: ${it.message}")
                -1
            }
        }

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

        @JvmStatic
        private external fun nativeApplyLinearQueueMoves(
            expectedType: Int,
            expectedGuid: Long,
            expectedCurrentGuid: Long,
            expectedOrder: LongArray,
            packedMoves: LongArray
        ): Boolean

        fun applyLinearQueueMoves(queue: LiveActiveQueue, moves: List<QueueMoveOp>): Boolean {
            if (!nativeHooked) return false
            if (moves.isEmpty()) return true
            val packed = LongArray(moves.size * 3)
            moves.forEachIndexed { index, move ->
                val offset = index * 3
                packed[offset] = move.fromGuid
                packed[offset + 1] = move.toGuid
                packed[offset + 2] = if (move.placeAfter) 1L else 0L
            }
            return runCatching {
                nativeApplyLinearQueueMoves(
                    queue.pType, queue.pGuid, queue.currentGuid, queue.guids.toLongArray(), packed
                )
            }.getOrDefault(false)
        }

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

        @JvmStatic
        fun onNativeLibraryScanProgress(completedSources: Int, totalSources: Int, scannedFiles: Long, changedSources: Int) {
            PlaybackStateStore.onLibraryScanProgress(completedSources, totalSources, scannedFiles, changedSources)
        }

        @SuppressLint("UnsafeDynamicallyLoadedCode")
        @Synchronized
        fun ensureNativeHookInstalled(context: Context?) {
            if (context != null) LibrarySnapshot.init(context)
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
            if (context != null && nativeHooked) {
                setPlaybackGainEnabled(PlaybackGainSetting.isEnabled(context))
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == SYSTEMUI_PKG) {
            LockscreenFavoriteHook.install(lpparam.classLoader)
            val selector = XposedHelpers.findClassIfExists(
                "com.oplus.systemui.media.controls.pipeline.MediaActionPrioritySelectorImpl",
                lpparam.classLoader
            ) ?: return
            hookSystemUiLyricAdmission(selector)
            hookSystemUiFluidCloudFavorite(selector, lpparam.classLoader)
            return
        }
        if (lpparam.packageName != TARGET_PKG) return
        XposedBridge.log("$TAG: Loaded in ${lpparam.packageName} (${lpparam.processName})")

        if (lpparam.processName == TARGET_PKG) {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val context = param.args[0] as? Context ?: return
                        if (context.packageName != TARGET_PKG) return
                        try {
                            PrivateDatabaseBackup.applyAtColdStart(context)
                        } catch (failure: Exception) {
                            XposedBridge.log(failure)
                            // A failed rollback must not let the native engine open a partial restore.
                            param.throwable = failure
                        }
                    }
                }
            )
        }
        hookService(lpparam.classLoader)
        hookCoreActivity(lpparam.classLoader)
        hookMediaSession()
    }

    private fun hookSystemUiLyricAdmission(selector: Class<*>) {
        // Mirror the Bridge's OPlus entrance policy for Neutron's package only.
        runCatching {
            XposedHelpers.findAndHookMethod(
                selector, "getLyricEntrance", String::class.java,
                object : XC_MethodHook() {
                    private var logged = false

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.args[0] != TARGET_PKG || param.result != 0) return
                        param.result = OPLUS_LYRIC_ENTRANCE_ALL
                        if (!logged) {
                            logged = true
                            XposedBridge.log("$TAG: enabled OPlus lyric entrance for Neutron (0 -> 52)")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: SystemUI getLyricEntrance hook unavailable: ${it.javaClass.simpleName}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                selector, "resolveLyricSupport", String::class.java, MediaMetadata::class.java,
                object : XC_MethodHook() {
                    private var logged = false

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.args[0] != TARGET_PKG || param.result != false) return
                        val metadata = param.args[1] as? MediaMetadata ?: return
                        val hasLyrics = runCatching {
                            val json = JSONObject(metadata.getString(PlaybackMediaSession.LYRIC_INFO_KEY).orEmpty())
                            !json.optBoolean("noLyric") &&
                                (json.optString("lyric").isNotBlank() || json.optString("rawLyric").isNotBlank())
                        }.getOrDefault(false)
                        if (!hasLyrics) return
                        param.result = true
                        if (!logged) {
                            logged = true
                            XposedBridge.log("$TAG: enabled OPlus lyric support for Neutron metadata")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: SystemUI resolveLyricSupport hook unavailable: ${it.javaClass.simpleName}")
        }
    }

    private fun hookSystemUiFluidCloudFavorite(selectorCls: Class<*>, cl: ClassLoader) {
        val rule0Cls = XposedHelpers.findClassIfExists(
            "com.oplus.systemui.media.controls.pipeline.MediaActionPrioritySelectorImpl\$ActionRule\$Rule0",
            cl
        )
        val configCls = XposedHelpers.findClassIfExists(
            "com.oplus.systemui.media.controls.pipeline.OplusActionConfig",
            cl
        )

        runCatching {
            XposedHelpers.findAndHookMethod(
                selectorCls,
                "supportOplusActionConfig",
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.args[0] == TARGET_PKG) {
                            param.result = true
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: SystemUI supportOplusActionConfig hook failed: ${it.message}")
        }

        if (configCls != null) {
            val heartKey = runCatching {
                XposedHelpers.getStaticObjectField(configCls, "HEART_ACTION_KEY") as? String
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "oplusLike"
            runCatching {
                XposedHelpers.findAndHookMethod(
                    selectorCls,
                    "getActionConfigListforPkg",
                    String::class.java,
                    MediaMetadata::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.args[0] == TARGET_PKG) {
                                val cfg = XposedHelpers.newInstance(configCls, heartKey, null)
                                param.result = Collections.singletonList(cfg)
                            }
                        }
                    }
                )
            }.onFailure {
                XposedBridge.log("$TAG: SystemUI getActionConfigListforPkg hook failed: ${it.message}")
            }
        }

        if (rule0Cls != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    selectorCls,
                    "handlePkgRule",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.args.isEmpty() || param.args[0] != TARGET_PKG) return
                            val rule0 = runCatching {
                                XposedHelpers.getStaticObjectField(rule0Cls, "INSTANCE")
                            }.getOrNull() ?: return
                            val target = param.thisObject ?: return
                            for (fieldName in arrayOf("pkgRule", "pkgRuleQs")) {
                                @Suppress("UNCHECKED_CAST")
                                val existing = runCatching {
                                    XposedHelpers.getObjectField(target, fieldName) as? Map<String, Any?>
                                }.getOrNull()
                                if (existing == null || !existing.containsKey(TARGET_PKG)) {
                                    val updated = LinkedHashMap<String, Any?>(existing?.size?.plus(1) ?: 1)
                                    if (existing != null) updated.putAll(existing)
                                    updated[TARGET_PKG] = Collections.singletonList(rule0)
                                    XposedHelpers.setObjectField(target, fieldName, updated)
                                }
                            }
                        }
                    }
                )
            }.onFailure {
                XposedBridge.log("$TAG: SystemUI handlePkgRule hook failed: ${it.message}")
            }
        }

        XposedBridge.log("$TAG: SystemUI Fluid Cloud favorite hooks installed")
    }

    private fun hookMediaSession() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaSession::class.java,
                "setRatingType",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isInternalMediaSessionUpdate.get() == true) return
                        val session = param.thisObject as? MediaSession ?: return
                        PlaybackStateStore.mediaSession.onMediaSessionObserved(session)
                        param.args[0] = Rating.RATING_HEART
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: MediaSession.setRatingType hook failed: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaSession::class.java,
                "setMetadata",
                MediaMetadata::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isInternalMediaSessionUpdate.get() == true) return
                        val session = param.thisObject as? MediaSession ?: return
                        val meta = param.args[0] as? MediaMetadata ?: return
                        PlaybackStateStore.mediaSession.onMediaSessionObserved(session)
                        val display = PlaybackStateStore.mediaSession.decoratePan115Metadata(meta)
                        val rated = PlaybackStateStore.mediaSession.decorateMediaMetadataWithHeart(display)
                        param.args[0] = PlaybackStateStore.mediaSession.retainPublishedLyrics(session, rated)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (isInternalMediaSessionUpdate.get() == true || param.hasThrowable()) return
                        val session = param.thisObject as? MediaSession ?: return
                        PlaybackStateStore.mediaSession.onHostMetadataPublished(session)
                        val meta = param.args[0] as? MediaMetadata ?: return
                        val lyricInfo = meta.getString(PlaybackMediaSession.LYRIC_INFO_KEY)
                        if (!lyricInfo.isNullOrBlank() && !PlaybackStateStore.mediaSession.ownsLyricInfo(lyricInfo)) {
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

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaSession::class.java,
                "setPlaybackState",
                PlaybackState::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isInternalMediaSessionUpdate.get() == true) return
                        val session = param.thisObject as? MediaSession ?: return
                        PlaybackStateStore.mediaSession.onMediaSessionObserved(session)
                        val state = param.args[0] as? PlaybackState ?: return
                        param.args[0] = PlaybackStateStore.mediaSession.decorateLockscreenActions(session, state)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable() || isInternalMediaSessionUpdate.get() == true) return
                        val session = param.thisObject as? MediaSession ?: return
                        PlaybackStateStore.mediaSession.onHostPlaybackStatePublished(session)
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: MediaSession.setPlaybackState hook failed: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaSession::class.java,
                "setCallback",
                MediaSession.Callback::class.java,
                Handler::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val session = param.thisObject as? MediaSession
                        if (session != null) {
                            PlaybackStateStore.mediaSession.onMediaSessionObserved(session)
                        }
                        val cb = param.args[0] as? MediaSession.Callback ?: return
                        if (session != null) hookLockscreenCommands(cb, session)
                        val m = XposedHelpers.findMethodExactIfExists(
                            cb.javaClass,
                            "onSetRating",
                            Rating::class.java
                        ) ?: return
                        if (hookedCallbackOnSetRating.add(m)) {
                            XposedBridge.hookMethod(
                                m,
                                object : XC_MethodHook() {
                                    override fun beforeHookedMethod(p: MethodHookParam) {
                                        val rating = p.args[0] as? Rating ?: return
                                        if (rating.ratingStyle == Rating.RATING_HEART) {
                                            val targetFav = rating.isRated && rating.hasHeart()
                                            XposedBridge.log("$TAG: MediaSession onSetRating(HEART) -> fav=$targetFav")
                                            val session = if (rating.isRated) {
                                                callbackSessions[p.thisObject as MediaSession.Callback]?.get()
                                            } else null
                                            PlaybackStateStore.setFavoriteRating(targetFav, session)
                                            p.result = null
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: MediaSession.setCallback hook failed: ${it.message}")
        }
    }

    private fun hookLockscreenCommands(callback: MediaSession.Callback, session: MediaSession) {
        callbackSessions[callback] = WeakReference(session)
        runCatching {
            val method = XposedHelpers.findMethodBestMatch(
                callback.javaClass, "onCustomAction", String::class.java, Bundle::class.java
            )
            if (hookedCustomActionMethods.add(method)) {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val action = param.args[0] as? String ?: return
                        if (action != LockscreenMediaCommand.BIND_HEART &&
                            action != LockscreenMediaCommand.TOGGLE_HEART &&
                            action != LockscreenMediaCommand.REQUEST_TRANSLATION
                        ) return
                        val callback = param.thisObject as? MediaSession.Callback ?: return
                        val owner = callbackSessions[callback]?.get() ?: return
                        val track = (param.args[1] as? Bundle)?.let(LockscreenMediaCommand::track) ?: return
                        PlaybackStateStore.mediaSession.handleLockscreenCommand(owner, action, track)
                        param.result = null
                    }
                })
            }
        }.onFailure {
            XposedBridge.log("$TAG: lockscreen MediaSession command hook failed: ${it.javaClass.simpleName}")
        }
    }

    private fun findDeclaredMethodUpward(
        start: Class<*>,
        name: String,
        vararg parameterTypes: Class<*>
    ): Method {
        var declaringClass: Class<*>? = start
        while (declaringClass != null) {
            try {
                return declaringClass.getDeclaredMethod(name, *parameterTypes)
            } catch (_: NoSuchMethodException) {
                declaringClass = declaringClass.superclass
            }
        }
        throw NoSuchMethodException("${start.name}.$name")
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
                (service as? Context)?.let {
                    Pan115Runtime.ensureStarted(it.applicationContext)
                    QueueTestBridge.install(it.applicationContext)
                }
            }
        })

        XposedHelpers.findAndHookMethod(serviceCls, "onDestroy", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                PlaybackStateStore.detachService(param.thisObject)
                Pan115Runtime.onServiceDestroy()
            }
        })

        runCatching {
            val method = findDeclaredMethodUpward(serviceCls, "onTaskRemoved", Intent::class.java)
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (serviceCls.isInstance(param.thisObject)) RecentlyAddedPruner.onServiceTaskRemoved()
                }
            })
        }.onFailure {
            XposedBridge.log("$TAG: onTaskRemoved hook failed: ${it.javaClass.simpleName}")
        }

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
                            if (param.hasThrowable()) return
                            val guid = param.args[0] as Long
                            val rating = param.args[1] as Int
                            PlaybackStateStore.onRatingUpdated(param.thisObject, guid, rating)
                            if (methodName == "z3") {
                                PlaybackStateStore.mediaSession.onFavoriteRatingConfirmed(guid, rating)
                            }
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
            // NeutronMPService forwards native music database notifications here in 2.30.1.
            XposedHelpers.findAndHookMethod(
                serviceCls, "j3", String::class.java, String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!param.hasThrowable() && param.args[0] == "DB_UPDATED") {
                            PlaybackStateStore.onLibraryDatabaseUpdated()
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

        runCatching {
            val method = findDeclaredMethodUpward(coreCls, "onCreate", Bundle::class.java)
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!coreCls.isInstance(param.thisObject) || param.hasThrowable()) return
                    val activity = param.thisObject as Activity
                    RecentlyAddedPruner.onCoreActivityCreated(
                        activity.applicationContext,
                        param.args.firstOrNull() != null
                    )
                }
            })
        }.onFailure {
            XposedBridge.log("$TAG: onCreate hook failed: ${it.javaClass.simpleName}")
        }

        runCatching {
            val method = findDeclaredMethodUpward(coreCls, "moveTaskToBack", Boolean::class.javaPrimitiveType!!)
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!coreCls.isInstance(param.thisObject) || param.hasThrowable()) return
                    if (param.result == true) RecentlyAddedPruner.onCoreActivityMovedToBack()
                }
            })
        }.onFailure {
            XposedBridge.log("$TAG: moveTaskToBack hook failed: ${it.javaClass.simpleName}")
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
                Pan115Runtime.ensureStarted(activity.applicationContext)
                Pan115LyricoBridge.onHostResume(activity.applicationContext)
                RecentlyAddedPruner.onCoreActivityResumed(activity.applicationContext)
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
                RecentlyAddedPruner.onCoreActivityDestroyed(activity.isFinishing, activity.isChangingConfigurations)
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

        hookActivityResult(coreCls)
    }

    /**
     * Forwards `onActivityResult` to the overlay controller so features that need
     * the Storage Access Framework (chart TXT import) can receive the picked URI.
     * The host activity class hierarchy is hooked, plus [Activity] itself as a
     * fallback for activities that never override the method.
     */
    private fun hookActivityResult(coreCls: Class<*>) {
        fun dispatch(param: XC_MethodHook.MethodHookParam) {
            val activity = param.thisObject as? Activity ?: return
            val requestCode = param.args.getOrNull(0) as? Int ?: return
            val resultCode = param.args.getOrNull(1) as? Int ?: return
            val data = param.args.getOrNull(2) as? Intent
            if (!PrivateDatabaseBackupUi.onActivityResult(activity, requestCode, resultCode, data)) {
                controllers[activity]?.onActivityResult(requestCode, resultCode, data)
            }
        }

        val seen = HashSet<Method>()
        var cls: Class<*>? = coreCls
        while (cls != null && cls != Activity::class.java && cls != Any::class.java) {
            for (method in cls.declaredMethods) {
                if (method.name == "onActivityResult" && seen.add(method)) {
                    runCatching {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) = dispatch(param)
                        })
                    }
                }
            }
            cls = cls.superclass
        }
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "onActivityResult", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = dispatch(param)
            })
        }
    }
}
