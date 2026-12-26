package com.a7c.watermark

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

object Haptics {
    /** Subtle crisp tick for selections, toggles, pills, and card taps. */
    fun tap(view: View?) {
        view ?: return
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            HapticFeedbackConstants.CLOCK_TICK
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(flag, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
    }

    /** Slightly firmer feedback for long-press preview and primary confirm/export actions. */
    fun confirm(view: View?) {
        view ?: return
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(flag, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
    }
}
