package com.deep.dive.agent

/**
 * Where the Set-of-Mark labels of a marked screenshot go: an outline around each element and a small numbered tag
 * at one of its corners, the first corner whose tag covers no tag already placed. Pure geometry (no Android), so it
 * is tested on the JVM; [com.deep.dive.service.MarkPainter] draws it.
 */
object MarkLayout {
    class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun overlaps(o: Box): Boolean = left < o.right && o.left < right && top < o.bottom && o.top < bottom
    }

    class Tag(val index: Int, val label: String, val box: Box, val tag: Box, val pad: Float)

    /** Tag text height for a [width] x [height] image: readable at the sizes models look at (about 1/60 of the long edge). */
    fun textSize(width: Int, height: Int): Float = (maxOf(width, height) / 60f).coerceIn(11f, 28f)

    fun place(marks: List<ScreenMark>, scale: Float, width: Int, height: Int, measure: (String) -> Float) =
        place(marks, scale, width, height, scale, measure)

    /** [scale]: image pixels per display pixel; [measure] the drawn width of a label. */
    fun place(marks: List<ScreenMark>, scale: Float, width: Int, height: Int, scaleY: Float, measure: (String) -> Float): List<Tag> {
        val size = textSize(width, height)
        val pad = size / 6
        val tagH = size + 2 * pad
        val placed = ArrayList<Tag>(marks.size)
        for (m in marks) {
            val b = m.bounds
            val box = Box(
                (b.left * scale).coerceIn(0f, width.toFloat()), (b.top * scaleY).coerceIn(0f, height.toFloat()),
                (b.right * scale).coerceIn(0f, width.toFloat()), (b.bottom * scaleY).coerceIn(0f, height.toFloat()),
            )
            if (box.right - box.left < 1f || box.bottom - box.top < 1f) continue
            val label = m.index.toString()
            val tagW = measure(label) + 2 * pad
            val maxL = maxOf(0f, width - tagW)
            val maxT = maxOf(0f, height - tagH)
            val tag = pickCorner(box, tagW, tagH, maxL, maxT, placed)
            placed += Tag(m.index, label, box, tag, pad)
        }
        return placed
    }

    private fun pickCorner(box: Box, tagW: Float, tagH: Float, maxL: Float, maxT: Float, placed: List<Tag>): Box {
        var first: Box? = null
        for (i in 0 until 5) {
            val rawL = if (i == 1 || i == 3) box.right - tagW else box.left
            val rawT = when (i) {
                0, 1 -> box.top
                2, 3 -> box.bottom - tagH
                else -> box.top - tagH
            }
            val l = rawL.coerceIn(0f, maxL)
            val t = rawT.coerceIn(0f, maxT)
            val r = l + tagW
            val b = t + tagH
            var blocked = false
            for (j in placed.indices) {
                val o = placed[j].tag
                if (l < o.right && o.left < r && t < o.bottom && o.top < b) {
                    blocked = true
                    break
                }
            }
            if (!blocked) return Box(l, t, r, b)
            if (i == 0) first = Box(l, t, r, b)
        }
        return first!!
    }
}
