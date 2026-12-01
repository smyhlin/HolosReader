package com.holos.reader.ui

/**
 * Pure JVM policy for the opt-in compact fullscreen clock & battery indicator (#173).
 *
 * - Default OFF for migration safety.
 * - Visible only when fullscreen mode is active, the overlay is opted in, and reader chrome is hidden
 *   (so system bars / chrome are not duplicated).
 */
object FullscreenStatusOverlayPolicy {
    fun shouldShow(
        fullscreenMode: Boolean,
        overlayEnabled: Boolean,
        chromeVisible: Boolean,
    ): Boolean = fullscreenMode && overlayEnabled && !chromeVisible

    fun computeBatteryPercent(level: Int, scale: Int): Int? {
        if (level < 0 || scale <= 0) return null
        return ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
    }

    fun formatCompactStatus(
        timeText: String,
        batteryPercent: Int?,
        isCharging: Boolean = false,
    ): String {
        val cleanTime = timeText.trim()
        val batteryPart = batteryPercent?.coerceIn(0, 100)?.let { pct ->
            if (isCharging) "⚡$pct%" else "$pct%"
        }
        return when {
            cleanTime.isNotEmpty() && batteryPart != null -> "$cleanTime · $batteryPart"
            cleanTime.isNotEmpty() -> cleanTime
            batteryPart != null -> batteryPart
            else -> ""
        }
    }

    fun formatAccessibilityDescription(
        timeText: String,
        batteryPercent: Int?,
        isCharging: Boolean,
        english: Boolean,
    ): String {
        val parts = mutableListOf<String>()
        val cleanTime = timeText.trim()
        if (cleanTime.isNotEmpty()) {
            parts += if (english) "Time $cleanTime" else "Час $cleanTime"
        }
        if (batteryPercent != null) {
            val pct = batteryPercent.coerceIn(0, 100)
            parts += if (english) {
                if (isCharging) "Battery $pct percent, charging" else "Battery $pct percent"
            } else {
                if (isCharging) "Заряд $pct відсотків, заряджається" else "Заряд $pct відсотків"
            }
        }
        return parts.joinToString(", ")
    }
}
