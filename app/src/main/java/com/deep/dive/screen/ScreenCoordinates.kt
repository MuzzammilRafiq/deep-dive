package com.deep.dive.screen

import kotlin.math.roundToInt

/** All model positions are fractions of the full frame, independent of JPEG resolution and orientation. */
class ScreenCoordinates(private val width: Int, private val height: Int) {
    fun x(value: Int) = pixel(value, width)
    fun y(value: Int) = pixel(value, height)
    fun modelX(px: Int): Int = normalized(px, width)
    fun modelY(py: Int): Int = normalized(py, height)
    fun model(x: Int, y: Int) = modelX(x) to modelY(y)

    private fun pixel(value: Int, size: Int): Int {
        require(value in 0..1000 && size > 0)
        return (value * size.toDouble() / 1000).roundToInt().coerceAtMost(size - 1)
    }

    private fun normalized(pixel: Int, size: Int) =
        (pixel * 1000.0 / size.coerceAtLeast(1)).roundToInt().coerceIn(0, 1000)

    companion object {
        const val RULE = "Screen coordinates and list centers use 0..1000 on each axis across the full image. " +
            "(0,0) is top left, (500,500) center, (1000,1000) bottom right. Never use pixel counts."
    }
}
