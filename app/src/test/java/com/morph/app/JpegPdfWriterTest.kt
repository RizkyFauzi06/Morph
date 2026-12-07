package com.morph.app

import com.morph.app.core.JpegPdfWriter
import com.morph.app.core.JpegInfo
import com.morph.app.core.orientationMatrix
import com.morph.app.core.readJpegInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Test

class JpegPdfWriterTest {

    private fun jpeg(w: Int, h: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "jpg", bos)
        return bos.toByteArray()
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** SOI + SOFn segment with the given fields. */
    private fun sof(marker: Int, precision: Int = 8, h: Int = 30, w: Int = 40, comps: Int = 3) =
        b(0xFF, 0xD8, 0xFF, marker, 0, 8 + comps * 3, precision, h shr 8, h and 255, w shr 8, w and 255, comps) + ByteArray(comps * 3)

    private fun info(bytes: ByteArray) = readJpegInfo(ByteArrayInputStream(bytes))

    @Test fun readsRealJpeg() {
        assertEquals(JpegInfo(40, 30, 3), info(jpeg(40, 30)))
    }

    @Test fun readsProgressiveAndGray() {
        assertEquals(JpegInfo(40, 30, 3), info(sof(0xC2)))
        assertEquals(JpegInfo(40, 30, 1), info(sof(0xC0, comps = 1)))
    }

    @Test fun rejectsUnsupportedJpegs() {
        assertNull(info(sof(0xC0, comps = 4)))
        assertNull(info(sof(0xC9)))
        assertNull(info(sof(0xC3)))
        assertNull(info(sof(0xC0, precision = 12)))
        assertNull(info(b(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A)))
        assertNull(info(b(0xFF, 0xD8, 0xFF, 0xE0, 0, 20, 1, 2))) // truncated inside a segment
        assertNull(info(b(0xFF, 0xD8, 0xFF, 0xDA, 0, 2)))
    }

    @Test fun skipsNonSofC4AndGivesUpOnHugeHeaders() {
        val dht = b(0xFF, 0xD8, 0xFF, 0xC4, 0, 4, 9, 9)
        assertEquals(JpegInfo(40, 30, 3), info(dht + sof(0xC0).copyOfRange(2, 20)))
        // SOI then repeated APP1 segments of 65535 bytes (5 MB, no SOF)
        val seg = b(0xFF, 0xE1, 0xFF, 0xFF) + ByteArray(65533)
        val big = ByteArrayOutputStream().apply { write(b(0xFF, 0xD8)); repeat(80) { write(seg) } }.toByteArray()
        assertNull(info(big))
    }

    /** Stored corner (col, row) -> display position in a W x H page, via the matrix. */
    private fun map(m: FloatArray, col: Int, row: Int): Pair<Float, Float> {
        val u = col.toFloat(); val v = 1f - row
        return (m[0] * u + m[2] * v + m[4]) to (m[1] * u + m[3] * v + m[5])
    }

    @Test fun orientationMatrixFollowsExifDefinitions() {
        val w = 200f; val h = 100f
        // orientation -> (where row 0 lands, where column 0 lands)
        val expected = mapOf(
            1 to ("top" to "left"), 2 to ("top" to "right"), 3 to ("bottom" to "right"), 4 to ("bottom" to "left"),
            5 to ("left" to "top"), 6 to ("right" to "top"), 7 to ("right" to "bottom"), 8 to ("left" to "bottom")
        )
        for ((o, e) in expected) {
            val swap = o >= 5
            val pw = if (swap) h else w; val ph = if (swap) w else h
            val m = orientationMatrix(o, pw, ph)
            // Row 0 edge = both stored row-0 corners (col 0 and 1); column 0 edge = row 0 and row 1 at col 0
            fun side(points: List<Pair<Float, Float>>): String {
                val xs = points.map { it.first }; val ys = points.map { it.second }
                return when {
                    xs.all { it == 0f } -> "left"
                    xs.all { it == pw } -> "right"
                    ys.all { it == 0f } -> "bottom"
                    ys.all { it == ph } -> "top"
                    else -> "?"
                }
            }
            assertEquals("row0 of $o", e.first, side(listOf(map(m, 0, 0), map(m, 1, 0))))
            assertEquals("col0 of $o", e.second, side(listOf(map(m, 0, 0), map(m, 0, 1))))
        }
        assertEquals(orientationMatrix(1, w, h).toList(), orientationMatrix(99, w, h).toList())
    }

    private fun pdfOf(orientation: Int, w: Int, h: Int, xrefStreamAfter: Long = Long.MAX_VALUE): String {
        val bos = ByteArrayOutputStream()
        JpegPdfWriter(bos, xrefStreamAfter).use { wr ->
            val data = jpeg(w, h)
            wr.addJpegPage(ByteArrayInputStream(data), readJpegInfo(ByteArrayInputStream(data))!!, orientation)
            wr.addJpegPage(ByteArrayInputStream(data), readJpegInfo(ByteArrayInputStream(data))!!, 1)
        }
        return bos.toByteArray().toString(Charsets.ISO_8859_1)
    }

    @Test fun streamedPageHasValidOffsetsAndLengths() {
        val pdf = pdfOf(6, 40, 30)
        val entries = Regex("(\\d{10}) 00000 n").findAll(pdf).map { it.groupValues[1].toInt() }.toList()
        entries.forEachIndexed { i, off -> assertTrue(pdf.startsWith("${i + 1} 0 obj", off)) }
        val lens = Regex("/Length (\\d+) 0 R").findAll(pdf).map { it.groupValues[1] to it.range.last }.toList()
        assertEquals(2, lens.size)
        for ((id, at) in lens) {
            val start = pdf.indexOf("stream\n", at) + 7
            val end = pdf.indexOf("\nendstream", start)
            val declared = Regex("\n$id 0 obj\n(\\d+)\nendobj").find(pdf)!!.groupValues[1].toInt()
            assertEquals(end - start, declared)
        }
        assertTrue(pdf.contains("/MediaBox [0 0 30.00 40.00]"))
        assertTrue(pdf.contains("/MediaBox [0 0 40.00 30.00]"))
    }

    @Test fun hugePagesAreScaledToLongestEdge8192() {
        val pdf = pdfOf(1, 20000, 1000)
        assertTrue(pdf.contains("/MediaBox [0 0 8192.00 409.60]"))
        assertTrue(pdf.contains("/Width 20000 /Height 1000"))
    }

    @Test fun xrefStreamModeIsSelfConsistent() {
        val bytes = ByteArrayOutputStream().also { bos ->
            JpegPdfWriter(bos, 0L).use { wr ->
                val data = jpeg(40, 30)
                wr.addJpegPage(ByteArrayInputStream(data), readJpegInfo(ByteArrayInputStream(data))!!, 1)
            }
        }.toByteArray()
        val pdf = bytes.toString(Charsets.ISO_8859_1)
        assertTrue(pdf.contains("/Type /XRef") && pdf.contains("/W [1 8 2]") && pdf.contains("/Version /1.5"))
        assertTrue(!pdf.contains("\nxref\n") && !pdf.contains("trailer"))
        val sx = Regex("startxref\n(\\d+)").find(pdf)!!.groupValues[1].toInt()
        val xid = Regex("^(\\d+) 0 obj\n<< /Type /XRef /Size (\\d+)").find(pdf.substring(sx))!!
        val size = xid.groupValues[2].toInt()
        val dataStart = pdf.indexOf("stream\n", sx) + 7
        for (id in 0 until size) {
            val p = dataStart + id * 11
            val type = bytes[p].toInt()
            if (id == 0) { assertEquals(0, type); continue }
            assertEquals(1, type)
            var off = 0L
            for (k in 1..8) off = (off shl 8) or (bytes[p + k].toLong() and 0xFF)
            assertTrue("object $id", pdf.startsWith("$id 0 obj", off.toInt()))
        }
        assertEquals(xid.groupValues[1].toInt(), size - 1)
    }
}
