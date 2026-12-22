package com.phoneuse.service

import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.media.ImageReader
import android.os.Build
import com.phoneuse.log.Log
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Downscales hardware-backed screenshot [Bitmap]s directly on the GPU into smaller mutable software ARGB_8888
 * bitmaps, avoiding an 18 MB 1440p GPU->CPU copy before CPU scaling.
 *
 * All [HardwareRenderer] / [RenderNode] / [ImageReader] operations are pinned to a single dedicated daemon thread
 * (per Android's RenderNode threading contract), clear their content root and display list right after readback so
 * source hardware buffers are released immediately, fall back cleanly on contention or timeout, and trip a circuit
 * breaker after repeated failures.
 */
internal object GpuScaler {
    private const val TAG = "GpuScaler"
    private const val MAX_SLOTS = 4
    private const val MAX_POOLED_BITMAPS = 2
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val GPU_TIMEOUT_MS = 500L

    private val busy = AtomicBoolean(false)
    @Volatile private var disabled = false
    private val consecutiveFailures = AtomicInteger(0)
    @Volatile private var loggedFailure = false
    private val poolLock = Any()
    private val bitmapPool = ArrayList<Bitmap>(MAX_POOLED_BITMAPS)

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vd-gpu-scale").apply { isDaemon = true }
    }

    // Accessed strictly on [executor]'s single thread.
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val slots = LinkedHashMap<Long, Slot>(8, 0.75f, true)

    private class Slot(
        val width: Int,
        val height: Int,
        val reader: ImageReader,
        val renderer: HardwareRenderer,
        val node: RenderNode,
        val dstRect: Rect,
    ) {
        var rowScratch: ByteArray? = null

        fun close() {
            try { renderer.clearContent() } catch (_: Throwable) { }
            try { node.discardDisplayList() } catch (_: Throwable) { }
            try { renderer.destroy() } catch (_: Throwable) { }
            try { reader.close() } catch (_: Throwable) { }
            rowScratch = null
        }
    }

    sealed interface ScaleResult {
        class Ok(val bitmap: Bitmap) : ScaleResult
        /** GPU path skipped (disabled/busy) or failed synchronously before timeout; caller may fall back to CPU. */
        data object Fallback : ScaleResult
        /** GPU worker timed out while still referencing the source buffer; caller must NOT touch the source again. */
        data object TimedOut : ScaleResult
    }

    /**
     * Downscales [hw] on the dedicated GPU thread. [releaseSource] is invoked exactly once by the worker's
     * finally block whenever the task is actually submitted (caller should hold a 2-ref counter so the source
     * HardwareBuffer is recycled only after both caller and worker are done).
     */
    fun scaleToSoftware(hw: Bitmap, dstW: Int, dstH: Int, onWorkerDone: () -> Unit): ScaleResult {
        if (disabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || dstW <= 0 || dstH <= 0) {
            onWorkerDone()
            return ScaleResult.Fallback
        }
        // Never block screenshot callers if the GPU thread is busy or stalled: fall back to CPU immediately.
        if (!busy.compareAndSet(false, true)) {
            onWorkerDone()
            return ScaleResult.Fallback
        }
        return try {
            val abandoned = AtomicBoolean(false)
            val future = executor.submit<Bitmap?> {
                try {
                    val bmp = scaleOnRenderThread(hw, dstW, dstH)
                    if (bmp != null && abandoned.get()) {
                        bmp.recycle()
                        null
                    } else {
                        bmp
                    }
                } finally {
                    try { onWorkerDone() } catch (_: Throwable) { }
                    busy.set(false)
                }
            }
            try {
                val bmp = future.get(GPU_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (bmp != null) {
                    consecutiveFailures.set(0)
                    ScaleResult.Ok(bmp)
                } else {
                    ScaleResult.Fallback
                }
            } catch (t: java.util.concurrent.ExecutionException) {
                recordFailure("GPU downscale failed", t)
                ScaleResult.Fallback
            } catch (t: InterruptedException) {
                abandoned.set(true)
                Thread.currentThread().interrupt()
                recordFailure("GPU downscale interrupted", t)
                ScaleResult.TimedOut
            } catch (t: Throwable) {
                // TimeoutException or CancellationException: worker may still reference [hw]; caller must not touch it.
                abandoned.set(true)
                recordFailure("GPU downscale timed out", t)
                disableAndRelease()
                ScaleResult.TimedOut
            }
        } catch (t: Throwable) {
            busy.set(false)
            onWorkerDone()
            recordFailure("GPU downscale submission failed", t)
            ScaleResult.Fallback
        }
    }

    /** Returns a mutable ARGB_8888 bitmap of ([w], [h]) from the small pool, or allocates a fresh one. */
    private fun acquireBitmap(w: Int, h: Int): Bitmap {
        synchronized(poolLock) {
            for (i in bitmapPool.lastIndex downTo 0) {
                val b = bitmapPool[i]
                if (b.isRecycled) {
                    bitmapPool.removeAt(i)
                    continue
                }
                if (b.width == w && b.height == h && b.isMutable && b.config == Bitmap.Config.ARGB_8888) {
                    bitmapPool.removeAt(i)
                    return b
                }
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Returns [bitmap] to the small reusable pool when safe, or recycles it. Guards against double-return
     * (identity check) and already-recycled bitmaps.
     */
    fun releaseBitmap(bitmap: Bitmap) {
        var toRecycle: Bitmap? = null
        synchronized(poolLock) {
            if (bitmap.isRecycled) return
            for (b in bitmapPool) {
                if (b === bitmap) return
            }
            if (!disabled && bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
                if (bitmapPool.size >= MAX_POOLED_BITMAPS) {
                    toRecycle = bitmapPool.removeAt(0)
                }
                bitmapPool.add(bitmap)
            } else {
                toRecycle = bitmap
            }
        }
        try { toRecycle?.recycle() } catch (_: Throwable) { }
    }

    private fun clearBitmapPool() {
        val toRecycle: List<Bitmap>
        synchronized(poolLock) {
            toRecycle = bitmapPool.toList()
            bitmapPool.clear()
        }
        for (b in toRecycle) {
            try { if (!b.isRecycled) b.recycle() } catch (_: Throwable) { }
        }
    }

    /** Releases all cached GPU renderers/ImageReaders and pooled bitmaps. Safe to call anytime. */
    fun release() {
        clearBitmapPool()
        try {
            executor.execute {
                for (slot in slots.values) slot.close()
                slots.clear()
            }
        } catch (_: Throwable) {
        }
    }

    private fun disableAndRelease() {
        disabled = true
        release()
    }

    private fun scaleOnRenderThread(hw: Bitmap, dstW: Int, dstH: Int): Bitmap? {
        val key = (dstW.toLong() shl 32) or (dstH.toLong() and 0xffffffffL)
        var slot = slots[key]
        var image: android.media.Image? = null
        return try {
            if (slot == null) {
                val reader = ImageReader.newInstance(dstW, dstH, PixelFormat.RGBA_8888, 2)
                val renderer = try {
                    HardwareRenderer().apply {
                        setSurface(reader.surface)
                        setOpaque(true)
                    }
                } catch (t: Throwable) {
                    try { reader.close() } catch (_: Throwable) { }
                    throw t
                }
                val node = RenderNode("vd-gpu-scale").apply { setPosition(0, 0, dstW, dstH) }
                slot = Slot(dstW, dstH, reader, renderer, node, Rect(0, 0, dstW, dstH))
                slots[key] = slot
                while (slots.size > MAX_SLOTS) {
                    val oldestKey = slots.entries.first().key
                    if (oldestKey == key) break
                    slots.remove(oldestKey)?.close()
                }
            }
            val canvas = slot.node.beginRecording(dstW, dstH)
            try {
                canvas.drawBitmap(hw, null, slot.dstRect, filterPaint)
            } finally {
                slot.node.endRecording()
            }
            slot.renderer.setContentRoot(slot.node)
            val status = slot.renderer.createRenderRequest()
                .setWaitForPresent(true)
                .syncAndDraw()
            if (status != HardwareRenderer.SYNC_OK && status != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
                evict(key)
                recordFailure("syncAndDraw returned $status", null)
                return null
            }
            image = slot.reader.acquireLatestImage()
            if (image == null) {
                evict(key)
                recordFailure("acquireLatestImage returned null", null)
                return null
            }
            val plane = image.planes.firstOrNull() ?: return null
            if (plane.pixelStride != 4) return null
            val rowStride = plane.rowStride
            val rowBytes = dstW * 4
            if (rowStride < rowBytes) return null
            val src = plane.buffer
            val out = acquireBitmap(dstW, dstH)
            try {
                if (rowStride == rowBytes) {
                    src.position(0)
                    out.copyPixelsFromBuffer(src)
                } else {
                    val needed = rowBytes * dstH
                    val tight = slot.rowScratch?.takeIf { it.size == needed } ?: ByteArray(needed).also { slot.rowScratch = it }
                    for (row in 0 until dstH) {
                        src.position(row * rowStride)
                        src.get(tight, row * rowBytes, rowBytes)
                    }
                    out.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
                }
            } catch (t: Throwable) {
                releaseBitmap(out)
                throw t
            }
            out
        } catch (t: Throwable) {
            evict(key)
            recordFailure("GPU downscale threw", t)
            null
        } finally {
            try { image?.close() } catch (_: Throwable) { }
            // Release the display list's reference to the 1440p source HardwareBuffer immediately.
            slots[key]?.let { s ->
                try { s.renderer.clearContent() } catch (_: Throwable) { }
                try { s.node.discardDisplayList() } catch (_: Throwable) { }
            }
        }
    }

    private fun evict(key: Long) {
        slots.remove(key)?.close()
    }

    private fun recordFailure(message: String, t: Throwable?) {
        val count = consecutiveFailures.incrementAndGet()
        if (!loggedFailure) {
            loggedFailure = true
            Log.w(TAG, "$message; falling back to CPU scaling", t)
        }
        if (count >= MAX_CONSECUTIVE_FAILURES) {
            disableAndRelease()
            Log.w(TAG, "Disabling GPU downscale after $count consecutive failures; using CPU scaling")
        }
    }
}
