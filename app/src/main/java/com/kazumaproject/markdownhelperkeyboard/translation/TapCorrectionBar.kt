package com.kazumaproject.markdownhelperkeyboard.translation

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Lightweight on-demand candidate strip that appears only when the user taps
 * a word in committed text to fix a misconversion.
 */
internal class TapCorrectionBar(
    context: Context,
    private val onHeightChanged: (Int) -> Unit,
) : LinearLayout(context) {

    private fun dp(size: Int) = (size * resources.displayMetrics.density + 0.5f).toInt()

    private val chipContainer = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }

    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(chipContainer)
    }

    private val closeButton = TextView(context).apply {
        text = "×"
        textSize = 18f
        setTextColor(0xffcbd5e1.toInt())
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
    }

    private var currentHeightPx = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        setBackgroundColor(0xff1e293b.toInt())
        addView(scroller, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(closeButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    fun show(
        candidates: List<String>,
        onSelect: (String) -> Unit,
        onDismiss: () -> Unit,
    ) {
        if (candidates.isEmpty()) {
            hide()
            return
        }
        chipContainer.removeAllViews()
        for (candidate in candidates) {
            val chip = TextView(context).apply {
                text = candidate
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setSingleLine()
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    setColor(0xff334155.toInt())
                    cornerRadius = dp(8).toFloat()
                }
                setOnClickListener {
                    hide()
                    onSelect(candidate)
                }
            }
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            chipContainer.addView(chip, lp)
        }
        closeButton.setOnClickListener {
            hide()
            onDismiss()
        }
        scroller.scrollTo(0, 0)
        visibility = VISIBLE
        updateHeight(dp(BAR_HEIGHT_DP))
    }

    fun hide() {
        if (visibility == GONE && currentHeightPx == 0) return
        visibility = GONE
        chipContainer.removeAllViews()
        closeButton.setOnClickListener(null)
        updateHeight(0)
    }

    val isShowing: Boolean
        get() = visibility == VISIBLE

    private fun updateHeight(height: Int) {
        if (currentHeightPx == height) return
        currentHeightPx = height
        (layoutParams as? FrameLayout.LayoutParams)?.let {
            it.height = height
            layoutParams = it
        }
        onHeightChanged(height)
    }

    companion object {
        private const val BAR_HEIGHT_DP = 44
    }
}
