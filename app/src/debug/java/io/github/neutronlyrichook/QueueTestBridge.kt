package io.github.neutronlyrichook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

internal object QueueTestBridge {
    private const val ACTION = "io.github.neutronlyrichook.debug.QUEUE_TEST"
    private val reads = Executors.newSingleThreadExecutor()
    private var installed = false

    @Synchronized
    fun install(context: Context) {
        if (installed) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isOrderedBroadcast || intent.action != ACTION) return
                val pending = goAsync()
                fun finish(result: Result<JSONObject>) {
                    val payload = result.fold(
                        onSuccess = { JSONObject().put("ok", true).put("value", it) },
                        onFailure = { JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName) }
                    )
                    pending.setResultData(Base64.encodeToString(payload.toString().toByteArray(), Base64.NO_WRAP))
                    pending.finish()
                }
                runCatching {
                    val raw = requireNotNull(intent.getStringExtra("request"))
                    require(raw.length <= 16_384) { "Request is too large" }
                    dispatch(context, JSONObject(Base64.decode(raw, Base64.DEFAULT).decodeToString()), ::finish)
                }.onFailure { finish(Result.failure(it)) }
            }
        }
        runCatching {
            val filter = IntentFilter(ACTION)
            val permission = "android.permission.DUMP"
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, permission, null, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter, permission, null)
            }
            installed = true
        }.onFailure { Log.w("NeutronLyricHook", "Debug queue bridge registration failed", it) }
    }

    private fun dispatch(context: Context, request: JSONObject, complete: (Result<JSONObject>) -> Unit) {
        when (val command = request.getString("command")) {
            "state", "album" -> reads.execute {
                complete(runCatching {
                    if (command == "state") state()
                    else JSONObject().put("guids", JSONArray(albumGuids(context, request).map(Long::toString)))
                })
            }
            "browse_album" -> {
                val album = request.guid("album_guid")
                PlaybackStateStore.browseLibraryAsync(QueueTab.ALBUMS, null) { groups ->
                    val group = groups.firstOrNull { it.containerGuid == album && it.browsePath.isNotBlank() }
                    if (group == null) {
                        complete(Result.failure(IllegalStateException("Album absent from host library")))
                    } else {
                        PlaybackStateStore.browseLibraryAsync(QueueTab.ALBUMS, group.browsePath) { rows ->
                            complete(Result.success(JSONObject().put(
                                "guids", JSONArray(rows.filterNot { it.isGroup }.map { it.guid.toString() })
                            )))
                        }
                    }
                }
            }
            "add_later", "add_album_later", "append_album", "append_tracks" -> {
                val playLater = command == "add_later" || command == "add_album_later"
                PlaybackStateStore.addToActiveQueue(context, playLater, onResult = { added, requested ->
                    complete(Result.success(JSONObject().put("added", added).put("requested", requested)))
                }) {
                    when (command) {
                        "add_later" -> listOf(request.guid("guid"))
                        "add_album_later", "append_album" -> albumGuids(context, request)
                        else -> request.getJSONArray("guids").let { guids ->
                            List(guids.length()) { guids.getString(it).toLong() }
                        }
                    }
                }
            }
            "play_source" -> {
                val track = request.guid("guid")
                val container = request.guid("container_guid")
                val type = request.getInt("container_type")
                require(type > 0)
                val mediaId = "PGUID:$container;PTYPE:$type;EGUID:$track;EPRGR:0!"
                PlaybackStateStore.playLibraryTrack(LibraryBrowseItem(false, "", playMediaId = mediaId, guid = track))
                complete(Result.success(JSONObject()))
            }
            "play_queued" -> PlaybackStateStore.loadQueueAsync { tracks ->
                complete(runCatching {
                    val track = tracks.firstOrNull { it.guid == request.guid("guid") }
                        ?: error("Track is absent from the displayed queue")
                    PlaybackStateStore.playQueueTrack(track, tracks)
                    JSONObject()
                })
            }
            "seek" -> {
                PlaybackStateStore.seekTo(request.getLong("position_ms"))
                complete(Result.success(JSONObject()))
            }
            "playback" -> {
                if (PlaybackStateStore.snapshot.isPlaying != request.getBoolean("playing")) {
                    PlaybackStateStore.togglePlayPause()
                }
                complete(Result.success(JSONObject()))
            }
            "shuffle" -> {
                PlaybackStateStore.setShuffleEnabled(request.getBoolean("enabled"))
                complete(Result.success(JSONObject()))
            }
            "cycle_repeat" -> {
                PlaybackStateStore.cycleRepeatMode()
                complete(Result.success(JSONObject()))
            }
            "reorder" -> {
                PlaybackStateStore.reorderActiveQueueTrack(
                    request.guid("from"), request.guid("to"), request.getBoolean("after"), emptyList()
                )
                complete(Result.success(JSONObject()))
            }
            else -> error("Unknown queue test command: $command")
        }
    }

    private fun state(): JSONObject {
        check(HookEntry.isNativeHookReady()) { "Neutron native hook is not ready" }
        val queue = HookEntry.getLiveActiveQueue()
        val playback = PlaybackStateStore.snapshot
        val guids = queue?.guids.orEmpty()
        val index = queue?.currentIndex ?: -1
        val upcoming = if (index in guids.indices) guids.drop(index + 1) + guids.take(index) else emptyList()
        return JSONObject()
            .put("container_guid", queue?.pGuid?.toString() ?: JSONObject.NULL)
            .put("container_type", queue?.pType ?: JSONObject.NULL)
            .put("queue_guids", JSONArray(guids.map(Long::toString)))
            .put("upcoming_guids", JSONArray(upcoming.map(Long::toString)))
            .put("current_index", index)
            .put("current_guid", queue?.currentGuid?.toString() ?: JSONObject.NULL)
            .put("playing_guid", playback.guid.toString())
            .put("title", playback.title)
            .put("playing", playback.isPlaying)
            .put("position_ms", playback.estimatedPositionMs(SystemClock.elapsedRealtime()))
            .put("duration_ms", playback.durationMs)
            .put("shuffle", queue?.isShuffled ?: playback.shuffleEnabled)
            .put("repeat", playback.repeatMode.name)
    }

    private fun albumGuids(context: Context, request: JSONObject): List<Long> {
        val album = MediaDetailRepository.loadAlbumDetail(context, request.guid("album_guid"), "", "")
            ?: error("Album unavailable")
        return album.tracks.map { it.guid }
    }

    private fun JSONObject.guid(key: String): Long = getString(key).toLong().also { require(it != 0L) }
}
