package com.dimadesu.lifestreamer.ui

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

fun View.applySystemBarAndCutoutPadding() {
    val initialPadding = Padding(
        left = paddingLeft,
        top = paddingTop,
        right = paddingRight,
        bottom = paddingBottom
    )

    ViewCompat.setOnApplyWindowInsetsListener(this) { view, windowInsets ->
        val insets = windowInsets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        view.updatePadding(
            left = initialPadding.left + insets.left,
            top = initialPadding.top + insets.top,
            right = initialPadding.right + insets.right,
            bottom = initialPadding.bottom + insets.bottom
        )
        windowInsets
    }
    ViewCompat.requestApplyInsets(this)
}

private data class Padding(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)
