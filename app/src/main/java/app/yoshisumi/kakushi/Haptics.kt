package app.yoshisumi.kakushi

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

// Use the same semantic effects as uTashiori. Compose delegates to ViewCompat
// for older Android versions and respects the device's touch feedback setting.
internal fun HapticFeedback.toggle(checked: Boolean) {
    performHapticFeedback(if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
}

internal fun HapticFeedback.step() = performHapticFeedback(HapticFeedbackType.SegmentTick)
