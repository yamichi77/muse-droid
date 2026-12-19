package io.github.yamichi77.musedroid

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Immutable descriptions only. Live accessibility nodes are held for one pass on the main thread. */
internal data class UiItem(
    val text: String, val label: String, val role: String, val view: String?, val bounds: Rect,
    val checked: Boolean?, val click: Boolean, val type: Boolean, val scroll: Boolean,
    val plainButton: Boolean
) {
    fun json(id: Int, full: Boolean): JSONObject {
        val actions = JSONArray()
        if (click) actions.put("click")
        if (scroll) actions.put("scroll")
        if (type) actions.put("type")
        return obj("id" to id, "actions" to actions).apply {
            if (full || text.isNotEmpty()) put("text", text.take(160))
            if (full || label.isNotEmpty()) put("label", label)
            if (full) {
                put("role", role)
                put("view", view)
                put("bounds", bounds.flattenToString())
                if (checked != null) put("checked", checked)
            }
        }
    }
}

internal data class ButtonKey(val value: String, val byView: Boolean) {
    fun matches(item: UiItem): Boolean {
        if (!item.plainButton) return false
        if (!byView) return value == item.text || value == item.label
        val resource = item.view ?: return false
        return resource == value || resource.substringAfter(":id/") == value
    }
}

internal data class UiScreen(val pkg: String, val window: Int, val items: List<UiItem>, val sensitive: Boolean) {
    fun resolve(key: ButtonKey): Int? =
        if (sensitive) null else items.indices.singleOrNull { key.matches(items[it]) }

    // Compact row ids are positional. Only patch a base of the same shape, on the same window.
    fun changesSince(old: UiScreen): JSONArray? {
        if (pkg != old.pkg || window != old.window || sensitive != old.sensitive ||
            items.size != old.items.size) return null
        val changed = JSONArray()
        for (i in items.indices) {
            val now = items[i]
            val was = old.items[i]
            if (now == was) continue
            if (was.copy(text = now.text, label = now.label) != now) return null
            changed.put(now.json(i, false))
        }
        return changed
    }
}

internal class ScreenFrame(val snapshot: UiScreen, val full: Boolean) {
    val id = UUID.randomUUID().toString()
    val until = DeviceBridge.now() + 30_000

    fun render(base: ScreenFrame?): JSONObject {
        val result = obj("frame" to id, "package" to snapshot.pkg)
        if (!full && base != null && !base.full && base.until > DeviceBridge.now()) {
            snapshot.changesSince(base.snapshot)?.let { changes ->
                if (changes.length() < snapshot.items.size)
                    return result.put("base", base.id).put("changed", changes)
            }
        }
        val nodes = JSONArray()
        snapshot.items.forEachIndexed { i, item -> nodes.put(item.json(i, full)) }
        return result.put("nodes", nodes)
    }
}

/** Resolve the complete sequence before sending anything. Numeric row indexes are never cached. */
internal class ButtonSequence(params: JSONObject, first: UiScreen) {
    private val keys = params.getJSONArray("keys").let { a ->
        if (a.length() !in 1..12) throw DeviceBridge.Denied("invalid tap count")
        List(a.length()) { i ->
            val token = a.getString(i)
            ButtonKey(token.removePrefix("id:"), token.startsWith("id:"))
        }
    }
    private val expectations = params.optJSONArray("expect")
    private val buttons = keys.distinct().associateWith { key ->
        first.items[first.resolve(key) ?: throw DeviceBridge.Denied("missing or ambiguous button, or protected input")]
    }
    val size get() = keys.size

    fun index(screen: UiScreen, step: Int): Int {
        val key = keys[step]
        val index = screen.resolve(key) ?: throw DeviceBridge.Denied("button missing or ambiguous")
        if (screen.items[index] != buttons[key]) throw DeviceBridge.Denied("button changed")
        return index
    }

    fun intact(screen: UiScreen): Boolean = buttons.all { (key, expected) ->
        screen.resolve(key)?.let { screen.items[it] == expected } == true
    }

    fun observed(before: UiScreen, now: UiScreen, step: Int): Boolean {
        // A key changing its own label or moving is not evidence that the output changed.
        fun outputs(s: UiScreen) = s.items.filterNot { row -> keys.any { it.matches(row) } }
            .map { it.text to it.label }
        val old = outputs(before)
        val current = outputs(now)
        if (expectations == null) return old != current
        val value = expectations.getString(step)
        fun count(rows: List<Pair<String,String>>) = rows.count { it.first == value || it.second == value }
        return count(current) > count(old)
    }
}

/** Keep only recent timing for the current window. A slow update raises the next wait limit. */
internal class ReadTiming {
    private var window = -1
    private var recentMs = 0L

    fun limit(windowId: Int): Long =
        if (window != windowId) 260L else (recentMs * 2 + 64).coerceIn(180L, 800L)

    fun record(windowId: Int, ms: Long) {
        recentMs = if (window != windowId) ms else maxOf(ms, recentMs * 3 / 4)
        window = windowId
    }
}
