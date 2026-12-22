package app.yoshisumi.kakushi

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs

internal val LocalTvDebug = staticCompositionLocalOf<TvDebug?> { null }

internal class TvDebug {
    var enabled by mutableStateOf(false)
        private set
    private var taps = 0
    private var last = 0L

    fun reset() {
        enabled = false
        interrupt()
    }

    fun interrupt() { taps = 0 }

    fun tapLogo(time: Long): Boolean {
        if (time - last !in 0L..500L) interrupt()
        last = time
        if (++taps < 7) return false
        interrupt()
        enabled = !enabled
        return true
    }
}

internal fun tvDebugVolume(key: Int, action: Int, repeat: Int, cancelled: Boolean): Int? {
    if (action != KeyEvent.ACTION_DOWN || repeat != 0 || cancelled) return null
    return when (key) {
        KeyEvent.KEYCODE_VOLUME_UP -> KeyEvent.KEYCODE_MENU
        KeyEvent.KEYCODE_VOLUME_DOWN -> KeyEvent.KEYCODE_BACK
        else -> null
    }
}

internal enum class TvDebugTarget { Pass, Logo, Remote }

internal fun tvDebugTarget(source: Int, tool: Int, enabled: Boolean, logo: Boolean): TvDebugTarget {
    if ((source and InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN ||
        tool != MotionEvent.TOOL_TYPE_FINGER && tool != MotionEvent.TOOL_TYPE_UNKNOWN) return TvDebugTarget.Pass
    return when {
        logo -> TvDebugTarget.Logo
        enabled -> TvDebugTarget.Remote
        else -> TvDebugTarget.Pass
    }
}

internal enum class TvDebugPhase { Down, LongPress, Up, Cancel }

// Defer OK until the tap is known or the long-press timer fires. A swipe
// must never begin a press on the focused button, even for one frame.
internal class TvDebugGesture(
    private val slop: Float,
    private val send: (Int, TvDebugPhase) -> Unit,
) {
    private var moved = false
    private var held = false
    private var finished = false

    fun move(dx: Float, dy: Float) {
        if (dx * dx + dy * dy > slop * slop) {
            moved = true
            if (held) cancel()
        }
    }

    fun hold() {
        if (moved || held || finished) return
        held = true
        send(KeyEvent.KEYCODE_DPAD_CENTER, TvDebugPhase.Down)
        if (!finished) send(KeyEvent.KEYCODE_DPAD_CENTER, TvDebugPhase.LongPress)
    }

    fun cancel() {
        if (finished) return
        finished = true
        if (held) send(KeyEvent.KEYCODE_DPAD_CENTER, TvDebugPhase.Cancel)
    }

    fun finish(dx: Float, dy: Float) {
        move(dx, dy)
        if (finished) return
        finished = true
        val key = when {
            !moved -> KeyEvent.KEYCODE_DPAD_CENTER
            maxOf(abs(dx), abs(dy)) < 2 * slop -> return
            abs(dx) > abs(dy) -> if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            else -> if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        }
        if (!held) send(key, TvDebugPhase.Down)
        send(key, TvDebugPhase.Up)
    }
}

@Composable
private fun tvDebugWindow(): Window? {
    val view = LocalView.current
    val dialog = remember(view) {
        generateSequence(view) { it.parent as? View }.filterIsInstance<DialogWindowProvider>().firstOrNull()
    }
    // Never fall back to the Activity for a separate, unrecognised window.
    return dialog?.window ?: LocalActivity.current?.window?.takeIf { it.decorView === view.rootView }
}

// Receive MENU at the public window boundary, even before the first lazy
// item is attached. Both a physical MENU and a simulated one pass here.
private class TvMenuInput(
    private val delegate: Window.Callback, private val home: () -> Unit, private val lifecycle: Lifecycle,
    val navigation: TvNavigation?,
) : Window.Callback by delegate {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A keypad can move left within its grid. Give it first refusal;
        // while a settings page is loading there may be no focused row yet.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && navigation?.section == TvSection.Settings) {
            val request = navigation.request
            if (!delegate.dispatchKeyEvent(event) && request == navigation.request &&
                event.action == KeyEvent.ACTION_DOWN && !event.isCanceled &&
                lifecycle.currentState == Lifecycle.State.RESUMED) navigation.leftEdge(event.repeatCount)
            return true
        }
        if (event.keyCode != KeyEvent.KEYCODE_MENU) return delegate.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            !event.isCanceled && lifecycle.currentState == Lifecycle.State.RESUMED) home()
        return true
    }
}

@Composable
internal fun Modifier.tvDebugInput(nav: TvNavigation? = LocalTvNavigation.current, cancel: (() -> Unit)? = null): Modifier {
    val debug = LocalTvDebug.current
    if (debug == null && nav == null) return this
    val window = tvDebugWindow() ?: return this
    TvImmersiveBars(window)
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dismiss by rememberUpdatedState(cancel)
    DisposableEffect(window, view, debug, nav, lifecycle) {
        val original = window.callback ?: return@DisposableEffect onDispose {}
        val keys = if (nav != null) TvMenuInput(original, {
            dismiss?.invoke()
            nav.mainMenu()
        }, lifecycle, nav.takeIf { cancel == null }) else original
        val simulator = debug?.let { TvDebugInput(it, view, keys) }
        val input = simulator ?: keys
        window.callback = input
        onDispose {
            simulator?.cancel()
            if (window.callback === input) window.callback = original
        }
    }
    return this
}

private class TvLogo {
    var coordinates: LayoutCoordinates? = null

    fun hit(x: Float, y: Float): Boolean {
        val current = coordinates ?: return false
        return current.isAttached && current.boundsInWindow().contains(Offset(x, y))
    }
}

@Composable
internal fun Modifier.tvDebugLogo(): Modifier {
    if (LocalTvDebug.current == null) return this
    val window = tvDebugWindow() ?: return this
    val logo = remember(window) { TvLogo() }
    DisposableEffect(logo) {
        onDispose {
            val input = window.callback as? TvDebugInput
            if (input != null && input.logo === logo) input.logo = null
        }
    }
    return onGloballyPositioned {
        logo.coordinates = it
        (window.callback as? TvDebugInput)?.logo = logo
    }
}

// One per Android window. Capture before Compose hit testing, including
// already-scrolling lists, drawer scrims and dialogs with no focused row yet.
private class TvDebugInput(
    private val debug: TvDebug,
    private val view: View,
    private val original: Window.Callback,
) : Window.Callback by original {
    var logo: TvLogo? = null
        set(value) {
            if (field !== value) cancel()
            field = value
        }
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    private var captured = false
    private var logoDown = false
    private var x = 0f
    private var y = 0f
    private var gesture: TvDebugGesture? = null
    private val hold = Runnable {
        if (debug.enabled && view.hasWindowFocus()) gesture?.hold() else cancel()
    }

    fun cancel() {
        view.removeCallbacks(hold)
        gesture?.cancel()
        gesture = null
        logoDown = false
        debug.interrupt()
        // Keep swallowing the rest of a captured stream, including its UP.
    }

    private fun restoreFocus() {
        if (view.isInTouchMode) view.requestFocusFromTouch()
        else if (!view.hasFocus()) view.requestFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) cancel()
        original.onWindowFocusChanged(hasFocus)
        if (hasFocus && debug.enabled) restoreFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) cancel()
        if (!debug.enabled || event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return original.dispatchKeyEvent(event)
        val key = tvDebugVolume(event.keyCode, event.action, event.repeatCount, event.isCanceled)
        if (key != null && view.hasWindowFocus()) {
            val back = view.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher
            if (key == KeyEvent.KEYCODE_BACK && back != null) {
                // Predictive back can bypass synthetic BACK events. The
                // dialog's decor owns a different dispatcher from HomeActivity.
                // A volume chord may arrive before Compose has enabled
                // BackHandler for a just-opened menu. Keep home exit native.
                if ((original as? TvMenuInput)?.navigation?.back() != true) back.onBackPressed()
            } else {
                restoreFocus()
                send(key, TvDebugPhase.Down, event.downTime)
                send(key, TvDebugPhase.Up, event.downTime)
            }
        }
        return true
    }

    private fun send(key: Int, phase: TvDebugPhase, down: Long) {
        val up = phase == TvDebugPhase.Up || phase == TvDebugPhase.Cancel
        val flags = when (phase) {
            TvDebugPhase.LongPress -> KeyEvent.FLAG_LONG_PRESS
            TvDebugPhase.Cancel -> KeyEvent.FLAG_CANCELED
            else -> 0
        }
        // The main window handles MENU before focus dispatch. A Dialog receives
        // its own key pair and cannot toggle the drawer behind it.
        original.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(),
            if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, key,
            if (phase == TvDebugPhase.LongPress) 1 else 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
            0, flags, InputDevice.SOURCE_DPAD))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (captured) cancel()
            x = event.x
            y = event.y
            val route = tvDebugTarget(event.source, event.getToolType(0), debug.enabled, logo?.hit(x, y) == true)
            logoDown = route == TvDebugTarget.Logo
            if (!logoDown) debug.interrupt()
            captured = route != TvDebugTarget.Pass
            if (route == TvDebugTarget.Remote && view.hasWindowFocus()) {
                restoreFocus()
                val down = event.downTime
                gesture = TvDebugGesture(slop) { key, phase -> send(key, phase, down) }
                view.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
            }
        }
        if (!captured) return original.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_CANCEL || event.pointerCount != 1 || !view.hasWindowFocus()) {
            cancel()
        } else {
            for (i in 0 until event.historySize) move(event.getHistoricalX(i), event.getHistoricalY(i))
            move(event.x, event.y)
            if (action == MotionEvent.ACTION_UP) {
                view.removeCallbacks(hold)
                val long = event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                if (logoDown) {
                    if (long || logo?.hit(event.x, event.y) != true) debug.interrupt()
                    else if (debug.tapLogo(event.eventTime)) {
                        if (debug.enabled) restoreFocus()
                        val text = if (debug.enabled) R.string.tv_debug_on else R.string.tv_debug_off
                        Toast.makeText(view.context, text, Toast.LENGTH_SHORT).show()
                    }
                } else if (debug.enabled) {
                    if (long) gesture?.hold()
                    gesture?.finish(event.x - x, event.y - y)
                } else cancel()
                gesture = null
                logoDown = false
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) captured = false
        return true
    }

    private fun move(toX: Float, toY: Float) {
        val dx = toX - x
        val dy = toY - y
        if (logoDown && dx * dx + dy * dy > slop * slop) cancel()
        gesture?.move(dx, dy)
    }
}
