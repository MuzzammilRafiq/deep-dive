package com.deep.dive.service

/** Pool 4x4 samples into 32x32 quantized RGB tiles. Colour changes matter even on a uniform canvas. */
internal object VisualHash {
    const val SIZE = 128

    fun of(pixels: IntArray): Long = ofTiles(tiles(pixels))

    fun ofTiles(tiles: IntArray): Long = tiles.fold(17L) { hash, tile -> hash * 65599 + tile }

    /** Row by row, as [com.deep.dive.screen.PictureTiles] wants them. */
    fun tiles(pixels: IntArray): IntArray {
        val tiles = IntArray((SIZE / 4) * (SIZE / 4))
        var next = 0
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
            tiles[next++] = ((red / 128) shl 10) or ((green / 128) shl 5) or (blue / 128)
        }
        return tiles
    }
}
