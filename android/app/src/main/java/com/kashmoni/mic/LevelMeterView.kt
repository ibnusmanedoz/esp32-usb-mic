package com.kashmoni.mic

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Simple horizontal dB meter: green bar = RMS, pale marker = peak. -60..0 dBFS. */
class LevelMeterView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {

    @Volatile var peakDb: Float = -120f
    @Volatile var rmsDb: Float = -120f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1E2A1E.toInt() }
    private val rmsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2E9E4A.toInt() }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE8F5E9.toInt() }

    private fun frac(db: Float): Float {
        if (db.isNaN() || db.isInfinite()) return 0f
        return ((db + 60f) / 60f).coerceIn(0f, 1f)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 8f
        canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)
        val rf = frac(rmsDb)
        if (rf > 0f) {
            canvas.drawRoundRect(0f, 0f, (w * rf).coerceAtLeast(r), h, r, r, rmsPaint)
        }
        val pf = frac(peakDb)
        if (pf > 0f) {
            val x = w * pf
            canvas.drawRect((x - 3f).coerceAtLeast(0f), 0f, (x + 3f).coerceAtMost(w), h, peakPaint)
        }
    }
}
