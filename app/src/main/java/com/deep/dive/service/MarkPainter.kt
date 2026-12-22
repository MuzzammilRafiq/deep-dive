package com.deep.dive.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.deep.dive.agent.MarkLayout
import com.deep.dive.agent.ScreenMark

/** Draws Set-of-Mark labels (see [MarkLayout]) onto a screenshot, in place. */
object MarkPainter {
    /** Outline and tag colours, cycled by element number so neighbours differ. */
    private val COLORS = intArrayOf(
        Color.rgb(230, 25, 75), Color.rgb(0, 130, 200), Color.rgb(60, 160, 60), Color.rgb(245, 130, 48),
        Color.rgb(145, 30, 180), Color.rgb(0, 128, 128), Color.rgb(170, 110, 40), Color.rgb(128, 0, 0),
    )

    private class Paints {
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isFakeBoldText = true
        }
        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        val fill = Paint().apply {
            style = Paint.Style.FILL
        }
    }

    private val paints = ThreadLocal.withInitial(::Paints)

    /** Bounds are in display pixels, even when Android returns a lower resolution buffer. */
    fun paint(bitmap: Bitmap, marks: List<ScreenMark>, displayWidth: Int, displayHeight: Int) {
        if (!bitmap.isMutable || displayWidth <= 0 || displayHeight <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return
        val canvas = Canvas(bitmap)
        val textSize = MarkLayout.textSize(bitmap.width, bitmap.height)
        val p = paints.get()!!
        val text = p.text.apply { this.textSize = textSize }
        val outline = p.outline.apply { strokeWidth = maxOf(1.5f, textSize / 9) }
        val fill = p.fill
        val tags = MarkLayout.place(
            marks, bitmap.width.toFloat() / displayWidth, bitmap.width, bitmap.height,
            scaleY = bitmap.height.toFloat() / displayHeight,
        ) { text.measureText(it) }
        for (t in tags) {
            outline.color = COLORS[t.index % COLORS.size]
            canvas.drawRect(t.box.left, t.box.top, t.box.right, t.box.bottom, outline)
        }
        // Tags after all outlines, so no outline crosses a number.
        val descentHalf = text.descent() / 2
        for (t in tags) {
            fill.color = COLORS[t.index % COLORS.size]
            canvas.drawRect(t.tag.left, t.tag.top, t.tag.right, t.tag.bottom, fill)
            canvas.drawText(t.label, t.tag.left + t.pad, t.tag.bottom - t.pad - descentHalf, text)
        }
    }
}
