package com.deep.dive.screen

import kotlin.math.abs

/**
 * A frame boiled down to [SIDE] x [SIDE] average colours, row by row, each packed as 5 bits of red, green and blue:
 * enough to tell whether one spot of it changed, whatever moves elsewhere.
 */
class PictureTiles(private val tiles: IntArray) {
    init {
        require(tiles.size == SIDE * SIDE)
    }

    /** Whether the picture around ([x], [y]), each 0..1 of its side, looks different on [other]. */
    fun changedAround(x: Float, y: Float, other: PictureTiles): Boolean {
        val column = (x * SIDE).toInt().coerceIn(0, SIDE - 1)
        val row = (y * SIDE).toInt().coerceIn(0, SIDE - 1)
        var changed = 0
        for (r in maxOf(row - REACH, 0)..minOf(row + REACH, SIDE - 1)) {
            for (c in maxOf(column - REACH, 0)..minOf(column + REACH, SIDE - 1)) {
                if (differ(tiles[r * SIDE + c], other.tiles[r * SIDE + c])) changed++
            }
        }
        return changed >= MIN_CHANGED
    }

    /** Whether a good part of the picture is another one, as with the next photo in a gallery. */
    fun changedMuch(other: PictureTiles): Boolean = tiles.indices.count { differ(tiles[it], other.tiles[it]) } > tiles.size * MUCH

    private fun differ(a: Int, b: Int): Boolean =
        abs((a ushr 10 and 31) - (b ushr 10 and 31)) > TOLERANCE ||
            abs((a ushr 5 and 31) - (b ushr 5 and 31)) > TOLERANCE ||
            abs((a and 31) - (b and 31)) > TOLERANCE

    companion object {
        const val SIDE = 32

        /** Tiles looked at on each side of the one that is touched. */
        private const val REACH = 2

        /** Steps of 31 a colour may move without counting: compression, a shimmer, a slow fade. */
        private const val TOLERANCE = 3

        /** Fewer changed tiles than this are a blinking cursor or a passing speck. */
        private const val MIN_CHANGED = 3

        /** A wide photo covers a third of an upright screen, and some of it looks like the one before. */
        private const val MUCH = 0.15
    }
}
