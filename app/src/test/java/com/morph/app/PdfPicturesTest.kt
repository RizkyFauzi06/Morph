package com.morph.app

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
}
