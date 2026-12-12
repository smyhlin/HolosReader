package com.holos.reader.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import com.holos.reader.tts.ReaderPreferences

/** Only a stream that starts on the handle belongs to the sheet, not its ScrollView. */
internal fun Activity.bindSheetHandle(
    handle: View,
    target: View,
    prefs: ReaderPreferences,
    dismissDp: Int,
    onExpand: (() -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
) {
    val density = resources.displayMetrics.density
    var startY = 0f
    handle.tag = "sheet_handle"
    handle.setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.parent.requestDisallowInterceptTouchEvent(true)
                target.animate().cancel()
                target.translationY = 0f
                startY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - startY
                target.translationY = when {
                    dy >= 0 -> dy
                    onExpand != null -> (dy * 0.25f).coerceAtLeast(-36 * density)
                    else -> 0f
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                target.translationY = 0f
            }
            MotionEvent.ACTION_UP -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                val dy = (event.rawY - startY) / density
                val resize = when {
                    dy < -55 -> onExpand
                    dy > 85 -> onCollapse
                    else -> null
                }
                when {
                    resize != null -> {
                        target.translationY = 0f
                        resize()
                    }
                    prefs.shouldReduceMotion(this) -> {
                        target.translationY = 0f
                        if (dy > dismissDp) finish()
                    }
                    dy > dismissDp -> target.animate().translationY(resources.displayMetrics.heightPixels.toFloat())
                        .setDuration(180L).withEndAction { if (target.isAttachedToWindow) finish() }.start()
                    else -> target.animate().translationY(0f).setDuration(150L).start()
                }
            }
        }
        true
    }
}
