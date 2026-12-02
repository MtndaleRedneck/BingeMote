package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * Pixel check of the real status-bar glyph files (res/drawable-*dpi/ic_stat_bingemote.png). A past glyph shipped
 * too small and too far right; this fails for either. Per density it measures the opaque bounding box and requires:
 * the glyph fills at least 90% of the 24dp icon width, stays inside the canvas with at least 1px of margin, and its
 * center is within 1px of the canvas center, horizontally and vertically.
 */
class NotificationGlyphBoundsTest {
    private val sizes = mapOf("mdpi" to 24, "hdpi" to 36, "xhdpi" to 48, "xxhdpi" to 72, "xxxhdpi" to 96)

    private fun resDir(): File = listOf("src/main/res", "app/src/main/res").map { File(it) }.first { it.isDirectory }

    @Test fun glyphIsLargeCenteredAndInsideTheIconSpaceAtEveryDensity() {
        for ((d, size) in sizes) {
            val img = ImageIO.read(File(resDir(), "drawable-$d/ic_stat_bingemote.png"))
            assertEquals("$d width", size, img.width); assertEquals("$d height", size, img.height)
            var minX = size; var minY = size; var maxX = -1; var maxY = -1
            for (y in 0 until size) for (x in 0 until size) {
                if ((img.getRGB(x, y) ushr 24) >= 32) { if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y }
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
