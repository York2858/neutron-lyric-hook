package io.github.neutronlyrichook

import android.content.Context
import android.util.AtomicFile
import de.robv.android.xposed.XposedBridge
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException

internal class BrowseSortPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("neutron_browse_sort", Context.MODE_PRIVATE)

    fun selected(tab: QueueTab): BrowseSortMode =
        read(tab.name).takeIf { it.availableIn(tab) } ?: BrowseSortMode.NEUTRON_DEFAULT

    fun fallback(tab: QueueTab): BrowseSortMode =
        read("${tab.name}_fallback").takeIf { !it.isChart && it.availableIn(tab) } ?: BrowseSortMode.NEUTRON_DEFAULT

    fun select(tab: QueueTab, mode: BrowseSortMode) {
        prefs.edit().apply {
            putString(tab.name, mode.name)
            if (!mode.isChart) putString("${tab.name}_fallback", mode.name)
        }.apply()
    }

    private fun read(key: String): BrowseSortMode {
        val stored = prefs.getString(key, null)
        return BrowseSortMode.entries.firstOrNull { it.name == stored } ?: BrowseSortMode.NEUTRON_DEFAULT
    }
}

internal data class SavedBrowseQueueOrder(
    val type: Int,
    val guid: Long,
    val mode: BrowseSortMode,
    val guids: List<Long>,
    val shuffled: Boolean = false
) {
    fun matches(live: LiveActiveQueue): Boolean =
        live.currentGuid != 0L && live.guids.getOrNull(live.currentIndex) == live.currentGuid &&
            BrowseQueueOrderPlanner.containersMatch(live.pType, live.pGuid, type, guid) &&
            BrowseQueueOrderPlanner.sameUniqueGuidSet(live.guids, guids)

    fun restorePlan(live: LiveActiveQueue): BrowsePlayOrderPlan? {
        if (live.isShuffled || !matches(live)) return null
        return BrowsePlayOrderPlan(type, guid, live.currentGuid, guids, mode)
    }
}

/** Read and written by the queue executor. Atomic replacement survives process exit mid-write. */
internal class BrowseQueueOrderFile(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "neutron_browse_queue_order"))

    fun load(): SavedBrowseQueueOrder? {
        return try {
            DataInputStream(file.openRead().buffered()).use { input ->
                val version = input.readInt()
                if (version !in 1..VERSION) return null
                val type = input.readInt()
                val guid = input.readLong()
                val mode = BrowseSortMode.valueOf(input.readUTF())
                val shuffled = version >= 2 && input.readBoolean()
                val count = input.readInt()
                if (!BrowseQueueOrderPlanner.isValidContainer(type, guid) ||
                    mode == BrowseSortMode.NEUTRON_DEFAULT || count !in 2..MAX_TRACKS
                ) return null
                val guids = List(count) { input.readLong() }
                if (input.read() != -1) return null
                SavedBrowseQueueOrder(type, guid, mode, guids, shuffled)
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (error: Exception) {
            XposedBridge.log("NeutronLyricHook: cannot read saved queue order: ${error.message}")
            null
        }
    }

    fun save(order: SavedBrowseQueueOrder) {
        if (order.guids.size !in 2..MAX_TRACKS) return
        runCatching {
            val stream = file.startWrite()
            try {
                val output = DataOutputStream(stream.buffered())
                output.writeInt(VERSION)
                output.writeInt(order.type)
                output.writeLong(order.guid)
                output.writeUTF(order.mode.name)
                output.writeBoolean(order.shuffled)
                output.writeInt(order.guids.size)
                order.guids.forEach(output::writeLong)
                output.flush()
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }.onFailure { XposedBridge.log("NeutronLyricHook: cannot save queue order: ${it.message}") }
    }

    fun clear() = file.delete()

    private companion object {
        const val VERSION = 2
        const val MAX_TRACKS = 200_000
    }
}
