package kr.hs.gwangyang.temidelivery

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * On-screen number pad for the basket password: 1–9 in a 3×3 grid, then 전체삭제 · 0 · ⌫.
 * temi's system keyboard is a full text keyboard, which is awkward for a numeric password.
 */
class BasketKeypad(context: Context) {
    private val digits = StringBuilder()

    private val dotsView = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
        letterSpacing = 0.3f
        minHeight = dp(context, 64)
        hint = context.getString(R.string.basket_password_hint)
    }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(context, 20)
        setPadding(pad, pad / 2, pad, 0)
        addView(dotsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(buildGrid(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    val text: String get() = digits.toString()

    private fun buildGrid(context: Context): GridLayout = GridLayout(context).apply {
        columnCount = 3
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", CLEAR, "0", BACK)
        keys.forEach { key ->
            val button = Button(context).apply {
                this.text = key
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (key.length == 1) 30f else 20f)
                minHeight = dp(context, 72)
                setOnClickListener { press(key) }
            }
            addView(
                button,
                GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                ).apply {
                    width = 0
                    val m = dp(context, 4)
                    setMargins(m, m, m, m)
                },
            )
        }
    }

    private fun press(key: String) {
        when (key) {
            BACK -> if (digits.isNotEmpty()) digits.deleteCharAt(digits.length - 1)
            CLEAR -> digits.clear()
            else -> if (digits.length < MAX_LENGTH) digits.append(key)
        }
        dotsView.text = "●".repeat(digits.length)
    }

    private companion object {
        const val BACK = "⌫"
        const val CLEAR = "전체삭제"
        const val MAX_LENGTH = 12

        fun dp(context: Context, value: Int): Int =
            (value * context.resources.displayMetrics.density).toInt()
    }
}
