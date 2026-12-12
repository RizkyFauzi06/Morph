package com.morph.app

import com.morph.app.core.*
import org.junit.Assert.*
import org.junit.Test

/** PBI 6.6: the layout heuristics behind PDF -> EPUB/TXT, on synthetic pages (no PDFium needed). */
class PdfLayoutTest {

    /** One text line. Without [y] it sits below the previous line (plus [gap]); [x] is the left edge. */
    private class L(
        val text: String, val size: Float = 11f, val bold: Boolean = false, val x: Float = 50f,
        val gap: Float = 0f, val y: Float? = null, val boldRange: IntRange? = null
    )

    /** A 600 x 800 page as PdfLayout gets it from PDFium: chars of 0.5 x size width, '\n' after each line. */
    private fun page(vararg lines: L): FloatArray {
        val out = ArrayList<Float>()
        out += 600f; out += 800f
        var top = 720f
        for (l in lines) {
            val yTop = l.y ?: run { top -= l.gap; top }
            if (l.y == null) top -= l.size * 1.3f
            val w = l.size * 0.5f
            (l.text + "\n").forEachIndexed { i, c ->
                val bold = if (l.boldRange != null) i in l.boldRange else l.bold
                out += c.code.toFloat(); out += l.x + i * w; out += yTop - l.size; out += l.x + (i + 1) * w
                out += yTop; out += l.size; out += if (bold) 1f else 0f
            }
        }
        return out.toFloatArray()
    }

    private fun layout(vararg pages: FloatArray): DocBook {
        val l = PdfLayout()
        pages.forEach { l.addPage(it) }
        return l.build()
    }

    private fun text(b: DocBlock): String = when (b) {
        is DocBlock.Heading -> DocRenderer.plainInline(b.content)
        is DocBlock.Paragraph -> DocRenderer.plainInline(b.content)
        is DocBlock.ListItem -> DocRenderer.plainInline(b.content)
        else -> ""
    }

    private fun texts(book: DocBook) = book.blocks.map { text(it) }

    @Test
    fun runningHeadsAndPageNumbersAreDropped() {
        val pages = (1..4).map { n ->
            page(
                L("Buku Uji", y = 780f),
                L("Isi halaman nomor $n baris pertama"), L("isi halaman nomor $n baris kedua."),
                L(if (n == 3) "Halaman 3 dari 9" else "$n", y = 30f)
            )
        }.toTypedArray()
        val book = layout(*pages)
        val all = texts(book).joinToString("\n")
        assertFalse(all, "Buku Uji" in all)
        assertFalse(all, "Halaman" in all)
        assertFalse(all, Regex("(^|\\n)\\d+(\\n|$)").containsMatchIn(all))
        assertEquals(4, book.blocks.size)
        assertEquals("Isi halaman nomor 2 baris pertama isi halaman nomor 2 baris kedua.", texts(book)[1])
    }

    @Test
    fun aRepeatedLineInTheBodyStays() {
        val p = page(L("Isi satu."), L("Isi dua."), L("Buku Uji"))
        assertTrue("Buku Uji" in texts(layout(p, p, p, p)).joinToString())
    }

    @Test
    fun twoHeadingSizesBecomeLevelsOneAndTwo() {
        val book = layout(page(
            L("Judul Besar", 24f), L("Isi pertama baris satu"), L("isi pertama baris dua."),
            L("Sub Judul", 16f, gap = 6f), L("Isi kedua baris satu"), L("isi kedua baris dua."),
            L("Isi ketiga baris satu", gap = 10f), L("isi ketiga baris dua.")
        ))
        val headings = book.blocks.filterIsInstance<DocBlock.Heading>()
        assertEquals(listOf(1, 2), headings.map { it.level })
        assertEquals(listOf("Judul Besar", "Sub Judul"), headings.map { text(it) })
        assertEquals(5, book.blocks.size)
    }

    @Test
    fun consecutiveHeadingLinesOfOneSizeMerge() {
        val book = layout(page(L("Bab 1", 24f), L("Pengantar Umum", 24f), L("Isi baris satu"), L("isi baris dua."), L("Isi baris tiga.", gap = 10f)))
        val headings = book.blocks.filterIsInstance<DocBlock.Heading>()
        assertEquals(1, headings.size)
        assertEquals("Bab 1 Pengantar Umum", text(headings[0]))
        assertEquals(1, headings[0].level)
    }

    @Test
    fun paragraphsSplitOnAGapAndOnAnIndent() {
        val book = layout(page(
            L("Paragraf satu baris satu"), L("paragraf satu baris dua."),
            L("Paragraf dua baris satu", gap = 10f), L("paragraf dua baris dua"),
            L("Paragraf tiga baris satu", x = 70f), L("paragraf tiga baris dua.", x = 50f)
        ))
        assertEquals(
            listOf(
                "Paragraf satu baris satu paragraf satu baris dua.",
                "Paragraf dua baris satu paragraf dua baris dua",
                "Paragraf tiga baris satu paragraf tiga baris dua."
            ),
            texts(book)
        )
    }

    @Test
    fun aHyphenatedWordIsJoined() {
        val book = layout(page(
            L("Hari kemerdekaan dirayakan dengan upacara bendera kemer-"), L("dekaan yang meriah di seluruh negeri."),
            L("Baris penutup.", gap = 10f)
        ))
        assertEquals("Hari kemerdekaan dirayakan dengan upacara bendera kemerdekaan yang meriah di seluruh negeri.", texts(book)[0])
    }

    @Test
    fun aParagraphContinuesOverThePageBreakOnlyWhenItLooksUnfinished() {
        val a = page(L("Awal paragraf"), L("yang belum selesai dan"))
        val joined = layout(a, page(L("berlanjut di halaman berikutnya."), L("Paragraf lain.", gap = 10f)))
        assertEquals(listOf("Awal paragraf yang belum selesai dan berlanjut di halaman berikutnya.", "Paragraf lain."), texts(joined))

        val ended = layout(page(L("Awal paragraf"), L("yang sudah selesai.")), page(L("berlanjut di halaman berikutnya."), L("Paragraf lain.", gap = 10f)))
        assertEquals(3, ended.blocks.size)
        val capital = layout(a, page(L("Berlanjut di halaman berikutnya."), L("Paragraf lain.", gap = 10f)))
        assertEquals(3, capital.blocks.size)
    }

    @Test
    fun bulletsAndNumbersBecomeListItems() {
        val book = layout(page(
            L("Daftar berikut:"), L("• Satu butir"), L("• Butir panjang"), L("lanjutan butir itu", x = 62f),
            L("1. Pertama", gap = 10f), L("2) Kedua"), L("a) Huruf")
        ))
        val items = book.blocks.filterIsInstance<DocBlock.ListItem>()
        assertEquals(listOf("Satu butir", "Butir panjang lanjutan butir itu", "Pertama", "Kedua", "Huruf"), items.map { text(it) })
        assertEquals(listOf(false, false, true, true, true), items.map { it.ordered })
        assertTrue(items.all { it.level == 0 })
        assertEquals("Daftar berikut:", texts(book)[0])
    }

    @Test
    fun aStandaloneBoldLineIsAHeading() {
        val book = layout(page(
            L("Isi satu baris satu"), L("isi satu baris dua."),
            L("Latar Belakang", bold = true, gap = 10f),
            L("Isi dua baris satu"), L("isi dua baris dua.")
        ))
        val heading = book.blocks.filterIsInstance<DocBlock.Heading>().single()
        assertEquals("Latar Belakang", text(heading))
        assertEquals(1, heading.level)
        assertEquals(3, book.blocks.size)
    }

    @Test
    fun aBoldPhraseInsideABodyLineIsNotAHeading() {
        val line = "Ini kata penting dalam kalimat"
        val book = layout(page(L(line, boldRange = 4..15), L("dan lanjutannya di sini.")))
        assertTrue(book.blocks.none { it is DocBlock.Heading })
        val runs = (book.blocks.single() as DocBlock.Paragraph).content.filterIsInstance<DocInline.Text>()
        assertEquals("kata penting", runs.single { it.style == DocStyle.BOLD }.text)
    }

    @Test
    fun noTextMeansAnEmptyBook() {
        assertTrue(layout().blocks.isEmpty())
        assertTrue(layout(page(), page(L("   "), L("7", y = 30f))).blocks.isEmpty())
    }

    @Test
    fun pdfOffersEpubAndTxtAndRoutesThemToTheDocumentConverter() {
        assertEquals(listOf("pdf", "jpg", "png", "epub", "txt"), ConversionCapabilityManager.getTargetFormats("buku.pdf"))
        assertEquals(MorphEngine.Route.DOCUMENT, MorphEngine.routeFor("pdf", "epub"))
        assertEquals(MorphEngine.Route.DOCUMENT, MorphEngine.routeFor("pdf", "txt"))
        assertEquals(MorphEngine.Route.PDF_TO_IMAGES, MorphEngine.routeFor("pdf", "jpg"))
        assertEquals(MorphEngine.Route.PDF_COMPRESS, MorphEngine.routeFor("pdf", "pdf"))
    }

    @Test
    fun chapterRunningHeadsAreDroppedEvenWhenEachIsOnFewPages() {
        val names = listOf("Awal", "Tengah", "Lanjut", "Akhir", "Penutup")
        val pages = (0 until 20).map { n ->
            page(L(names[n / 4], y = 780f), L("Isi halaman nomor ${n + 1} baris pertama"), L("isi halaman nomor ${n + 1} baris kedua."))
        }
        val all = texts(layout(*pages.toTypedArray())).joinToString(" | ")
        names.forEach { assertFalse(it, it in all) }
    }

    @Test
    fun aHeadingInTheTopBandSurvivesItsOwnRunningHead() {
        val names = listOf("Awal", "Tengah", "Lanjut", "Akhir", "Penutup")
        val pages = (0 until 20).map { n ->
            val head = if (n == 4) L("Tengah", 24f, y = 780f) else L(names[n / 4], y = 780f)
            page(head, L("Isi halaman nomor ${n + 1} baris pertama"), L("isi halaman nomor ${n + 1} baris kedua."))
        }
        val book = layout(*pages.toTypedArray())
        assertEquals(listOf("Tengah"), book.blocks.filterIsInstance<DocBlock.Heading>().map { text(it) })
        assertEquals(1, texts(book).count { "Tengah" in it })
    }

    @Test
    fun reduplicationKeepsItsHyphen() {
        val a = layout(page(L("Banyak anak-"), L("anak bermain di halaman."), L("Penutup.", gap = 10f)))
        assertEquals("Banyak anak-anak bermain di halaman.", texts(a)[0])
        val b = layout(page(L("Kami pergi sehari-"), L("hari ini ke pasar."), L("Penutup.", gap = 10f)))
        assertEquals("Kami pergi sehari-hari ini ke pasar.", texts(b)[0])
    }

    @Test
    fun aWrappedHyphenInsideOneLineIsResolved() {
        // PDFium joins the two visual lines itself and reports the hyphen as U+0002 mid-line
        val a = layout(page(L("Hari kemer\u0002dekaan dengan upacara bendera.")))
        assertEquals("Hari kemerdekaan dengan upacara bendera.", texts(a).joinToString(" "))
        val b = layout(page(L("Banyak anak\u0002anak bermain di halaman.")))
        assertEquals("Banyak anak-anak bermain di halaman.", texts(b).joinToString(" "))
    }

    private fun pic(
        page: Int,
        l: Float,
        b: Float,
        r: Float,
        t: Float,
        hash: Long = 100L,
        kind: Int = Pdfium.IMAGE_JPEG
    ) = PdfPicture(page, PdfBox(l, b, r, t), kind, 0, 200, 200, hash)

    @Test
    fun pictureSitsBetweenItsNeighbours() {
        val l = PdfLayout()
        l.addPage(
            page(L("Paragraf di atas gambar.", y = 700f), L("Paragraf di bawah gambar.", y = 400f)),
            listOf(pic(0, 50f, 450f, 300f, 650f, hash = 0xabcL, kind = Pdfium.IMAGE_PNG))
        )
        val book = l.build()
        assertEquals(3, book.blocks.size)
        assertEquals("Paragraf di atas gambar.", text(book.blocks[0]))
        val mid = (book.blocks[1] as DocBlock.Paragraph).content.single() as DocInline.Picture
        assertEquals("images/abc.png", mid.src)
        assertEquals("Paragraf di bawah gambar.", text(book.blocks[2]))
        assertEquals(listOf("images/abc.png"), l.pictures.map { it.href })
    }

    @Test
    fun pictureNeverSplitsAParagraph() {
        val l = PdfLayout()
        l.addPage(page(L("Awal paragraf"), L("yang belum selesai dan")))
        l.addPage(
            page(
                L("berlanjut di halaman berikutnya.", y = 600f),
                L("Paragraf lain.", y = 570f, gap = 10f)
            ),
            listOf(pic(1, 50f, 650f, 300f, 780f, hash = 0x55L))
        )
        val book = l.build()
        assertEquals(3, book.blocks.size)
        assertEquals("Awal paragraf yang belum selesai dan berlanjut di halaman berikutnya.", text(book.blocks[0]))
        val p = (book.blocks[1] as DocBlock.Paragraph).content.single() as DocInline.Picture
        assertEquals("images/55.jpg", p.src)
        assertEquals("Paragraf lain.", text(book.blocks[2]))
    }

    @Test
    fun repeatedLogoIsDropped() {
        val l = PdfLayout()
        repeat(3) { p ->
            l.addPage(
                page(L("Isi halaman ${p + 1}.", y = 600f)),
                listOf(pic(p, 50f, 750f, 150f, 790f, hash = 0x999L, kind = Pdfium.IMAGE_PNG))
            )
        }
        val book = l.build()
        assertTrue(l.pictures.isEmpty())
        assertTrue(book.blocks.none { b -> b is DocBlock.Paragraph && b.content.any { it is DocInline.Picture } })

        val l2 = PdfLayout()
        repeat(4) { p ->
            val pics = if (p < 3) listOf(pic(p, 200f, 300f, 300f, 400f, hash = 0x888L)) else emptyList()
            l2.addPage(page(L("Halaman ${p + 1}.", y = 600f)), pics)
        }
        val book2 = l2.build()
        assertTrue(l2.pictures.isEmpty())
        assertTrue(book2.blocks.none { b -> b is DocBlock.Paragraph && b.content.any { it is DocInline.Picture } })
    }

    @Test
    fun scannedPagesAreAllKept() {
        val l = PdfLayout()
        repeat(3) { p ->
            l.addPage(
                floatArrayOf(600f, 800f),
                listOf(pic(p, 0f, 0f, 600f, 800f, hash = 1000L + p, kind = Pdfium.IMAGE_COPY))
            )
        }
        val book = l.build()
        assertEquals(3, book.blocks.size)
        assertEquals(3, l.pictures.size)
        val srcs = book.blocks.map { ((it as DocBlock.Paragraph).content.single() as DocInline.Picture).src }
        assertEquals(listOf("images/3e8.jpg", "images/3e9.jpg", "images/3ea.jpg"), srcs)
    }
}
