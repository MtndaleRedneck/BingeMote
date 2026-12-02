package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Pixel check of the real status-bar glyph files (res/drawable-*dpi/ic_stat_bingemote.png). A past glyph shipped
 * too small and too far right; this fails for either. Per density it measures the opaque bounding box and requires:
 * the glyph fills at least 90% of the 24dp icon width, stays inside the canvas with at least 1px of margin, and its
 * center is within 1px of the canvas center, horizontally and vertically.
 */
class NotificationGlyphBoundsTest {
    private val sizes = mapOf("mdpi" to 24, "hdpi" to 36, "xhdpi" to 48, "xxhdpi" to 72, "xxxhdpi" to 96)

    /** Alpha channel of an 8-bit RGBA non-interlaced PNG (javax.imageio is not on the Android unit-test classpath). */
    private class Alpha(val w: Int, val h: Int, val a: IntArray)

    private fun readAlpha(f: File): Alpha {
        val b = f.readBytes()
        var pos = 8
        var w = 0; var h = 0
        val idat = ByteArrayOutputStream()
        while (pos < b.size) {
            val len = ((b[pos].toInt() and 255) shl 24) or ((b[pos + 1].toInt() and 255) shl 16) or ((b[pos + 2].toInt() and 255) shl 8) or (b[pos + 3].toInt() and 255)
            val type = String(b, pos + 4, 4, Charsets.US_ASCII)
            val d = pos + 8
            if (type == "IHDR") {
                w = ((b[d].toInt() and 255) shl 24) or ((b[d + 1].toInt() and 255) shl 16) or ((b[d + 2].toInt() and 255) shl 8) or (b[d + 3].toInt() and 255)
                h = ((b[d + 4].toInt() and 255) shl 24) or ((b[d + 5].toInt() and 255) shl 16) or ((b[d + 6].toInt() and 255) shl 8) or (b[d + 7].toInt() and 255)
                assertEquals("${f.name} bit depth", 8, b[d + 8].toInt())
                assertEquals("${f.name} color type RGBA", 6, b[d + 9].toInt())
                assertEquals("${f.name} not interlaced", 0, b[d + 12].toInt())
            } else if (type == "IDAT") idat.write(b, d, len)
            pos = d + len + 4
        }
        val inf = Inflater(); inf.setInput(idat.toByteArray())
        val stride = w * 4
        val raw = ByteArray((stride + 1) * h)
        var got = 0
        while (got < raw.size && !inf.finished()) got += inf.inflate(raw, got, raw.size - got)
        assertEquals("${f.name} inflated size", raw.size, got)
        val px = IntArray(stride * h)
        for (y in 0 until h) {
            val ft = raw[y * (stride + 1)].toInt()
            for (i in 0 until stride) {
                val x = raw[y * (stride + 1) + 1 + i].toInt() and 255
                val left = if (i >= 4) px[y * stride + i - 4] else 0
                val up = if (y > 0) px[(y - 1) * stride + i] else 0
                val ul = if (y > 0 && i >= 4) px[(y - 1) * stride + i - 4] else 0
                val v = when (ft) {
                    0 -> x
                    1 -> x + left
                    2 -> x + up
                    3 -> x + (left + up) / 2
                    else -> { val pp = left + up - ul; val pa = Math.abs(pp - left); val pb = Math.abs(pp - up); val pc = Math.abs(pp - ul)
                        x + (if (pa <= pb && pa <= pc) left else if (pb <= pc) up else ul) }
                }
                px[y * stride + i] = v and 255
            }
        }
        return Alpha(w, h, IntArray(w * h) { px[(it / w) * stride + (it % w) * 4 + 3] })
    }

    private fun resDir(): File = listOf("src/main/res", "app/src/main/res").map { File(it) }.first { it.isDirectory }

    @Test fun glyphIsLargeCenteredAndInsideTheIconSpaceAtEveryDensity() {
        for ((d, size) in sizes) {
            val img = readAlpha(File(resDir(), "drawable-$d/ic_stat_bingemote.png"))
            assertEquals("$d width", size, img.w); assertEquals("$d height", size, img.h)
            var minX = size; var minY = size; var maxX = -1; var maxY = -1
            for (y in 0 until size) for (x in 0 until size) {
                if (img.a[y * size + x] >= 32) { if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y }
            }
            assertTrue("$d: no opaque pixels", maxX >= 0)
            val w = maxX - minX + 1; val h = maxY - minY + 1
            assertTrue("$d: glyph too small, width $w of $size", w >= size * 0.90)
            assertTrue("$d: glyph clipped or touching the left/top edge ($minX,$minY)", minX >= 1 && minY >= 1)
            assertTrue("$d: glyph clipped or touching the right/bottom edge ($maxX,$maxY)", maxX <= size - 2 && maxY <= size - 2)
            val dx = Math.abs((minX + maxX + 1) / 2.0 - size / 2.0); val dy = Math.abs((minY + maxY + 1) / 2.0 - size / 2.0)
            assertTrue("$d: glyph off-center horizontally by $dx px", dx <= 1.0)
            assertTrue("$d: glyph off-center vertically by $dy px", dy <= 1.0)
        }
    }
}
