package com.morph.app

import com.morph.app.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

/** PBI 6.4: DOCX and Markdown to EPUB or TXT. */
class DocumentConversionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // --- Routing ---

    @Test
    fun docxAndMarkdownBecomeEpubOrText() {
        assertEquals(FileCategory.DOCUMENT, FileCategoryManager.getCategory("md"))
        assertEquals(FileCategory.DOCUMENT, FileCategoryManager.getCategory("markdown"))
        assertEquals(listOf("epub", "txt"), ConversionCapabilityManager.getTargetFormats("skripsi.docx"))
        assertEquals(listOf("epub", "txt"), ConversionCapabilityManager.getTargetFormats("notes.md", "text/markdown"))
        assertEquals(listOf("epub", "txt"), ConversionCapabilityManager.getTargetFormats("README.markdown"))
        for (src in listOf("docx", "md", "markdown")) for (tgt in listOf("epub", "txt")) {
            assertEquals("$src -> $tgt", MorphEngine.Route.DOCUMENT, MorphEngine.routeFor(src, tgt))
        }
        // Old binary Word files have no reader: still nothing offered
        assertTrue(ConversionCapabilityManager.getTargetFormats("lama.doc").isEmpty())
        assertEquals(listOf("epub"), ConversionCapabilityManager.getTargetFormats("notes.txt", "text/plain"))
    }

    // --- DOCX ---

    @Test
    fun docxKeepsTheTextAWordUserSees() {
        val book = DocxReader(sampleDocx()).use { it.read() }
        val text = DocRenderer.plainText(book, "Catatan")

        assertEquals(
            listOf(1 to "Bab Satu", 2 to "Sub langsung", 1 to "Bab Dua"),
            book.blocks.filterIsInstance<DocBlock.Heading>().map { it.level to DocRenderer.plainInline(it.content) }
        )
        for (seen in listOf("Teks tebal miring garis coret", "halaman 7", "kata baru", "x=2", "Konten sdt", "polos", "kuat")) {
            assertTrue("\"$seen\" missing:\n$text", text.contains(seen))
        }
        // Hidden, deleted, field code and the stale Word table of contents never reach the reader
        for (hidden in listOf("RAHASIA", "DIHAPUS", "PAGE", "Daftar isi")) {
            assertFalse("\"$hidden\" leaked:\n$text", text.contains(hidden))
        }
        // A text box is stored twice (DrawingML + VML fallback) but read once, after its paragraph
        assertEquals(1, Regex("Isi kotak").findAll(text).count())
        assertTrue(text.indexOf("Sebelum kotak") < text.indexOf("Isi kotak"))

        assertTrue(text, text.contains("tautan (https://example.com/a?b=1&c=2)"))
        assertTrue(text, text.contains("jangkar") && !text.contains("jangkar ("))
        assertTrue(text, text.contains("• Butir satu\n  • Butir dua"))
        assertTrue(text, text.contains("1. Langkah satu"))
        assertTrue(text, text.contains("Bukan daftar") && !text.contains("• Bukan daftar"))
        assertTrue(text, text.contains("Nama | Nilai\nAni | 90"))
        assertTrue(text, text.contains("garis coret[1]"))
        assertTrue(text, text.trimEnd().endsWith("Catatan\n\n[1] Sumber catatan."))
    }

    @Test
    fun docxRunFormattingAndStructure() {
        val book = DocxReader(sampleDocx()).use { it.read() }
        val runs = book.blocks.flatMap { b -> inlinesOf(b) }.filterIsInstance<DocInline.Text>()
        // Neighbouring runs with the same look are merged, so look a word up inside its run
        fun style(t: String) = runs.first { it.text.contains(t) }.style
        assertTrue(style("tebal") and DocStyle.BOLD != 0)
        assertTrue(style("miring") and DocStyle.ITALIC != 0)
        assertTrue(style("garis") and DocStyle.UNDERLINE != 0)
        assertTrue(style("coret") and DocStyle.STRIKE != 0)
        assertTrue(style("2") and DocStyle.SUP != 0)
        assertTrue(style("kuat") and DocStyle.BOLD != 0) // character style "Strong"
        assertEquals("a tracked format change keeps the old bold only as history", 0, style("polos"))
        assertEquals("https://example.com/a?b=1&c=2", runs.first { it.text == "tautan" }.href)
        assertNull(runs.first { it.text.contains("jangkar") }.href)

        val table = book.blocks.filterIsInstance<DocBlock.Table>().single()
        assertTrue(table.rows[0].header)
        assertEquals(2, table.rows[2].cells[0].span)

        // One PNG, used twice; the EMF has no EPUB reader and is dropped with its empty paragraph
        assertEquals(listOf("images/img1.png" to "image/png"), book.resources.map { it.href to it.mediaType })
        val pictures = book.blocks.flatMap { inlinesOf(it) }.filterIsInstance<DocInline.Picture>()
        assertEquals(listOf("Logo kecil", "Logo kecil"), pictures.map { it.alt })
    }

    @Test
    fun picturesBecomeTheirAltTextInPlainText() {
        fun book(alt: String) = DocBook(listOf(DocBlock.Paragraph(listOf(DocInline.Picture("images/img1.png", alt)))))
        assertEquals("[Peta kota]", DocRenderer.plainText(book("Peta kota"), "Catatan").trim())
        // No alt text, no text: the engine then refuses to save an empty TXT
        assertTrue(DocRenderer.plainText(book(""), "Catatan").isBlank())
    }

    @Test
    fun docxBecomesAValidEpubWithChaptersImagesAndNotes() {
        val book = DocxReader(sampleDocx()).use { reader ->
            val book = reader.read()
            val chapters = DocRenderer.epubChapters(book, { "Bagian $it" }, "Catatan")
            val epub = tmp.newFile("out.epub")
            EpubBuilder.build(chapters, "Uji", "id", epub, resources = book.resources, stylesheet = DocRenderer.STYLESHEET)

            ZipFile(epub).use { zip ->
                val xhtml = zip.entries().toList().filter { it.name.endsWith(".xhtml") }
                xhtml.forEach { assertWellFormed(it.name, zip.getInputStream(it).readBytes()) }
                val opf = zip.getInputStream(zip.getEntry("OEBPS/content.opf")).readBytes().decodeToString()
                assertTrue(opf, opf.contains("href=\"images/img1.png\" media-type=\"image/png\""))
                assertTrue(opf, opf.contains("href=\"style.css\" media-type=\"text/css\""))
                assertArrayEquals(PNG, zip.getInputStream(zip.getEntry("OEBPS/images/img1.png")).readBytes())
                val toc = zip.getInputStream(zip.getEntry("OEBPS/toc.ncx")).readBytes().decodeToString()
                for (title in listOf("Bab Satu", "Bab Dua", "Catatan")) assertTrue(toc, toc.contains(title))
                // The note mark jumps to the notes chapter, always the last one
                val notesFile = EpubBuilder.chapterHref(chapters.size - 1)
                val first = xhtml.map { zip.getInputStream(it).readBytes().decodeToString() }.joinToString()
                assertTrue(first, first.contains("href=\"$notesFile#note-1\""))
                assertTrue(first, first.contains("<img src=\"images/img1.png\" alt=\"Logo kecil\"/>"))
            }
            val text = EpubParser.parseEpubToText(epub)
            assertTrue(text, text.contains("Sumber catatan") && text.contains("Ani") && text.contains("Isi kotak"))
            book
        }
        assertTrue(book.blocks.isNotEmpty())
    }

    @Test
    fun brokenOrHostileDocxIsRejectedCleanly() {
        val random = tmp.newFile("random.docx").apply { writeBytes(kotlin.random.Random(3).nextBytes(2048)) }
        assertThrows(IOException::class.java) { DocxReader(random).use { it.read() } }

        val noDocument = tmp.newFile("empty.docx").also { zip(it, mapOf("hello.txt" to "hi".toByteArray())) }
        assertThrows(IOException::class.java) { DocxReader(noDocument).use { it.read() } }

        // External entity: the reader must never pull a local file into the book
        val secret = tmp.newFile("secret.txt").apply { writeText("TOPSECRET") }
        val xxe = sampleDocx(
            "xxe.docx",
            prolog = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY x SYSTEM "${secret.toURI()}">]>""",
            body = p(r("&x;"))
        )
        val leaked = runCatching { DocxReader(xxe).use { DocRenderer.plainText(it.read(), "") } }.getOrNull()
        assertFalse("XXE leaked the file", leaked?.contains("TOPSECRET") == true)

        // Entity expansion ("billion laughs", kept small): rejected, never expanded
        val ents = (1..5).joinToString("") { i -> "<!ENTITY e$i \"" + "&e${i - 1};".repeat(10) + "\">" }
        val bomb = sampleDocx("laughs.docx", prolog = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY e0 "ha">$ents]>""", body = p(r("&e5;")))
        val expanded = runCatching { DocxReader(bomb).use { DocRenderer.plainText(it.read(), "") } }.getOrNull()
        assertTrue("entities expanded to ${expanded?.length}", (expanded?.length ?: 0) < 1_000)
    }

    // --- Markdown ---

    @Test
    fun markdownBlocks() {
        val book = MarkdownReader.read(SAMPLE_MD)
        val b = book.blocks
        assertEquals(
            listOf(1 to "Judul Buku", 2 to "Bab 1", 1 to "Setext"),
            b.filterIsInstance<DocBlock.Heading>().map { it.level to DocRenderer.plainInline(it.content) }
        )
        assertEquals(
            listOf(
                Triple("satu", 0, false), Triple("dua", 0, false), Triple("dua.a lanjutan dua.a", 1, false),
                Triple("pertama", 0, true), Triple("kedua", 0, true),
                Triple("☐ tugas", 0, false), Triple("☑ selesai", 0, false)
            ),
            b.filterIsInstance<DocBlock.ListItem>().map { Triple(DocRenderer.plainInline(it.content), it.level, it.ordered) }
        )
        val quote = b.filterIsInstance<DocBlock.Quote>().single()
        assertEquals("Kutipan penting lanjut malas", DocRenderer.plainInline((quote.blocks.single() as DocBlock.Paragraph).content))
        assertEquals("val x = \"<tag>\" // **bukan tebal**\n\n  indented", b.filterIsInstance<DocBlock.Code>().single().text)
        val table = b.filterIsInstance<DocBlock.Table>().single()
        assertEquals(
            listOf(listOf("Nama", "Nilai"), listOf("Ani", "90"), listOf("B|C", "80")),
            table.rows.map { row -> row.cells.map { DocRenderer.plainInline(it.content) } }
        )
        assertTrue(table.rows[0].header && !table.rows[1].header)
        assertTrue(b.contains(DocBlock.Rule))
        assertEquals(listOf("Isi catatan kaki."), book.notes.map { DocRenderer.plainInline(it) })
    }

    @Test
    fun markdownInlines() {
        val book = MarkdownReader.read(SAMPLE_MD)
        val runs = book.blocks.flatMap { inlinesOf(it) }.filterIsInstance<DocInline.Text>()
        fun run(t: String) = runs.firstOrNull { it.text == t } ?: error("no run \"$t\" in ${runs.map { it.text }}")
        assertEquals(DocStyle.BOLD, run("tebal").style)
        assertEquals(DocStyle.ITALIC, run("miring").style)
        assertEquals(DocStyle.STRIKE, run("coret").style)
        assertEquals(DocStyle.BOLD or DocStyle.ITALIC, run("keduanya").style)
        assertEquals(DocStyle.CODE, run("kode *bukan miring*").style)
        assertEquals("https://example.com", run("situs").href)
        assertEquals("https://ref.example", run("ref").href)
        assertEquals("https://auto.link", run("https://auto.link").href)
        assertEquals("https://bare.example/path", run("https://bare.example/path").href) // trailing dot left out
        assertNull("relative links point at files the book doesn't have", runs.first { it.text.contains("lokal") }.href)

        val text = DocRenderer.plainText(book, "Catatan")
        // Intraword underscores are not emphasis; soft breaks join, two trailing spaces break
        assertTrue(text, text.contains("serta snake_case_name. Baris kedua menyambung.\nBaris setelah hard break."))
        assertTrue(text, text.contains("Catatan kaki[1] dan gambar dan lokal dan alias."))
        assertTrue(text, text.contains("Teks html dan List<String> utuh & AT&T ©."))
        for (gone in listOf("title: Catatan", "komentar", "[r1]", "[^1]:", "<span>", "pic.png")) {
            assertFalse("\"$gone\" leaked:\n$text", text.contains(gone))
        }
        assertTrue(text, text.contains("• satu\n• dua\n  • dua.a lanjutan dua.a"))
        assertTrue(text, text.contains("1. pertama\n2. kedua"))
        assertTrue(text, text.contains("> Kutipan penting lanjut malas"))
        assertTrue(text, text.contains("situs (https://example.com)"))
        assertTrue(text, text.trimEnd().endsWith("Catatan\n\n[1] Isi catatan kaki."))
    }

    @Test
    fun hostileMarkdownStillMakesAValidEpub() {
        val hostile = buildString {
            appendLine("# <script>alert(1)</script> & \u0001 ￾")
            appendLine("*".repeat(5_000))
            appendLine("a*b_".repeat(3_000) + " ~~x" + "[".repeat(2_000))
            appendLine("**tebal tanpa tutup [link tanpa tutup](http://x ` `` ```")
            appendLine()
            for (d in 0 until 12) appendLine(" ".repeat(d * 2) + "- level $d")
            appendLine("        - jauh")
            appendLine("1. angka")
            appendLine("- butir")
            appendLine()
            appendLine("| a |\n|---|\n| b | c | d |")
            appendLine("```")
            appendLine("pagar tidak ditutup <b>")
        }
        val start = System.nanoTime()
        val book = MarkdownReader.read(hostile)
        assertTrue("too slow", System.nanoTime() - start < 5_000_000_000L)
        val chapters = DocRenderer.epubChapters(book, { "Bagian $it" }, "Catatan")
        val epub = tmp.newFile("hostile.epub")
        EpubBuilder.build(chapters, "x", "id", epub, stylesheet = DocRenderer.STYLESHEET)
        ZipFile(epub).use { zip ->
            zip.entries().toList().filter { it.name.endsWith(".xhtml") }
                .forEach { assertWellFormed(it.name, zip.getInputStream(it).readBytes()) }
        }
        assertTrue(EpubParser.parseEpubToText(epub).contains("pagar tidak ditutup <b>"))
    }

    @Test
    fun nestedListsAreValidXhtmlWhateverTheLevels() {
        fun item(text: String, level: Int, ordered: Boolean = false) =
            DocBlock.ListItem(ordered, level, listOf(DocInline.Text(text)))
        val blocks = listOf(
            item("a", 2), item("b", 0), item("c", 1), item("d", 1, ordered = true),
            item("e", 0, ordered = true), item("f", 3), item("g", 0)
        )
        val body = DocRenderer.xhtml(blocks, notesHref = null)
        assertWellFormed("list", "<div xmlns=\"http://www.w3.org/1999/xhtml\">$body</div>".toByteArray())
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), Regex("<li>([a-g])").findAll(body).map { it.groupValues[1] }.toList())
        assertTrue(body, body.contains("<ol><li>d"))
    }

    // --- Chapters ---

    @Test
    fun chaptersSplitAtTheTopRepeatedHeading() {
        fun h(level: Int, t: String) = DocBlock.Heading(level, listOf(DocInline.Text(t)))
        fun p(t: String) = DocBlock.Paragraph(listOf(DocInline.Text(t)))
        fun titles(vararg blocks: DocBlock) =
            DocRenderer.epubChapters(DocBook(blocks.toList()), { "Bagian $it" }, "Catatan").map { it.title }

        // One H1 is the book title: chapters are the H2s, the title opens the first one
        assertEquals(listOf("Judul", "Satu", "Dua"), titles(h(1, "Judul"), p("x"), h(2, "Satu"), p("y"), h(2, "Dua"), p("z")))
        // Text before the first heading gets a numbered title
        assertEquals(listOf("Bagian 1", "A", "B"), titles(p("pembuka"), h(1, "A"), p("x"), h(1, "B"), p("y")))
        // "BAB I" + "PENDAHULUAN" on two heading lines are one chapter
        assertEquals(listOf("BAB I: PENDAHULUAN", "BAB II"), titles(h(1, "BAB I"), h(1, "PENDAHULUAN"), p("x"), h(1, "BAB II"), p("y")))
        // ...but a book title straight above the first chapter stays its own title page
        assertEquals(listOf("Buku", "Satu", "Dua"), titles(h(1, "Buku"), h(2, "Satu"), p("x"), h(2, "Dua"), p("y")))
        // and only two lines merge: a run of headings is not one long title
        assertEquals(listOf("A: B", "C"), titles(h(1, "A"), h(1, "B"), h(1, "C"), p("x")))
        // No repeated heading: cut by size, never inside a list
        val long = (1..400).map { p("kalimat ".repeat(40)) }
        val sized = titles(*long.toTypedArray())
        assertTrue(sized.toString(), sized.size in 2..10 && sized.first() == "Bagian 1")
    }

    // --- helpers ---

    private fun inlinesOf(b: DocBlock): List<DocInline> = when (b) {
        is DocBlock.Heading -> b.content
        is DocBlock.Paragraph -> b.content
        is DocBlock.ListItem -> b.content
        is DocBlock.Table -> b.rows.flatMap { r -> r.cells.flatMap { it.content } }
        is DocBlock.Quote -> b.blocks.flatMap { inlinesOf(it) }
        else -> emptyList()
    }

    private fun assertWellFormed(name: String, bytes: ByteArray) {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        try {
            f.newDocumentBuilder().parse(bytes.inputStream())
        } catch (e: Exception) {
            fail("$name is not well-formed XML: ${e.message}\n${bytes.decodeToString().take(2000)}")
        }
    }

    private fun zip(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { z ->
            for ((name, data) in entries) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
        }
    }

    private fun r(text: String, props: String = "") =
        "<w:r>${if (props.isEmpty()) "" else "<w:rPr>$props</w:rPr>"}<w:t xml:space=\"preserve\">$text</w:t></w:r>"

    private fun p(vararg runs: String, pPr: String = "") =
        "<w:p>${if (pPr.isEmpty()) "" else "<w:pPr>$pPr</w:pPr>"}${runs.joinToString("")}</w:p>"

    private fun styled(style: String, vararg runs: String, extra: String = "") =
        p(*runs, pPr = "<w:pStyle w:val=\"$style\"/>$extra")

    private fun picture(rel: String, alt: String) =
        "<w:r><w:drawing><wp:inline><wp:docPr id=\"1\" name=\"Gambar 1\" descr=\"$alt\"/><a:graphic><a:graphicData>" +
            "<pic:pic><pic:blipFill><a:blip r:embed=\"$rel\"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"

    private fun sampleBody(): String = listOf(
        styled("TOC1", r("Daftar isi\t1")),
        styled("Judul1", r("Bab Satu")),
        p(
            r("Teks "), r("tebal", "<w:b/>"), r(" "), r("miring", "<w:i/>"), r(" "), r("garis", "<w:u w:val=\"single\"/>"), r(" "),
            r("coret", "<w:strike/>"),
            "<w:r><w:footnoteReference w:id=\"1\"/></w:r>",
            r("2", "<w:vertAlign w:val=\"superscript\"/>"),
            r("RAHASIA", "<w:vanish/>"),
            r(" halaman "),
            "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>" +
                "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>${r("7")}<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>",
            "<w:del w:id=\"9\"><w:r><w:delText>DIHAPUS</w:delText></w:r></w:del>",
            r(" kata "), "<w:ins w:id=\"10\">${r("baru")}</w:ins>"
        ),
        p(r("Lihat "), "<w:hyperlink r:id=\"rIdLink\">${r("tautan")}</w:hyperlink>", r(" dan "),
            "<w:hyperlink w:anchor=\"_Toc1\">${r("jangkar")}</w:hyperlink>"),
        styled("ListBullet", r("Butir satu")),
        p(r("Butir dua"), pPr = "<w:numPr><w:ilvl w:val=\"1\"/><w:numId w:val=\"1\"/></w:numPr>"),
        p(r("Langkah satu"), pPr = "<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"2\"/></w:numPr>"),
        styled("ListBullet", r("Bukan daftar"), extra = "<w:numPr><w:numId w:val=\"0\"/></w:numPr>"),
        p(picture("rIdImg", "Logo kecil")),
        p(picture("rIdEmf", "")),
        p(
            r("Sebelum kotak"),
            "<w:r><mc:AlternateContent><mc:Choice Requires=\"wps\"><w:drawing><wp:anchor><wp:docPr id=\"2\" name=\"Kotak\"/><a:graphic><a:graphicData>" +
                "<wps:wsp><wps:txbx><w:txbxContent>${p(r("Isi kotak"))}</w:txbxContent></wps:txbx></wps:wsp>" +
                "</a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice>" +
                "<mc:Fallback><w:pict><v:shape><v:textbox><w:txbxContent>${p(r("Isi kotak"))}</w:txbxContent></v:textbox></v:shape></w:pict></mc:Fallback>" +
                "</mc:AlternateContent></w:r>"
        ),
        "<w:tbl><w:tblPr/><w:tblGrid/>" +
            "<w:tr><w:trPr><w:tblHeader/></w:trPr><w:tc>${p(r("Nama"))}</w:tc><w:tc>${p(r("Nilai"))}</w:tc></w:tr>" +
            "<w:tr><w:tc>${p(r("Ani"))}</w:tc><w:tc>${p(r("90"))}</w:tc></w:tr>" +
            "<w:tr><w:tc><w:tcPr><w:gridSpan w:val=\"2\"/></w:tcPr>${p(r("Gabungan"))}</w:tc></w:tr></w:tbl>",
        p(r("Sub langsung"), pPr = "<w:outlineLvl w:val=\"1\"/>"),
        p(picture("rIdImg", "Logo kecil")),
        styled("BabKu", r("Bab Dua")),
        p(r("Rumus "), "<m:oMath><m:r><m:t>x=2</m:t></m:r></m:oMath>"),
        p("<w:r><w:rPr><w:rPrChange w:id=\"3\"><w:rPr><w:b/></w:rPr></w:rPrChange></w:rPr><w:t>polos</w:t></w:r>", r(" "),
            r("kuat", "<w:rStyle w:val=\"Strong\"/>")),
        "<w:sdt><w:sdtPr/><w:sdtContent>${p(r("Konten sdt"))}</w:sdtContent></w:sdt>",
        p() // Word ends many documents with an empty paragraph
    ).joinToString("\n")

    private fun sampleDocx(
        name: String = "sample.docx",
        prolog: String = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>",
        body: String = sampleBody()
    ): File {
        val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val pkg = "http://schemas.openxmlformats.org/package/2006/relationships"
        val document = "$prolog<w:document xmlns:w=\"$w\" xmlns:r=\"$rel\"" +
            " xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\"" +
            " xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"" +
            " xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"" +
            " xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\"" +
            " xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\"" +
            " xmlns:v=\"urn:schemas-microsoft-com:vml\"" +
            " xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\">" +
            "<w:body>$body<w:sectPr/></w:body></w:document>"
        val styles = """<?xml version="1.0" encoding="UTF-8"?><w:styles xmlns:w="$w">
            <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
            <w:style w:type="paragraph" w:styleId="Judul1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style>
            <w:style w:type="paragraph" w:styleId="BabKu"><w:name w:val="Bab Saya"/><w:basedOn w:val="Judul1"/></w:style>
            <w:style w:type="paragraph" w:styleId="TOC1"><w:name w:val="toc 1"/></w:style>
            <w:style w:type="paragraph" w:styleId="ListBullet"><w:name w:val="List Bullet"/><w:pPr><w:numPr><w:numId w:val="1"/></w:numPr></w:pPr></w:style>
            <w:style w:type="character" w:styleId="Strong"><w:name w:val="Strong"/><w:rPr><w:b/></w:rPr></w:style>
            </w:styles>"""
        val numbering = """<?xml version="1.0" encoding="UTF-8"?><w:numbering xmlns:w="$w">
            <w:abstractNum w:abstractNumId="10"><w:lvl w:ilvl="0"><w:numFmt w:val="bullet"/></w:lvl><w:lvl w:ilvl="1"><w:numFmt w:val="bullet"/></w:lvl></w:abstractNum>
            <w:abstractNum w:abstractNumId="20"><w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl></w:abstractNum>
            <w:num w:numId="1"><w:abstractNumId w:val="10"/></w:num>
            <w:num w:numId="2"><w:abstractNumId w:val="20"/></w:num>
            </w:numbering>"""
        val footnotes = """<?xml version="1.0" encoding="UTF-8"?><w:footnotes xmlns:w="$w">
            <w:footnote w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>
            <w:footnote w:id="1"><w:p><w:r><w:footnoteRef/></w:r><w:r><w:t xml:space="preserve"> Sumber catatan.</w:t></w:r></w:p></w:footnote>
            </w:footnotes>"""
        val docRels = """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="$pkg">
            <Relationship Id="rIdStyles" Type="$rel/styles" Target="styles.xml"/>
            <Relationship Id="rIdNum" Type="$rel/numbering" Target="numbering.xml"/>
            <Relationship Id="rIdFn" Type="$rel/footnotes" Target="footnotes.xml"/>
            <Relationship Id="rIdImg" Type="$rel/image" Target="media/image1.png"/>
            <Relationship Id="rIdEmf" Type="$rel/image" Target="media/image2.emf"/>
            <Relationship Id="rIdLink" Type="$rel/hyperlink" Target="https://example.com/a?b=1&amp;c=2" TargetMode="External"/>
            </Relationships>"""
        val rootRels = """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="$pkg">
            <Relationship Id="rId1" Type="$rel/officeDocument" Target="word/document.xml"/></Relationships>"""
        return tmp.newFile(name).also {
            zip(it, linkedMapOf(
                "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>".toByteArray(),
                "_rels/.rels" to rootRels.toByteArray(),
                "word/document.xml" to document.toByteArray(),
                "word/_rels/document.xml.rels" to docRels.toByteArray(),
                "word/styles.xml" to styles.toByteArray(),
                "word/numbering.xml" to numbering.toByteArray(),
                "word/footnotes.xml" to footnotes.toByteArray(),
                "word/media/image1.png" to PNG,
                "word/media/image2.emf" to byteArrayOf(1, 0, 0, 0)
            ))
        }
    }

    private companion object {
        val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0, 0, 0)

        val SAMPLE_MD = """
---
title: Catatan
tags: [a, b]
---
# Judul Buku

Paragraf **tebal** dan *miring* dan ~~coret~~ dan ***keduanya*** dan `kode *bukan miring*` serta snake_case_name.
Baris kedua menyambung.${"  "}
Baris setelah hard break.

## Bab 1

- satu
- dua
  - dua.a
    lanjutan dua.a
1. pertama
2. kedua

- [ ] tugas
- [x] selesai

> Kutipan **penting**
lanjut malas

```kotlin
val x = "<tag>" // **bukan tebal**

  indented
```

| Nama | Nilai |
|------|------:|
| Ani  | 90    |
| B\|C | 80 |

Lihat [situs](https://example.com "judul") dan [ref][r1] dan <https://auto.link> dan https://bare.example/path.
Catatan kaki[^1] dan ![gambar](pic.png) dan [lokal](other.md) dan [[Wiki Link|alias]].

<!-- komentar
tersembunyi -->
Teks <span>html</span> dan List<String> utuh &amp; AT&T &copy;.

***

Setext
======

[r1]: https://ref.example
[^1]: Isi catatan kaki.
""".trimStart()
    }
}
