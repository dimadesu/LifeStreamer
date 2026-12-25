package com.dimadesu.lifestreamer.ui

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding

fun ComponentActivity.enableEdgeToEdgeForDarkBackground() {
    val darkStyle = SystemBarStyle.dark(Color.TRANSPARENT)
    enableEdgeToEdge(
        statusBarStyle = darkStyle,
        navigationBarStyle = darkStyle
    )
}

fun View.applySystemBarAndCutoutPadding(
    applyLeft: Boolean = true,
    applyTop: Boolean = true,
    applyRight: Boolean = true,
    applyBottom: Boolean = true
) {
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
            left = initialPadding.left + if (applyLeft) insets.left else 0,
            top = initialPadding.top + if (applyTop) insets.top else 0,
            right = initialPadding.right + if (applyRight) insets.right else 0,
            bottom = initialPadding.bottom + if (applyBottom) insets.bottom else 0
        )
        windowInsets
    }
    ViewCompat.requestApplyInsets(this)
}

fun View.applySystemBarAndCutoutMargin(
    applyLeft: Boolean = true,
    applyTop: Boolean = true,
    applyRight: Boolean = true,
    applyBottom: Boolean = true
) {
    val params = layoutParams as? ViewGroup.MarginLayoutParams ?: return
    val initialMargins = Padding(
        left = params.leftMargin,
        top = params.topMargin,
        right = params.rightMargin,
        bottom = params.bottomMargin
    )

    ViewCompat.setOnApplyWindowInsetsListener(this) { view, windowInsets ->
        val insets = windowInsets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            leftMargin = initialMargins.left + if (applyLeft) insets.left else 0
            topMargin = initialMargins.top + if (applyTop) insets.top else 0
            rightMargin = initialMargins.right + if (applyRight) insets.right else 0
            bottomMargin = initialMargins.bottom + if (applyBottom) insets.bottom else 0
        }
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
