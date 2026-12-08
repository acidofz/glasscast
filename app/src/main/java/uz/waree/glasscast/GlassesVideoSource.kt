package uz.waree.glasscast

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.view.Surface
import com.pedro.encoder.input.sources.video.VideoSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * RootEncoder video source fed with bitmaps from the glasses.
 * It paints the latest frame onto the encoder's input surface at a steady fps,
 * so both the on-screen preview and the RTMP stream get the same picture.
 */
class GlassesVideoSource : VideoSource() {

    @Volatile var frame: Bitmap? = null
    @Volatile var landscape: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var surface: Surface? = null
    private var texture: SurfaceTexture? = null
    private var bufW = 0
    private var bufH = 0

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private var blurSrc: Bitmap? = null
    private var blurFrom: Bitmap? = null

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean = true

    override fun start(surfaceTexture: SurfaceTexture) {
        stop()
        texture = surfaceTexture
        resizeIfNeeded()
        surface = Surface(surfaceTexture)
        val period = 1000L / fps.coerceIn(1, 60)
        job = scope.launch {
            while (isActive) {
                val t0 = System.currentTimeMillis()
                drawOnce()
                val left = period - (System.currentTimeMillis() - t0)
                delay(if (left > 0) left else 1)
            }
        }
    }

    /**
     * The encoder can be re-prepared with a new size (9:16 <-> 16:9) while this source keeps running
     * on the same SurfaceTexture. Without resizing its buffer we would paint a portrait-sized canvas
     * that GL then stretches to the new shape.
     */
    private fun resizeIfNeeded() {
        val t = texture ?: return
        if (width > 0 && height > 0 && (width != bufW || height != bufH)) {
            t.setDefaultBufferSize(width, height)
            bufW = width
            bufH = height
        }
    }

    private fun drawOnce() {
        resizeIfNeeded()
        val s = surface ?: return
        val canvas: Canvas = try {
            s.lockHardwareCanvas()
        } catch (_: Exception) {
            try { s.lockCanvas(null) } catch (_: Exception) { return }
        }
        try {
            val cw = canvas.width.toFloat()
            val ch = canvas.height.toFloat()
            canvas.drawColor(Color.BLACK)
            val bmp = frame
            if (bmp == null || bmp.isRecycled) return  // black until the glasses send a frame
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            val frameIsPortrait = bh >= bw
            val canvasIsPortrait = ch >= cw
            if (frameIsPortrait == canvasIsPortrait) {
                // Same orientation: fill the frame (center crop).
                canvas.drawBitmap(bmp, null, cover(bw, bh, cw, ch), paint)
            } else {
                // Portrait glasses into a 16:9 stream: soft blurred backdrop + the frame centered.
                canvas.drawBitmap(blurred(bmp), null, cover(bw, bh, cw, ch), paint)
                canvas.drawRect(0f, 0f, cw, ch, dimPaint)
                canvas.drawBitmap(bmp, null, fit(bw, bh, cw, ch), paint)
            }
        } finally {
            try { s.unlockCanvasAndPost(canvas) } catch (_: Exception) { }
        }
    }

    /** Cheap blur: shrink a lot, then let bilinear filtering stretch it back. */
    private fun blurred(bmp: Bitmap): Bitmap {
        if (blurFrom !== bmp || blurSrc == null) {
            blurSrc = Bitmap.createScaledBitmap(bmp, 18, (18f * bmp.height / bmp.width).toInt().coerceAtLeast(1), true)
            blurFrom = bmp
        }
        return blurSrc!!
    }

    private fun cover(bw: Float, bh: Float, cw: Float, ch: Float): RectF {
        val s = maxOf(cw / bw, ch / bh)
        val w = bw * s
        val h = bh * s
        return RectF((cw - w) / 2, (ch - h) / 2, (cw + w) / 2, (ch + h) / 2)
    }

    private fun fit(bw: Float, bh: Float, cw: Float, ch: Float): RectF {
        val s = minOf(cw / bw, ch / bh)
        val w = bw * s
        val h = bh * s
        return RectF((cw - w) / 2, (ch - h) / 2, (cw + w) / 2, (ch + h) / 2)
    }

    override fun stop() {
        job?.cancel()
        job = null
        surface?.release()
        surface = null
        texture = null
        bufW = 0
        bufH = 0
    }

    override fun release() {
        stop()
    }

    override fun isRunning(): Boolean = job?.isActive == true
}
