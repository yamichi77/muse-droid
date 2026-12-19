package io.github.yamichi77.musedroid

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import org.json.JSONObject

class AppNotices : NotificationListenerService() {
    companion object { var connected = false }
    override fun onListenerConnected() { connected = true }
    override fun onListenerDisconnected() {
        connected = false
        DeviceBridge.current?.notificationAlert = false
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Never inspect titles, bodies, actions, extras or notification history.
        if (!sbn.isOngoing && sbn.packageName != packageName) DeviceBridge.current?.notificationPosted(sbn.packageName)
    }
}

class ScreenAccess : AccessibilityService() {
    companion object { @Volatile var connected: ScreenAccess? = null; private set }
    internal class Capture(val state: UiScreen, val nodes: List<Node>)
    internal class Sample(val generation: Long, val tree: Result<Capture>)
    private val timing = ReadTiming()
    private val main = Handler(Looper.getMainLooper())
    private var frame: ScreenFrame? = null
    @Volatile private var generation = 0L
    private var effects: ActionEffects? = null
    private val dismiss = Runnable { hideEffects() }

    fun invalidateFrame() {
        frame = null
        generation++
        hideEffects()
    }
    fun hideEffects() {
        val layer = effects ?: return
        effects = null
        layer.removeCallbacks(dismiss)
        layer.clear()
        runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(layer) }
    }

    private fun showEffect(effect: Effect, box: Rect, step: Int) {
        // Feedback is best-effort. An unavailable overlay must never turn a sent action into a retry.
        try {
            if (DeviceBridge.current?.showEffects != true) return
            val layer = effects ?: ActionEffects(this).also {
                val params = LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
                    LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
                        LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    title = "MuseDroid effects"
                    windowAnimations = 0
                }
                getSystemService(WindowManager::class.java).addView(it, params)
                effects = it
            }
            layer.show(effect, box, step)
            layer.removeCallbacks(dismiss)
            layer.postDelayed(dismiss, ActionEffects.CURSOR_MS)
        } catch (_: RuntimeException) {
            hideEffects()
        }
    }

    override fun onServiceConnected() { connected = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent) { invalidateFrame() }
    override fun onInterrupt() { invalidateFrame() }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        invalidateFrame()
    }
    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        invalidateFrame()
        return super.onUnbind(intent)
    }

    private fun reject(reason: String): Nothing = throw DeviceBridge.Denied(reason)
    private fun protectedInput(n: Node): Boolean {
        if (n.isPassword || (Build.VERSION.SDK_INT >= 34 && n.isAccessibilityDataSensitive)) return true
        return when (n.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD -> true
            else -> false
        }
    }

    private fun describe(n: Node): UiItem {
        val bounds = Rect().also { n.getBoundsInScreen(it) }
        val originalText = n.text?.toString().orEmpty()
        val originalLabel = n.contentDescription?.toString().orEmpty()
        val text = originalText.preview(if (n.isEditable) 501 else 160)
        val label = originalLabel.preview(120)
        val clickable = n.isEnabled && n.isClickable
        // Never resolve a stable button from a truncated label, a text field or a toggle.
        val plain = clickable && !n.isEditable && !n.isScrollable && !n.isCheckable &&
            (text.isNotBlank() || label.isNotBlank() || !n.viewIdResourceName.isNullOrBlank()) &&
            text.length == originalText.length && label.length == originalLabel.length
        return UiItem(text, label,
            n.className.toString().substringAfterLast('.'), n.viewIdResourceName, bounds,
            if (n.isCheckable) n.isChecked else null, clickable,
            n.isEnabled && n.isEditable && n.actionList.any { it.id == Node.ACTION_SET_TEXT },
            n.isEnabled && n.isScrollable, plain)
    }

    private fun capture(expected: String? = null): Capture {
        // Refresh before each action, but ask for the descendants in the same binder transaction.
        val root = if (Build.VERSION.SDK_INT >= 33) {
            clearCache()
            getRootInActiveWindow(Node.FLAG_PREFETCH_DESCENDANTS_HYBRID or Node.FLAG_PREFETCH_UNINTERRUPTIBLE)
        } else rootInActiveWindow
        root ?: throw NoWindow()
        val pkg = root.packageName?.toString() ?: reject("no foreground package")
        if (expected != null && pkg != expected) throw ForegroundChanged()
        if (pkg == packageName || pkg == "com.android.systemui" ||
            pkg.endsWith(".permissioncontroller") || pkg.endsWith(".packageinstaller")) reject("protected system or control window")
        val nodes = ArrayList<Node>()
        val items = ArrayList<UiItem>()
        var sensitive = false
        var visited = 0
        fun walk(n: Node, depth: Int) {
            if (Thread.currentThread().isInterrupted) reject("capture cancelled")
            if (++visited > 350 || depth > 32 || nodes.size >= 120) reject("screen too complex")
            if (Build.VERSION.SDK_INT < 33 && !n.refresh()) reject("window changed")
            if (!n.isVisibleToUser || n.packageName?.toString() != pkg) return
            if (protectedInput(n)) {
                sensitive = true
                return
            }
            val item = describe(n)
            if (!item.bounds.isEmpty && (item.text.isNotEmpty() || item.label.isNotEmpty() ||
                        item.click || item.type || item.scroll)) {
                nodes.add(n)
                items.add(item)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return Capture(UiScreen(pkg, root.windowId, items, sensitive), nodes)
    }

    private fun scrollEffect(node: Node, forward: Boolean): Effect {
        val horizontal = node.className?.toString()?.endsWith("HorizontalScrollView") == true ||
            node.actionList.any { it == Node.AccessibilityAction.ACTION_SCROLL_LEFT ||
                it == Node.AccessibilityAction.ACTION_SCROLL_RIGHT }
        if (!horizontal) return if (forward) Effect.UP else Effect.DOWN
        return if (forward != (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL))
            Effect.LEFT else Effect.RIGHT
    }

    private fun act(tree: Capture, id: Int, name: String, params: JSONObject, step: Int = 0, guard: () -> Unit) {
        val node = tree.nodes.getOrNull(id) ?: reject("unknown element")
        if (!node.refresh() || !node.isEnabled || node.windowId != tree.state.window ||
            !node.isVisibleToUser || node.packageName?.toString() != tree.state.pkg ||
            protectedInput(node) || describe(node) != tree.state.items[id]) reject("control changed or disabled")
        val version = generation
        val owner = DeviceBridge.current
        guard()
        val item = tree.state.items[id]
        val forward = name == "ui.scroll" && params.getString("direction") == "forward"
        val effect = when (name) {
            "ui.type" -> Effect.TYPE
            "ui.scroll" -> scrollEffect(node, forward)
            else -> Effect.TAP
        }
        val sent = when (name) {
            "ui.click" -> item.click && node.performAction(Node.ACTION_CLICK)
            "ui.type" -> item.type && node.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, params.getString("text"))
            })
            "ui.scroll" -> item.scroll && node.performAction(
                if (forward) Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD)
            else -> false
        }
        if (!sent) reject("action not confirmed, inspect the screen before retry")
        if (owner?.showEffects == true) main.post {
            if (connected === this && DeviceBridge.current === owner && generation == version)
                showEffect(effect, item.bounds, step)
        }
    }

    private class NoWindow : DeviceBridge.Denied("no active window")
    private class ForegroundChanged : DeviceBridge.Denied("foreground app changed")

    // The timeout handler must see counts and acknowledgement from the same tap.
    private data class BatchProgress(val dispatched: Int = 0, val observed: Int = 0, val sending: Boolean = false)

    /** The reader owns all live nodes. Only take and publish the shared frame on main. */
    internal inner class Operation(
        private val name: String, private val p: JSONObject,
        private val commit: (() -> JSONObject) -> JSONObject = { it() },
        private val guard: () -> Unit,
    ) {
        private val detail = p.optString("after", if (p.has("since")) "delta" else "compact")
        private val opening = name == "apps.open"
        private val batch = name == "ui.batch"
        private val byButton = name == "ui.click" && p.has("package")
        private val follow = p.optInt("then_click", -1)
        private val epoch = generation
        private var sampleVersion = epoch
        private val waitMs = p.optLong("wait_ms", -1)
        private val previous = frame.also { frame = null }
        private val lookupUntil = DeviceBridge.now() + 96
        private val expected = when {
            name == "ui.read" -> null
            opening || byButton || batch -> p.getString("package")
            previous == null || previous.id != p.getString("frame") || previous.until <= DeviceBridge.now() ->
                reject("stale frame, read again")
            else -> previous.snapshot.pkg
        }
        private var base: ScreenFrame? = null
        private var source: UiScreen? = null
        private var sequence: ButtonSequence? = null
        private var started = 0L
        private var until = 0L
        private var settling: UiScreen? = null
        private var settleEpoch = epoch
        // The worker can time out while Android is processing the last request.
        @Volatile private var followState: String? = if (follow >= 0) "not_run" else null
        @Volatile private var progress = BatchProgress()
        val needsReadback get() = awaitingReadback || progress.let { it.sending || it.dispatched > 0 }
        var delayMs = 0L
            private set
        @Volatile var awaitingReadback = false
            private set

        private fun result(stop: String? = null) = obj(
            "state" to if (stop == null) "dispatched" else "stopped",
            "reason" to stop, "then_click" to followState
        ).apply {
            if (batch) {
                val snapshot = progress
                put("total", p.getJSONArray("keys").length())
                put("dispatched", snapshot.dispatched)
                put("observed", snapshot.observed)
                if (snapshot.sending) put("unconfirmed", true)
            }
        }

        private fun beginRead(before: UiScreen?) {
            awaitingReadback = true
            source = before
            settling = null
            delayMs = 0
            started = DeviceBridge.now()
            until = started + when {
                waitMs >= 0 -> waitMs
                before == null -> 1400L
                name == "ui.scroll" -> 500L
                // SET_TEXT can be accepted before the target finishes layout or IME work.
                // Give that read the full adaptive ceiling, never a mandatory sleep.
                followState == "not_run" -> ReadTiming.MAX_WAIT_MS
                else -> timing.limit(before.window)
            }
        }

        fun opened(): JSONObject? = afterDispatch(null)

        private fun afterDispatch(before: UiScreen?): JSONObject? {
            if (detail == "none") return result().put("next", "ui.read")
            beginRead(before)
            return null
        }

        fun sample(): Sample {
            guard()
            val version = generation
            if (version != epoch && (!awaitingReadback || batch)) reject("window changed")
            return Sample(version, runCatching { capture(expected) })
        }

        fun advance(sample: Sample): JSONObject? {
            if (sample.generation != generation) {
                if (awaitingReadback && !batch && DeviceBridge.now() < until) return pause()
                reject("window changed")
            }
            sampleVersion = sample.generation
            val tree = sample.tree.getOrElse { e ->
                // Re-sample a missing root, never replay a dispatched action.
                if (!awaitingReadback && e is NoWindow && DeviceBridge.now() < lookupUntil) {
                    delayMs = if (delayMs == 0L) 8L else minOf(delayMs * 2, 32L)
                    return null
                }
                if (awaitingReadback && DeviceBridge.now() < until &&
                    ((e is NoWindow && (opening || epoch == generation)) ||
                        (opening && e is ForegroundChanged))) return pause()
                throw e
            }
            return if (awaitingReadback) observe(tree) else start(tree)
        }

        private fun publish(screen: UiScreen, full: Boolean, base: ScreenFrame?): JSONObject {
            val next = ScreenFrame(screen, full)
            val data = next.render(base)
            if (data.toString().toByteArray().size > 60000) reject("screen too large")
            return commit {
                guard()
                if (sampleVersion != generation) reject("window changed")
                frame = next
                data
            }
        }

        private fun checkAction() {
            guard()
            if (epoch != generation) reject("window changed")
        }

        private fun start(tree: Capture): JSONObject? {
            if (detail == "delta") {
                val id = p.optString("since", p.optString("frame"))
                base = previous?.takeIf { it.id == id }
            }
            if (name == "ui.read") {
                return publish(tree.state, p.optString("detail") == "state", base)
            }
            if (batch) {
                sequence = ButtonSequence(p, tree.state)
                sendKey(tree)
                return null
            }
            if (byButton) {
                val key = ButtonKey(p.optString("view", p.optString("label")), p.has("view"))
                val id = tree.state.resolve(key) ?: reject("missing or ambiguous button, or protected input")
                act(tree, id, name, p, guard = ::checkAction)
                return afterDispatch(tree.state)
            }

            if (previous?.snapshot != tree.state || previous.until <= DeviceBridge.now()) reject("stale frame, read again")
            if (follow >= 0) {
                if (tree.state.sensitive) reject("protected input")
                val button = tree.state.items.getOrNull(follow) ?: reject("unknown follow-up button")
                if (name != "ui.type" || detail == "none" || follow == p.getInt("id") ||
                    !button.plainButton || (button.text.isBlank() && button.label.isBlank()))
                    reject("invalid follow-up button")
            }
            act(tree, p.getInt("id"), name, p, guard = ::checkAction)
            return afterDispatch(tree.state)
        }

        private fun sendKey(tree: Capture) {
            val before = progress
            val id = checkNotNull(sequence).index(tree.state, before.dispatched)
            act(tree, id, "ui.click", p, step = before.dispatched + 1) {
                checkAction()
                // A target can change its UI yet return false. Only an acknowledgement clears this flag.
                progress = before.copy(sending = true)
            }
            progress = before.copy(dispatched = before.dispatched + 1)
            beginRead(tree.state)
        }

        private fun changedOnlyInput(before: UiScreen, after: UiScreen): Boolean {
            val id = p.getInt("id")
            return epoch == generation && before.window == after.window && before.pkg == after.pkg &&
                before.sensitive == after.sensitive &&
                before.items.size == after.items.size && before.items.indices.all { i ->
                    val old = before.items[i]
                    if (i == id) old.copy(text = p.getString("text")) == after.items[i] else old == after.items[i]
                }
        }

        private fun pause(ms: Long = if (delayMs == 0L) 8 else minOf(delayMs * 2, 48L)): JSONObject? {
            delayMs = minOf(ms, (until - DeviceBridge.now()).coerceAtLeast(0L))
            return null
        }

        private fun finish(state: UiScreen, status: String, stop: String? = null): JSONObject {
            val data = publish(state, detail == "state", base?.takeIf { epoch == generation })
            return result(stop).put("after", obj("ok" to true, "status" to status, "data" to data))
        }

        private fun recordDelay() {
            if (waitMs < 0) timing.record(checkNotNull(source).window, DeviceBridge.now() - started)
        }

        private fun afterKey(tree: Capture, before: UiScreen): JSONObject? {
            val state = tree.state
            if (epoch != generation || before.window != state.window) reject("window changed")
            if (state.sensitive) reject("protected input")
            val plan = checkNotNull(sequence)
            val same = before == state
            val status = if (same) "unchanged" else "changed"
            // Do not count a changed or disabled key as proof of a change in the output.
            if (!plan.intact(state)) return finish(state, status, "button changed or ambiguous")
            val changed = !same && plan.observed(before, state, progress.dispatched - 1)
            if (!changed) {
                if (DeviceBridge.now() < until) return pause()
                return finish(state, status, "expected change not observed")
            }
            progress = progress.copy(observed = progress.observed + 1)
            recordDelay()
            if (progress.dispatched == plan.size) return finish(state, status)
            // The readback is also a fresh lookup for the next action, never a saved Android node.
            sendKey(tree)
            return null
        }

        private fun observe(tree: Capture): JSONObject? {
            val before = source
            val state = tree.state
            if (batch) return afterKey(tree, checkNotNull(before))
            val transition = opening || state.window != before?.window
            val pending = followState == "not_run"
            if (DeviceBridge.now() < until) {
                if (state == before && (!pending || !changedOnlyInput(before, state))) return pause()
                if (transition && state.items.isEmpty()) return pause()
                if ((transition || name == "ui.scroll") && (settling != state || settleEpoch != generation)) {
                    settling = state
                    settleEpoch = generation
                    return pause(if (transition) 100L else 32L)
                }
            }
            if (transition && state.items.isEmpty()) reject("window still loading")
            if (before != null && before != state && !transition && name != "ui.scroll") recordDelay()
            if (pending && before != null && DeviceBridge.now() < until && changedOnlyInput(before, state)) {
                act(tree, follow, "ui.click", p) {
                    checkAction()
                    if (DeviceBridge.now() >= until) reject("follow-up deadline")
                    followState = "unconfirmed"
                }
                followState = "dispatched"
                beginRead(state)
                return null
            }
            val status = when {
                opening -> "opened"
                state == before -> "unchanged"
                else -> "changed"
            }
            return finish(state, status)
        }

        fun unavailable(reason: String): JSONObject = result(if (batch) reason else null)
            .put("next", "ui.read")
            .put("after", obj("ok" to false, "status" to "unavailable", "reason" to reason))
    }
}
