package uz.waree.glasscast

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * Converts the I420 (YUV 4:2:0 planar) frames the DAT SDK delivers into ARGB bitmaps.
 * Keeps a small ring of bitmaps so the renderer never draws a bitmap that is being written.
 */
class I420Converter {
    private var bytes = ByteArray(0)
    private var argb = IntArray(0)
    private var ring = arrayOfNulls<Bitmap>(3)
    private var ringW = 0
    private var ringH = 0
    private var idx = 0

    fun convert(buffer: ByteBuffer, w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val ySize = w * h
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val cSize = cw * ch
        val need = ySize + 2 * cSize
        val src = buffer.duplicate()
        src.rewind()
        if (src.remaining() < need) return null
        if (bytes.size < need) bytes = ByteArray(need)
        src.get(bytes, 0, need)
        if (argb.size < ySize) argb = IntArray(ySize)

        val uOff = ySize
        val vOff = ySize + cSize
        var o = 0
        for (j in 0 until h) {
            val yRow = j * w
            val cRow = (j shr 1) * cw
            for (i in 0 until w) {
                var y = (bytes[yRow + i].toInt() and 0xff) - 16
                if (y < 0) y = 0
                val ci = cRow + (i shr 1)
                val u = (bytes[uOff + ci].toInt() and 0xff) - 128
                val v = (bytes[vOff + ci].toInt() and 0xff) - 128
                val y1192 = 1192 * y
                var r = y1192 + 1634 * v
                var g = y1192 - 833 * v - 400 * u
                var b = y1192 + 2066 * u
                if (r < 0) r = 0 else if (r > 262143) r = 262143
                if (g < 0) g = 0 else if (g > 262143) g = 262143
                if (b < 0) b = 0 else if (b > 262143) b = 262143
                argb[o++] = -0x1000000 or ((r shl 6) and 0xff0000) or ((g shr 2) and 0xff00) or ((b shr 10) and 0xff)
            }
        }

        if (ringW != w || ringH != h) {
            ring = Array(3) { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
            ringW = w
            ringH = h
        }
        idx = (idx + 1) % ring.size
        val bmp = ring[idx]!!
        bmp.setPixels(argb, 0, w, 0, 0, w, h)
        return bmp
    }
}
