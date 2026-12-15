package io.github.neutronlyrichook

import android.content.Context
import android.util.AtomicFile
import de.robv.android.xposed.XposedBridge
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.URLDecoder
import java.net.URLEncoder

internal object ScopeSortModeCodec {
    const val MAX_SCOPE_ENTRIES = 200

    fun encode(entries: Map<String, BrowseSortMode>) = entries.entries.joinToString("\n") { (key, mode) ->
        URLEncoder.encode(key, "UTF-8") + "=" + mode.name
    }

    fun decode(raw: String?): LinkedHashMap<String, BrowseSortMode> {
        val result = linkedMapOf<String, BrowseSortMode>()
        for (line in raw.orEmpty().lineSequence()) {
            if ('=' !in line) continue
            val mode = BrowseSortMode.entries.find { it.name == line.substringAfter('=') } ?: continue
            val key = runCatching { URLDecoder.decode(line.substringBefore('='), "UTF-8") }.getOrNull() ?: continue
            putBounded(result, key, mode)
        }
        return result
    }

    fun putBounded(
        map: LinkedHashMap<String, BrowseSortMode>, scopeKey: String, mode: BrowseSortMode,
        maxEntries: Int = MAX_SCOPE_ENTRIES
    ) {
        require(maxEntries >= 0)
        map.remove(scopeKey)
        map[scopeKey] = mode
        while (map.size > maxEntries) map.remove(map.keys.first())
    }

    fun resolveEffectiveMode(
        tab: QueueTab, scopeKey: String, scopeMode: BrowseSortMode?, tabSelected: BrowseSortMode,
        tabFallback: BrowseSortMode, hasBoundChart: Boolean, hasTracks: Boolean
    ): BrowseSortMode {
        val raw = scopeMode?.takeIf { scopeKey != ChartBindingScope.GLOBAL_KEY && it.availableIn(tab) } ?: tabSelected
        val mode = if (raw.isChart && !hasBoundChart) tabFallback else raw
        return if (!hasTracks && mode.trackOnly) BrowseSortMode.NEUTRON_DEFAULT else mode
    }
}

internal class BrowseSortPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("neutron_browse_sort", Context.MODE_PRIVATE)

    private companion object {
        const val KEY_SCOPE_SORT_MODES = "browse_scope_sort_modes_v1"
    }

    private val scopeModes = ScopeSortModeCodec.decode(prefs.getString(KEY_SCOPE_SORT_MODES, null))

    private fun saveScopes() {
        prefs.edit().putString(KEY_SCOPE_SORT_MODES, ScopeSortModeCodec.encode(scopeModes)).apply()
    }

    fun selectedForScope(scopeKey: String) =
        if (scopeKey == ChartBindingScope.GLOBAL_KEY) null else scopeModes[scopeKey]

    fun setSelectedForScope(scopeKey: String, mode: BrowseSortMode) {
        if (scopeKey == ChartBindingScope.GLOBAL_KEY) return
        ScopeSortModeCodec.putBounded(scopeModes, scopeKey, mode)
        saveScopes()
    }

    fun clearSelectedForScope(scopeKey: String) {
        if (scopeModes.remove(scopeKey) != null) saveScopes()
    }

    fun clearChartModesForScopes(scopeKeys: Set<String>) {
        if (scopeModes.entries.removeAll { it.key in scopeKeys && it.value.isChart }) saveScopes()
    }

    fun effectiveMode(tab: QueueTab, scopeKey: String, hasBoundChart: Boolean, hasTracks: Boolean) =
        ScopeSortModeCodec.resolveEffectiveMode(
            tab, scopeKey, selectedForScope(scopeKey), selected(tab), fallback(tab), hasBoundChart, hasTracks
        )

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
