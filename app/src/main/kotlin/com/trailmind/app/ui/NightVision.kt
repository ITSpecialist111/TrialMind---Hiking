package com.trailmind.app.ui

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.View

/** A final red-only pass also covers custom map symbols and third-party raster colours. */
object NightVision {
    fun paint(invert: Boolean = false): Paint {
        val sign = if (invert) -1f else 1f
        return Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                .213f * sign, .715f * sign, .072f * sign, 0f, if (invert) 255f else 0f,
                if (invert) -.213f else 0f, if (invert) -.715f else 0f, if (invert) -.072f else 0f, 0f, if (invert) 255f else 0f,
                if (invert) -.213f else 0f, if (invert) -.715f else 0f, if (invert) -.072f else 0f, 0f, if (invert) 255f else 0f,
                0f, 0f, 0f, 1f, 0f,
            )))
        }
    }

    fun apply(view: View, enabled: Boolean) {
        view.setLayerType(if (enabled) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE,
            if (enabled) paint() else null)
    }
}
