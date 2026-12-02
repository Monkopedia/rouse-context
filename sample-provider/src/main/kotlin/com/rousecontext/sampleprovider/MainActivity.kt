package com.rousecontext.sampleprovider

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView

/** Says what this app is. Doubles as the provider's settings activity. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padding = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            PADDING_DP,
            resources.displayMetrics
        ).toInt()
        val text = TextView(this).apply {
            setText(R.string.main_text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TEXT_SP)
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }

    private companion object {
        const val PADDING_DP = 24f
        const val TEXT_SP = 16f
    }
}
