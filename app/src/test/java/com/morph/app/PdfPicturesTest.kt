package com.morph.app

import com.morph.app.core.DocBlock
import com.morph.app.core.DocRenderer
import com.morph.app.core.PdfLayout
import com.morph.app.core.PdfPictures
import com.morph.app.core.Pdfium
import org.junit.Assert.*
import org.junit.Test

/** PBI 6.8: pure-JVM selection rules for pictures extracted from PDF pages. */
class PdfPicturesTest {

    private class Obj(
        val kind: Int,
        val l: Float,
        val b: Float,
        val r: Float,
        val t: Float,
        val pxW: Int = 200,
        val pxH: Int = 200,
        val hash: Long = 1001L
    )

    private fun objects(
        vararg objs: Obj,
        pageL: Float = 0f,
        pageB: Float = 0f,
        pageR: Float = 600f,
        pageT: Float = 800f,
        rotation: Int = 0
    ): DoubleArray {
        val out = ArrayList<Double>(5 + objs.size * 8)
        out += pageL.toDouble()
        out += pageB.toDouble()
        out += pageR.toDouble()
        out += pageT.toDouble()
        out += rotation.toDouble()
        for (o in objs) {
            out += o.kind.toDouble()
            out += o.l.toDouble()
            out += o.b.toDouble()
            out += o.r.toDouble()
            out += o.t.toDouble()
            out += o.pxW.toDouble()
            out += o.pxH.toDouble()
            out += o.hash.toDouble()
        }
        return out.toDoubleArray()
    }

    @Test
    fun smallDecorationIsDropped() {
        val pics = PdfPictures.select(
            0,
            objects(
                Obj(Pdfium.IMAGE_PNG, 50f, 500f, 250f, 650f, pxW = 200, pxH = 150, hash = 0x1aL),
                Obj(Pdfium.IMAGE_PNG, 50f, 400f, 70f, 420f, pxW = 100, pxH = 100, hash = 0x2bL),
                Obj(Pdfium.IMAGE_PNG, 100f, 400f, 200f, 500f, pxW = 10, pxH = 10, hash = 0x3cL)
            ),
            textChars = 200
        )
        assertEquals(1, pics.size)
        assertEquals(0x1aL, pics[0].hash)
        assertEquals("images/1a.png", pics[0].href)
        assertEquals(0, pics[0].image)
    }

    @Test
    fun stripsBecomeOnePicture() {
        val pics = PdfPictures.select(
            0,
            objects(
                Obj(Pdfium.IMAGE_COPY, 50f, 600f, 350f, 620f, pxW = 300, pxH = 20, hash = 11L),
                Obj(Pdfium.IMAGE_COPY, 50.5f, 580f, 349.5f, 600f, pxW = 300, pxH = 20, hash = 22L),
                Obj(Pdfium.IMAGE_COPY, 50f, 559.5f, 350f, 580f, pxW = 300, pxH = 20, hash = 33L)
            ),
            textChars = 200
        )
        assertEquals(1, pics.size)
        val p = pics[0]
        assertEquals(-1, p.image)
        assertEquals(Pdfium.IMAGE_JPEG, p.kind)
        assertEquals(60, p.pxHeight)
        assertEquals(300, p.pxWidth)
        assertEquals(50f, p.box.left, 0.01f)
        assertEquals(559.5f, p.box.bottom, 0.01f)
        assertEquals(350f, p.box.right, 0.01f)
        assertEquals(620f, p.box.top, 0.01f)
        assertTrue(p.hash !in listOf(11L, 22L, 33L))
        assertTrue(p.href.startsWith("images/") && p.href.endsWith(".jpg"))
    }

    @Test
    fun backgroundBehindTextIsDropped() {
        val raw = objects(Obj(Pdfium.IMAGE_JPEG, 0f, 0f, 600f, 800f, pxW = 1200, pxH = 1600, hash = 77L))
        assertEquals(0, PdfPictures.select(0, raw, textChars = 500).size)
        val kept = PdfPictures.select(0, raw, textChars = 10)
        assertEquals(1, kept.size)
        assertEquals("images/4d.jpg", kept[0].href)
    }

    @Test
    fun pictureOutsideThePageIsDropped() {
        val pics = PdfPictures.select(
            0,
            objects(
                Obj(Pdfium.IMAGE_COPY, 610f, 100f, 700f, 300f, pxW = 100, pxH = 200, hash = 1L),
                Obj(Pdfium.IMAGE_COPY, -50f, 100f, 150f, 300f, pxW = 200, pxH = 200, hash = 2L)
            ),
            textChars = 100
        )
        assertEquals(1, pics.size)
        assertEquals(2L, pics[0].hash)
        assertEquals(1, pics[0].image)
        assertEquals(0f, pics[0].box.left, 0.01f)
        assertEquals(150f, pics[0].box.right, 0.01f)
    }

    private fun appendTextLine(out: MutableList<Float>, text: String, x: Float, yTop: Float, size: Float = 10f) {
        val w = size * 0.5f
        (text + "\n").forEachIndexed { idx, c ->
            out += c.code.toFloat()
            out += x + idx * w
            out += yTop - size
            out += x + (idx + 1) * w
            out += yTop
            out += size
            out += 0f
        }
    }

    private fun chartObjects(): DoubleArray = objects(
        Obj(Pdfium.RULE, 100f, 300f, 100f, 450f, 0, 0, 0L), // Y axis
        Obj(Pdfium.RULE, 100f, 300f, 300f, 300f, 0, 0, 0L), // X axis
        Obj(Pdfium.DRAWING, 120f, 300f, 150f, 360f, 0, 0, 0L),
        Obj(Pdfium.DRAWING, 165f, 300f, 195f, 410f, 0, 0, 0L),
        Obj(Pdfium.DRAWING, 210f, 300f, 240f, 390f, 0, 0, 0L),
        Obj(Pdfium.DRAWING, 255f, 300f, 285f, 430f, 0, 0, 0L)
    )

    @Test
    fun chartWithLabelsIsOnePicture() {
        val objs = chartObjects()
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            appendTextLine(this, "Penjualan tahun ini.", 50f, 520f)
            appendTextLine(this, "100", 72f, 450f)
            appendTextLine(this, "50", 78f, 380f)
            appendTextLine(this, "0", 84f, 310f)
            appendTextLine(this, "Jan", 125f, 294f)
            appendTextLine(this, "Feb", 170f, 294f)
            appendTextLine(this, "Mar", 215f, 294f)
            appendTextLine(this, "Paragraf sesudah grafik.", 50f, 220f)
        }.toFloatArray()

        val pics = PdfPictures.drawings(0, objs, chars, emptyList())
        assertEquals(1, pics.size)
        val pic = pics[0]
        assertEquals(Pdfium.IMAGE_PNG, pic.kind)
        assertEquals(-1, pic.image)
        assertTrue(pic.box.left <= 75f)
        assertTrue(pic.box.bottom <= 286f)
        assertTrue(pic.box.right >= 285f)
        assertTrue(pic.box.top >= 450f)

        val book = PdfLayout().apply { addPage(chars, pics) }.build()
        val bodyText = book.blocks.filterIsInstance<DocBlock.Paragraph>()
            .joinToString("\n") { DocRenderer.plainInline(it.content) }
        assertTrue("Penjualan tahun ini." in bodyText)
        assertTrue("Paragraf sesudah grafik." in bodyText)
        assertFalse("Jan" in bodyText)
        assertFalse("Feb" in bodyText)
        assertFalse("100" in bodyText)
    }

    @Test
    fun captionStaysText() {
        val objs = chartObjects()
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            appendTextLine(this, "Jan", 125f, 294f)
            appendTextLine(this, "Gambar 1. Grafik Penjualan", 110f, 276f)
            appendTextLine(this, "Figure 2: Summary", 110f, 260f)
        }.toFloatArray()

        val pics = PdfPictures.drawings(0, objs, chars, emptyList())
        assertEquals(1, pics.size)
        assertTrue(pics[0].box.bottom > 276f)
        val book = PdfLayout().apply { addPage(chars, pics) }.build()
        val plain = DocRenderer.plainText(book, "")
        assertTrue(plain, "Gambar 1. Grafik Penjualan" in plain)
        assertTrue(plain, "Figure 2: Summary" in plain)
        assertFalse(plain, "Jan" in plain)
    }

    @Test
    fun roundedTextBoxStaysText() {
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            repeat(10) { r ->
                appendTextLine(this, "Ini isi kotak teks panjang baris $r.", 80f, 600f - r * 14f)
            }
        }.toFloatArray()
        assertTrue(PdfPictures.drawings(0, objects(Obj(Pdfium.DRAWING, 60f, 440f, 420f, 620f, 0, 0, 0L)), chars, emptyList()).isEmpty())

        val manyChars = ArrayList<Float>().apply {
            add(600f); add(800f)
            repeat(15) { r ->
                appendTextLine(this, "Teks panjang di dalam kotak dekorasi nomor $r.", 80f, 600f - r * 14f)
            }
        }.toFloatArray()
        val fourBoxes = objects(
            Obj(Pdfium.DRAWING, 60f, 380f, 440f, 620f, 0, 0, 0L),
            Obj(Pdfium.DRAWING, 64f, 384f, 436f, 616f, 0, 0, 0L),
            Obj(Pdfium.DRAWING, 68f, 388f, 432f, 612f, 0, 0, 0L),
            Obj(Pdfium.DRAWING, 72f, 392f, 428f, 608f, 0, 0, 0L)
        )
        assertTrue(PdfPictures.drawings(0, fourBoxes, manyChars, emptyList()).isEmpty())
    }

    @Test
    fun pageFrameIsNotADiagram() {
        val frameRules = objects(
            Obj(Pdfium.RULE, 20f, 20f, 580f, 20f, 0, 0, 0L),
            Obj(Pdfium.RULE, 20f, 780f, 580f, 780f, 0, 0, 0L),
            Obj(Pdfium.RULE, 20f, 20f, 20f, 780f, 0, 0, 0L),
            Obj(Pdfium.RULE, 580f, 20f, 580f, 780f, 0, 0, 0L)
        )
        assertTrue(PdfPictures.drawings(0, frameRules, floatArrayOf(600f, 800f), emptyList()).isEmpty())

        val bigDrawings = objects(
            Obj(Pdfium.DRAWING, 5f, 5f, 595f, 795f, 0, 0, 0L),
            Obj(Pdfium.DRAWING, 10f, 10f, 590f, 790f, 0, 0, 0L),
            Obj(Pdfium.DRAWING, 15f, 15f, 585f, 785f, 0, 0, 0L)
        )
        assertTrue(PdfPictures.drawings(0, bigDrawings, floatArrayOf(600f, 800f), emptyList()).isEmpty())
    }

    @Test
    fun twentyThousandPathsAreFast() {
        val objs = ArrayList<Obj>(20_000)
        for (i in 0 until 20_000) {
            val col = i % 100
            val row = i / 100
            val x = 20f + col * 5.5f
            val y = 20f + row * 3.8f
            objs += Obj(Pdfium.DRAWING, x, y, x + 4f, y + 3f, 0, 0, 0L)
        }
        val raw = objects(*objs.toTypedArray())
        val chars = floatArrayOf(600f, 800f)
        // Warm up once, then measure
        PdfPictures.drawings(0, raw, chars, emptyList())
        val t0 = System.nanoTime()
        val result = PdfPictures.drawings(0, raw, chars, emptyList())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("20k paths took ${elapsedMs} ms (limit < 200 ms)", elapsedMs < 200L)
        assertTrue(result.isNotEmpty())
    }
}
