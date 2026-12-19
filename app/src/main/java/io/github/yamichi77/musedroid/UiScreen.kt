package io.github.yamichi77.musedroid

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The command protocol counts Unicode characters, while Android indexes UTF-16 units. */
internal fun String.preview(limit: Int): String {
    if (length <= limit) return this
    if (length <= 2 * limit && codePointCount(0, length) <= limit) return this
    return substring(0, offsetByCodePoints(0, limit))
}

/** Immutable descriptions only. Live accessibility nodes never outlive one sample and its action. */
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
            if (full || text.isNotEmpty()) put("text", text.preview(160))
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
        if (resource == value) return true
        val marker = ":id/"
        val separator = resource.indexOf(marker)
        return separator >= 0 && resource.length == separator + marker.length + value.length && resource.endsWith(value)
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
        // Preflight and intact() proved both screens contain the same unique keys. Skip
        // those rows without re-resolving every label or copying all text into pairs.
        fun outputs(screen: UiScreen) = screen.items.asSequence()
            .filterNot { it.plainButton && buttons.containsValue(it) }
        if (expectations != null) {
            val value = expectations.getString(step)
            fun count(screen: UiScreen) = outputs(screen).count { it.text == value || it.label == value }
            return count(now) > count(before)
        }
        val current = outputs(now).iterator()
        for (old in outputs(before)) {
            if (!current.hasNext()) return true
            val row = current.next()
            if (old.text != row.text || old.label != row.label) return true
        }
        return current.hasNext()
    }
}

/** Keep only recent timing for the current window. A slow update raises the next wait limit. */
internal class ReadTiming {
    companion object { const val MAX_WAIT_MS = 800L }
    private var window = -1
    private var recentMs = 0L

    fun limit(windowId: Int): Long =
        if (window != windowId) 260L else (recentMs * 2 + 64).coerceIn(180L, MAX_WAIT_MS)

    fun record(windowId: Int, ms: Long) {
        recentMs = if (window != windowId) ms else maxOf(ms, recentMs * 3 / 4)
        window = windowId
    }
}
