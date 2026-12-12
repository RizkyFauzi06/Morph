package com.morph.app.core

import com.morph.app.core.DocText.appendText
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import org.xml.sax.helpers.DefaultHandler
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.4: reads a Word .docx (Office Open XML) into a DocBook: headings from paragraph styles,
 * lists from numbering, tables, links, footnotes and PNG/JPEG/GIF pictures. Pure JVM SAX, so a
 * 500-page document streams instead of sitting in memory as a DOM. Pictures stay in the ZIP
 * until the EPUB writer copies them, so keep the reader open until the book is written.
 */
class DocxReader(file: File) : Closeable {

    private val zip: ZipFile = try {
        ZipFile(file)
    } catch (e: Exception) {
        throw invalid(e)
    }

    private val images = LinkedHashMap<String, EpubBuilder.Resource>()

    override fun close() = zip.close()

    /** @param checkCancelled called every few hundred paragraphs; throw to stop */
    fun read(checkCancelled: () -> Unit = {}): DocBook {
        try {
            val main = relations("").values.firstOrNull { it.type == "officeDocument" }?.target ?: "word/document.xml"
            if (zip.getEntry(main) == null) throw invalid(null)
            val rels = relations(main)
            fun part(type: String, default: String) = rels.values.firstOrNull { it.type == type }?.target ?: (dirOf(main) + default)

            val styles = Styles.read(this, part("styles", "styles.xml"))
            val numbering = Numbering.read(this, part("numbering", "numbering.xml"))
            val notes = mutableListOf<Pair<String, String>>() // (footnote|endnote, id) in reading order

            val body = BodyHandler(rels, styles, numbering, notes, checkCancelled)
            parse(main, body)

            val noteText = HashMap<Pair<String, String>, List<DocInline>>()
            for (kind in listOf("footnote", "endnote")) {
                if (notes.none { it.first == kind }) continue
                val path = part("${kind}s", "${kind}s.xml")
                val handler = BodyHandler(relations(path), styles, numbering, notes, checkCancelled)
                parse(path, handler)
                handler.noteBlocks.forEach { (id, blocks) -> noteText[kind to id] = DocText.trim(flatten(blocks)) }
            }
            return DocBook(body.blocks, notes.map { noteText[it] ?: emptyList() }, images.values.toList())
        } catch (e: Exception) {
            // Cancelling is not a broken file: let the coroutine machinery see it
            generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CancellationException }?.let { throw it }
            throw if (e is InvalidDocx) e else invalid(e)
        }
    }

    private class InvalidDocx(cause: Throwable?) : IOException(AppStrings.get().engineErrDocxInvalid, cause)

    private fun invalid(cause: Throwable?): IOException = InvalidDocx(cause)

    // --- Package plumbing ---

    private class Rel(val type: String, val target: String, val external: Boolean)

    /** Relationships of [part] ("" = the package root), targets resolved to ZIP paths. */
    private fun relations(part: String): Map<String, Rel> {
        val dir = dirOf(part)
        val relsPath = if (part.isEmpty()) "_rels/.rels" else "${dir}_rels/${part.substringAfterLast('/')}.rels"
        val map = HashMap<String, Rel>()
        parse(relsPath, object : DefaultHandler() {
            override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
                if (localName != "Relationship") return
                val id = a.getValue("Id") ?: return
                val target = a.getValue("Target") ?: return
                val external = a.getValue("TargetMode").equals("External", ignoreCase = true)
                map[id] = Rel(a.getValue("Type").orEmpty().substringAfterLast('/'), if (external) target else resolve(dir, target), external)
            }
        })
        return map
    }

    private fun dirOf(path: String) = if (path.contains('/')) path.substringBeforeLast('/') + "/" else ""

    private fun resolve(dir: String, target: String): String {
        val stack = ArrayDeque<String>()
        for (seg in (if (target.startsWith("/")) target else dir + target).split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> stack.removeLastOrNull()
                else -> stack.addLast(seg)
            }
        }
        return stack.joinToString("/")
    }

    private fun parse(entryName: String, handler: DefaultHandler) {
        val entry = zip.getEntry(entryName) ?: return
        zip.getInputStream(entry).use { input ->
            val reader = saxFactory.newSAXParser().xmlReader
            // Real Word files never carry a DOCTYPE: refuse one, so no entity can read local files
            // or expand into gigabytes. Per reader and best effort: Android's Expat knows fewer features.
            runCatching { reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { reader.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { reader.setProperty("http://xml.org/sax/properties/lexical-handler", RejectDtd) }
            reader.entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
            reader.contentHandler = handler
            reader.errorHandler = handler
            reader.parse(InputSource(input))
        }
    }

    private object RejectDtd : DefaultHandler2() {
        override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw SAXException("DOCTYPE in a DOCX part")
    }

    /** Pictures an EPUB 2 reader shows; EMF/WMF/TIFF previews are dropped. */
    private fun imageHref(path: String): String? {
        images[path]?.let { return it.href }
        val ext = path.substringAfterLast('.', "").lowercase()
        val type = IMAGE_TYPES[ext] ?: return null
        val entry = zip.getEntry(path) ?: return null
        val href = "images/img${images.size + 1}.$ext"
        images[path] = EpubBuilder.Resource(href, type) { out -> zip.getInputStream(entry).use { it.copyTo(out) } }
        return href
    }

    // --- Styles and numbering ---

    private class StyleDef(val name: String, val basedOn: String?, val outline: Int?, val numId: String?, val ilvl: Int?, val runStyle: Int)

    private class Styles(private val defs: Map<String, StyleDef>) {
        private fun chain(id: String?): Sequence<StyleDef> =
            if (id == null) emptySequence() else generateSequence(defs[id]) { d -> d.basedOn?.let { defs[it] } }.take(10)

        /** Built-in names are English in the file ("heading 1") even when the styleId is localized ("Judul1"). */
        fun headingLevel(id: String?): Int? {
            for (d in chain(id)) {
                headingName.matchEntire(d.name)?.let { return it.groupValues[1].toInt() }
                if (d.name == "title") return 1
                d.outline?.let { return if (it in 0..8) it + 1 else null }
            }
            return null
        }

        /** Word's own table of contents: page numbers mean nothing in a reflowing book, which has its own. */
        fun isContentsEntry(id: String?): Boolean =
            chain(id).firstOrNull()?.name?.let { it.startsWith("toc ") || it == "toc heading" || it == "table of figures" } == true

        fun numbering(id: String?): Pair<String, Int?>? = chain(id).firstNotNullOfOrNull { d -> d.numId?.let { it to d.ilvl } }

        fun runStyle(id: String?): Int = chain(id).fold(0) { acc, d -> acc or d.runStyle }

        companion object {
            private val headingName = Regex("heading ([1-9])")

            fun read(reader: DocxReader, path: String): Styles {
                val defs = HashMap<String, StyleDef>()
                reader.parse(path, object : DefaultHandler() {
                    var id: String? = null
                    var name = ""; var basedOn: String? = null; var outline: Int? = null
                    var numId: String? = null; var ilvl: Int? = null; var run = 0
                    var nested = 0 // inside w:tblStylePr (table-part formatting): ignored

                    override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
                        if (localName == "style") {
                            id = a.attr("styleId"); name = ""; basedOn = null; outline = null; numId = null; ilvl = null; run = 0
                            return
                        }
                        if (id == null) return
                        if (localName == "tblStylePr") nested++
                        if (nested > 0) return
                        when (localName) {
                            "name" -> name = a.attr("val").orEmpty().lowercase()
                            "basedOn" -> basedOn = a.attr("val")
                            "outlineLvl" -> outline = a.attr("val")?.toIntOrNull()
                            "numId" -> numId = a.attr("val")
                            "ilvl" -> ilvl = a.attr("val")?.toIntOrNull()
                            else -> RUN_FLAGS[localName]?.let { flag -> run = if (a.isOn()) run or flag else run and flag.inv() }
                        }
                    }

                    override fun endElement(uri: String, localName: String, qName: String) {
                        when (localName) {
                            "tblStylePr" -> nested--
                            "style" -> id?.let { defs[it] = StyleDef(name, basedOn, outline, numId, ilvl, run) }.also { id = null }
                        }
                    }
                })
                return Styles(defs)
            }
        }
    }

    private class Numbering(private val formats: Map<String, Map<Int, String>>, private val nums: Map<String, String>) {
        /** True numbered, false bulleted, null "no marker" (shown as a plain paragraph). Unknown lists are bullets. */
        fun ordered(numId: String, ilvl: Int): Boolean? = when (nums[numId]?.let { formats[it]?.get(ilvl) }) {
            null, "bullet" -> false
            "none" -> null
            else -> true
        }

        companion object {
            fun read(reader: DocxReader, path: String): Numbering {
                val formats = HashMap<String, HashMap<Int, String>>()
                val nums = HashMap<String, String>()
                reader.parse(path, object : DefaultHandler() {
                    var abstractId: String? = null; var level: Int? = null; var numId: String? = null

                    override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
                        when (localName) {
                            "abstractNum" -> abstractId = a.attr("abstractNumId")
                            "lvl" -> level = a.attr("ilvl")?.toIntOrNull()
                            "numFmt" -> {
                                val abs = abstractId; val lvl = level
                                if (abs != null && lvl != null) formats.getOrPut(abs) { HashMap() }[lvl] = a.attr("val").orEmpty()
                            }
                            "num" -> numId = a.attr("numId")
                            "abstractNumId" -> numId?.let { n -> a.attr("val")?.let { nums[n] = it } }
                        }
                    }

                    override fun endElement(uri: String, localName: String, qName: String) {
                        when (localName) {
                            "abstractNum" -> abstractId = null
                            "lvl" -> level = null
                            "num" -> numId = null
                        }
                    }
                })
                return Numbering(formats, nums)
            }
        }
    }

    // --- Body ---

    private class Para {
        var styleId: String? = null
        var numId: String? = null
        var ilvl: Int? = null
        var outline: Int? = null
        var props = 0 // depth inside w:pPr
        var run: Int? = null // style flags of the open w:r; null between runs
        var hidden = false
        var href: String? = null
        var alt = ""
        val content = mutableListOf<DocInline>()
        val later = mutableListOf<DocBlock>() // text boxes, read after their anchor paragraph
    }

    private class CellBuilder {
        var span = 1
        val content = mutableListOf<DocInline>()
    }

    private class RowBuilder(var header: Boolean = false) {
        val cells = mutableListOf<CellBuilder>()
    }

    private class TableBuilder {
        val rows = mutableListOf<RowBuilder>()
    }

    /** Reads w:body, or the w:footnote / w:endnote entries of a notes part into [noteBlocks]. */
    private inner class BodyHandler(
        private val rels: Map<String, Rel>,
        private val styles: Styles,
        private val numbering: Numbering,
        private val notes: MutableList<Pair<String, String>>,
        private val checkCancelled: () -> Unit
    ) : DefaultHandler() {
        val blocks = mutableListOf<DocBlock>()
        val noteBlocks = LinkedHashMap<String, MutableList<DocBlock>>()
        private var sink = blocks
        private val stack = ArrayList<Any>() // Para, TableBuilder and CellBuilder, innermost last
        private var skip = 0
        private var text: StringBuilder? = null
        private var mathText = false
        private var paragraphs = 0

        private fun para() = stack.lastOrNull() as? Para
        private fun props() = para()?.takeIf { it.props > 0 && it.run == null }
        private fun run() = para()?.takeIf { it.run != null && it.props == 0 }

        override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
            if (skip > 0) { skip++; return }
            val word = uri in WORD_NS
            when {
                word && localName in SKIPPED -> skip = 1
                // The VML copy of a text box or picture Word stores for old readers: read the modern one only
                localName == "Fallback" && uri == MC_NS -> skip = 1
                word -> wordStart(localName, a)
                localName == "t" && uri in MATH_NS -> { text = StringBuilder(); mathText = true }
                localName == "docPr" -> para()?.alt = a.attr("descr")?.takeIf { it.isNotBlank() } ?: a.attr("title").orEmpty()
                localName == "blip" -> picture(a.attr("embed"), null)
                localName == "imagedata" -> picture(a.attr("id"), a.attr("title"))
            }
        }

        private fun wordStart(name: String, a: Attributes) {
            when (name) {
                "p" -> {
                    stack += Para()
                    if (++paragraphs % 200 == 0) checkCancelled()
                }
                "pPr" -> para()?.let { it.props++ }
                "pStyle" -> props()?.styleId = a.attr("val")
                "numId" -> props()?.numId = a.attr("val")
                "ilvl" -> props()?.ilvl = a.attr("val")?.toIntOrNull()
                "outlineLvl" -> props()?.outline = a.attr("val")?.toIntOrNull()
                "r" -> para()?.takeIf { it.props == 0 }?.let { it.run = 0; it.hidden = false }
                "rStyle" -> run()?.let { it.run = it.run!! or styles.runStyle(a.attr("val")) }
                "vertAlign" -> run()?.let {
                    when (a.attr("val")) {
                        "superscript" -> it.run = it.run!! or DocStyle.SUP
                        "subscript" -> it.run = it.run!! or DocStyle.SUB
                    }
                }
                "vanish" -> run()?.hidden = a.isOn()
                "t" -> if (run() != null) { text = StringBuilder(); mathText = false }
                "tab" -> run()?.let { add(it, "\t") }
                "br", "cr" -> run()?.let { if ((a.attr("type") ?: "textWrapping") == "textWrapping") add(it, "\n") }
                "noBreakHyphen" -> run()?.let { add(it, "‑") }
                "hyperlink" -> para()?.href = DocText.linkOrNull(a.attr("id")?.let { rels[it] }?.takeIf { it.external }?.target)
                "footnoteReference", "endnoteReference" -> run()?.let { p ->
                    val id = a.attr("id") ?: return
                    notes += name.removeSuffix("Reference") to id
                    p.content += DocInline.NoteRef(notes.size)
                }
                "tbl" -> stack += TableBuilder()
                "tr" -> (stack.lastOrNull() as? TableBuilder)?.rows?.add(RowBuilder())
                "tblHeader" -> (stack.lastOrNull() as? TableBuilder)?.rows?.lastOrNull()?.header = a.isOn()
                "tc" -> stack += CellBuilder()
                "gridSpan" -> (stack.lastOrNull() as? CellBuilder)?.span = a.attr("val")?.toIntOrNull()?.coerceIn(1, 64) ?: 1
                "footnote", "endnote" -> sink = noteBlocks.getOrPut(a.attr("id").orEmpty()) { mutableListOf() }
                else -> RUN_FLAGS[name]?.let { flag ->
                    run()?.let { it.run = if (a.isOn()) it.run!! or flag else it.run!! and flag.inv() }
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (skip == 0) text?.append(ch, start, length)
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (skip > 0) { skip--; return }
            if (localName == "t" && (uri in WORD_NS || uri in MATH_NS)) {
                val p = para()
                val t = text
                if (p != null && t != null && (mathText || p.run != null)) add(p, t.toString())
                text = null
                return
            }
            if (uri !in WORD_NS) return
            when (localName) {
                "r" -> para()?.run = null
                "pPr" -> para()?.let { it.props-- }
                "hyperlink" -> para()?.href = null
                "p" -> (stack.lastOrNull() as? Para)?.let { stack.removeAt(stack.size - 1); endParagraph(it) }
                "tc" -> (stack.lastOrNull() as? CellBuilder)?.let { cell ->
                    stack.removeAt(stack.size - 1)
                    val table = stack.lastOrNull() as? TableBuilder ?: return
                    (table.rows.lastOrNull() ?: RowBuilder().also { table.rows += it }).cells += cell
                }
                "tbl" -> (stack.lastOrNull() as? TableBuilder)?.let { table ->
                    stack.removeAt(stack.size - 1)
                    tableBlock(table)?.let { emit(it) }
                }
                "footnote", "endnote" -> sink = blocks
            }
        }

        private fun add(p: Para, s: String) {
            if (p.hidden && !mathText) return
            p.content.appendText(s, if (mathText) 0 else p.run ?: 0, p.href)
        }

        private fun picture(relId: String?, altAttr: String?) {
            val p = para() ?: return
            val alt = altAttr?.takeIf { it.isNotBlank() } ?: p.alt
            p.alt = ""
            val rel = rels[relId ?: return]?.takeIf { !it.external } ?: return
            val href = imageHref(rel.target) ?: return
            p.content += DocInline.Picture(href, alt)
        }

        private fun endParagraph(p: Para) {
            val content = DocText.trim(p.content)
            if (!styles.isContentsEntry(p.styleId) && !DocText.isBlank(content)) {
                val heading = when (val o = p.outline) {
                    null -> styles.headingLevel(p.styleId)
                    in 0..8 -> o + 1
                    else -> null // explicitly body text
                }
                val styleList = styles.numbering(p.styleId)
                val numId = p.numId ?: styleList?.first
                val level = (p.ilvl ?: styleList?.second ?: 0).coerceIn(0, 8)
                val ordered = if (numId == null || numId == "0") null else numbering.ordered(numId, level)
                emit(
                    when {
                        heading != null -> DocBlock.Heading(heading, content)
                        ordered != null -> DocBlock.ListItem(ordered, level, content)
                        else -> DocBlock.Paragraph(content)
                    }
                )
            }
            p.later.forEach { emit(it) }
        }

        /** Into the innermost open container: a table cell keeps text only, a paragraph holds text boxes for later. */
        private fun emit(block: DocBlock) {
            when (val top = stack.lastOrNull()) {
                is CellBuilder -> {
                    if (top.content.isNotEmpty()) top.content.appendText("\n")
                    top.content += flatten(listOf(block))
                }
                is Para -> top.later += block
                else -> sink += block
            }
        }

        private fun tableBlock(t: TableBuilder): DocBlock.Table? {
            val rows = t.rows.filter { it.cells.isNotEmpty() }.map { r ->
                DocRow(r.cells.map { DocCell(DocText.trim(it.content), it.span) }, r.header)
            }
            return if (rows.all { r -> r.cells.all { DocText.isBlank(it.content) } }) null else DocBlock.Table(rows)
        }
    }

    /** Blocks as one run list (a table cell or a footnote holds no structure). */
    private fun flatten(blocks: List<DocBlock>): List<DocInline> {
        val out = mutableListOf<DocInline>()
        fun line(content: List<DocInline>) {
            if (out.isNotEmpty()) out.appendText("\n")
            content.forEach { if (it is DocInline.Text) out.appendText(it.text, it.style, it.href) else out += it }
        }
        for (b in blocks) when (b) {
            is DocBlock.Heading -> line(b.content)
            is DocBlock.Paragraph -> line(b.content)
            is DocBlock.ListItem -> line(b.content)
            is DocBlock.Quote -> line(flatten(b.blocks))
            is DocBlock.Code -> line(listOf(DocInline.Text(b.text)))
            is DocBlock.Table -> b.rows.forEach { row ->
                line(row.cells.flatMapIndexed { i, c -> (if (i > 0) listOf(DocInline.Text(" | ")) else emptyList()) + c.content })
            }
            DocBlock.Rule -> Unit
        }
        return out
    }

    private companion object {
        val WORD_NS = setOf(
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main",
            "http://purl.oclc.org/ooxml/wordprocessingml/main" // Strict OOXML
        )
        val MATH_NS = setOf(
            "http://schemas.openxmlformats.org/officeDocument/2006/math",
            "http://purl.oclc.org/ooxml/officeDocument/math"
        )
        const val MC_NS = "http://schemas.openxmlformats.org/markup-compatibility/2006"

        /** Text a reader never sees: deletions, field codes, note marks, tracked-change history. */
        val SKIPPED = setOf(
            "del", "moveFrom", "delText", "delInstrText", "instrText", "footnoteRef", "endnoteRef", "annotationRef",
            "rPrChange", "pPrChange", "sectPrChange", "tblPrChange", "trPrChange", "tcPrChange", "numberingChange",
            "sectPr", "sdtPr"
        )

        val RUN_FLAGS = mapOf(
            "b" to DocStyle.BOLD, "i" to DocStyle.ITALIC, "u" to DocStyle.UNDERLINE,
            "strike" to DocStyle.STRIKE, "dstrike" to DocStyle.STRIKE
        )

        val IMAGE_TYPES = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif")

        val saxFactory: SAXParserFactory by lazy { SAXParserFactory.newInstance().apply { isNamespaceAware = true } }

        /** Attribute by local name, whatever its namespace (transitional and Strict files differ). */
        fun Attributes.attr(name: String): String? {
            for (i in 0 until length) if (getLocalName(i) == name) return getValue(i)
            return null
        }

        /** On/off properties: present means on, unless w:val says otherwise. */
        fun Attributes.isOn(): Boolean = when (attr("val")?.lowercase()) {
            "0", "false", "off", "none" -> false
            else -> true
        }
    }
}
