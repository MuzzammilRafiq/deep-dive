package com.phoneuse.service

/** Pool 4x4 samples into 32x32 quantized RGB tiles. Colour changes matter even on a uniform canvas. */
internal object VisualHash {
    const val SIZE = 128

    fun of(pixels: IntArray): Long {
        var hash = 17L
        for (y in 0 until SIZE step 4) for (x in 0 until SIZE step 4) {
            var red = 0
            var green = 0
            var blue = 0
            for (dy in 0..3) for (dx in 0..3) {
                val pixel = pixels[(y + dy) * SIZE + x + dx]
                red += pixel ushr 16 and 255
                green += pixel ushr 8 and 255
                blue += pixel and 255
            }
            val tile = ((red / 128) shl 10) or ((green / 128) shl 5) or (blue / 128)
            hash = hash * 65599 + tile
        }
        return hash
    }
}
