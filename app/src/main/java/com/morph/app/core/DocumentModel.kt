package com.morph.app.core

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.4: the text structure DocxReader and MarkdownReader produce (no page layout), and
 * DocRenderer writes as EPUB chapters or plain text. Pure JVM, so it is unit-tested.
 */
data class DocBook(
    val blocks: List<DocBlock>,
    /** Footnote N is notes[N - 1]. */
    val notes: List<List<DocInline>> = emptyList(),
    /** Images the blocks point at (DocInline.Picture.src is a resource href). */
    val resources: List<EpubBuilder.Resource> = emptyList()
)

sealed interface DocBlock {
    data class Heading(val level: Int, val content: List<DocInline>) : DocBlock
    data class Paragraph(val content: List<DocInline>) : DocBlock
    /** One list entry; consecutive items form a list, [level] 0 is the outermost. */
    data class ListItem(val ordered: Boolean, val level: Int, val content: List<DocInline>) : DocBlock
    data class Table(val rows: List<DocRow>) : DocBlock
    data class Code(val text: String) : DocBlock
    data class Quote(val blocks: List<DocBlock>) : DocBlock
    data object Rule : DocBlock
}

data class DocRow(val cells: List<DocCell>, val header: Boolean = false)
data class DocCell(val content: List<DocInline>, val span: Int = 1)

sealed interface DocInline {
    /** "\n" in [text] is a line break. [href] is an http(s)/mailto/ftp link or null. */
    data class Text(val text: String, val style: Int = 0, val href: String? = null) : DocInline
    data class Picture(val src: String, val alt: String) : DocInline
    data class NoteRef(val number: Int) : DocInline
}

/** Bit flags for DocInline.Text.style. */
object DocStyle {
    const val BOLD = 1
    const val ITALIC = 2
    const val UNDERLINE = 4
    const val STRIKE = 8
    const val CODE = 16
    const val SUP = 32
    const val SUB = 64
}

/** Helpers both readers share. */
internal object DocText {
    private val externalUrl = Regex("^(https?|mailto|ftp):", RegexOption.IGNORE_CASE)

    /** Only links a reader can open; relative paths and anchors point at files the book doesn't have. */
    fun linkOrNull(url: String?): String? = url?.trim()?.takeIf { externalUrl.containsMatchIn(it) }?.replace(" ", "%20")

    /** Appends a text run, merging it into the previous one when both look the same. */
    fun MutableList<DocInline>.appendText(text: String, style: Int = 0, href: String? = null) {
        if (text.isEmpty()) return
        val last = lastOrNull()
        if (last is DocInline.Text && last.style == style && last.href == href) {
            this[size - 1] = last.copy(text = last.text + text)
        } else {
            add(DocInline.Text(text, style, href))
        }
    }

    /** Drops leading and trailing whitespace of the whole run list (and runs left empty). */
    fun trim(content: List<DocInline>): List<DocInline> {
        val out = content.toMutableList()
        while (true) {
            val first = out.firstOrNull() as? DocInline.Text ?: break
            val t = first.text.trimStart()
            if (t.isEmpty()) out.removeAt(0) else { out[0] = first.copy(text = t); break }
        }
        while (true) {
            val last = out.lastOrNull() as? DocInline.Text ?: break
            val t = last.text.trimEnd()
            if (t.isEmpty()) out.removeAt(out.size - 1) else { out[out.size - 1] = last.copy(text = t); break }
        }
        return out
    }

    fun isBlank(content: List<DocInline>) = content.all { it is DocInline.Text && it.text.isBlank() }
}

object DocRenderer {

    /** Chapters without a repeated heading are cut near this many characters. */
    private const val CHUNK_CHARS = 40_000
    private val whitespaceRun = Regex("\\s+")

    const val STYLESHEET = """img { max-width: 100%; height: auto; }
pre { white-space: pre-wrap; font-size: 0.9em; }
table { border-collapse: collapse; margin: 0.5em 0; }
td, th { border: 1px solid #999; padding: 0.2em 0.4em; vertical-align: top; }
blockquote { margin: 0.5em 1.5em; }
.u { text-decoration: underline; }
.s { text-decoration: line-through; }
"""

    /**
     * Splits the book at the highest heading level used at least twice (one H1 is the book
     * title; the H2s are then the chapters), else by size. Footnotes become a last chapter.
     */
    fun epubChapters(book: DocBook, chunkTitle: (Int) -> String, notesTitle: String): List<EpubBuilder.Chapter> {
        val parts = split(book.blocks)
        val notesHref = if (book.notes.isEmpty()) null else EpubBuilder.chapterHref(parts.size)
        val chapters = parts.mapIndexed { i, (title, blocks) ->
            val name = title ?: chunkTitle(i + 1)
            EpubBuilder.Chapter(name, emptyList(), xhtmlBody = xhtml(blocks, notesHref))
        }.toMutableList()
        if (book.notes.isNotEmpty()) {
            val items = book.notes.mapIndexed { i, note -> "<li id=\"note-${i + 1}\">${inlineXhtml(note, null)}</li>" }
            chapters += EpubBuilder.Chapter(
                notesTitle, emptyList(),
                xhtmlBody = "<h2>${EpubBuilder.escapeXml(notesTitle)}</h2>\n<ol>\n${items.joinToString("\n")}\n</ol>"
            )
        }
        return chapters
    }

    private fun split(blocks: List<DocBlock>): List<Pair<String?, List<DocBlock>>> {
        val headings = blocks.filterIsInstance<DocBlock.Heading>()
        val level = (1..6).firstOrNull { l -> headings.count { it.level == l } >= 2 }
        val parts = mutableListOf<Pair<String?, MutableList<DocBlock>>>()

        if (level != null) {
            for (b in blocks) {
                val current = parts.lastOrNull()
                if (b is DocBlock.Heading && b.level <= level) {
                    val title = plainInline(b.content).replace(whitespaceRun, " ").trim()
                    // "BAB I" then "PENDAHULUAN" as two heading lines of one level: one chapter.
                    // A book title above the first chapter has another level and stays a title page.
                    val only = current?.second?.singleOrNull()
                    if (current != null && only is DocBlock.Heading && only.level == b.level) {
                        parts[parts.size - 1] = "${current.first}: $title" to current.second.apply { add(b) }
                    } else {
                        parts += title to mutableListOf(b)
                    }
                } else {
                    if (current == null) parts += null as String? to mutableListOf(b) else current.second += b
                }
            }
        } else {
            // shortcut: heading chapters are never cut by size; a 1 MB chapter still opens in common readers
            var size = 0
            for ((i, b) in blocks.withIndex()) {
                val continuesList = b is DocBlock.ListItem && blocks.getOrNull(i - 1) is DocBlock.ListItem
                if (parts.isEmpty() || (size >= CHUNK_CHARS && !continuesList)) {
                    parts += null as String? to mutableListOf()
                    size = 0
                }
                parts.last().second += b
                size += plainBlock(b).length
            }
        }
        return parts
    }

    /** XHTML body markup for [blocks]; note marks link to [notesHref]. */
    fun xhtml(blocks: List<DocBlock>, notesHref: String?): String {
        val out = StringBuilder()
        var i = 0
        while (i < blocks.size) {
            val b = blocks[i]
            if (b is DocBlock.ListItem) {
                var end = i
                while (end < blocks.size && blocks[end] is DocBlock.ListItem) end++
                listXhtml(blocks.subList(i, end).map { it as DocBlock.ListItem }, notesHref, out)
                i = end
                continue
            }
            when (b) {
                is DocBlock.Heading -> {
                    val h = "h${b.level.coerceIn(1, 6)}"
                    out.append("<$h>").append(inlineXhtml(b.content, notesHref)).append("</$h>\n")
                }
                is DocBlock.Paragraph -> out.append("<p>").append(inlineXhtml(b.content, notesHref)).append("</p>\n")
                is DocBlock.Code -> out.append("<pre><code>").append(EpubBuilder.escapeXml(b.text)).append("</code></pre>\n")
                is DocBlock.Quote -> out.append("<blockquote>\n").append(xhtml(b.blocks, notesHref)).append("</blockquote>\n")
                is DocBlock.Rule -> out.append("<hr/>\n")
                is DocBlock.Table -> {
                    val rows = b.rows.filter { it.cells.isNotEmpty() }
                    if (rows.isNotEmpty()) {
                        out.append("<table>\n")
                        for (row in rows) {
                            out.append("<tr>")
                            val tag = if (row.header) "th" else "td"
                            for (cell in row.cells) {
                                out.append('<').append(tag)
                                if (cell.span > 1) out.append(" colspan=\"").append(cell.span).append('"')
                                out.append('>').append(inlineXhtml(cell.content, notesHref)).append("</").append(tag).append('>')
                            }
                            out.append("</tr>\n")
                        }
                        out.append("</table>\n")
                    }
                }
                is DocBlock.ListItem -> Unit // handled above
            }
            i++
        }
        return out.toString()
    }

    /** Flat items with levels into nested lists; a list nested deeper than its parent gets empty items in between. */
    private fun listXhtml(items: List<DocBlock.ListItem>, notesHref: String?, out: StringBuilder) {
        fun tag(ordered: Boolean) = if (ordered) "ol" else "ul"
        val open = ArrayDeque<Boolean>() // one entry per open list; the deepest has an open <li>
        for (item in items) {
            val depth = item.level.coerceIn(0, 9) + 1
            if (open.isNotEmpty() && depth <= open.size) {
                out.append("</li>")
                while (open.size > depth) out.append("</").append(tag(open.removeLast())).append("></li>")
                if (open.last() != item.ordered) out.append("</").append(tag(open.removeLast())).append('>')
            }
            while (open.size < depth) {
                out.append('<').append(tag(item.ordered)).append('>')
                open.addLast(item.ordered)
                if (open.size < depth) out.append("<li>")
            }
            out.append("<li>").append(inlineXhtml(item.content, notesHref))
        }
        out.append("</li>")
        while (open.isNotEmpty()) {
            out.append("</").append(tag(open.removeLast())).append('>')
            if (open.isNotEmpty()) out.append("</li>")
        }
        out.append('\n')
    }

    private fun inlineXhtml(content: List<DocInline>, notesHref: String?): String {
        val out = StringBuilder()
        var i = 0
        while (i < content.size) {
            val run = content[i]
            val href = (run as? DocInline.Text)?.href
            if (href != null) {
                // Neighbouring runs of one link share a single <a>
                out.append("<a href=\"").append(EpubBuilder.escapeXml(href)).append("\">")
                while (i < content.size && (content[i] as? DocInline.Text)?.href == href) {
                    styledXhtml(content[i] as DocInline.Text, out)
                    i++
                }
                out.append("</a>")
                continue
            }
            when (run) {
                is DocInline.Text -> styledXhtml(run, out)
                is DocInline.Picture -> out.append("<img src=\"").append(EpubBuilder.escapeXml(run.src))
                    .append("\" alt=\"").append(EpubBuilder.escapeXml(run.alt)).append("\"/>")
                is DocInline.NoteRef -> {
                    val n = run.number
                    out.append("<sup>")
                    if (notesHref != null) out.append("<a href=\"").append(notesHref).append("#note-").append(n).append("\">$n</a>")
                    else out.append(n)
                    out.append("</sup>")
                }
            }
            i++
        }
        return out.toString()
    }

    private fun styledXhtml(run: DocInline.Text, out: StringBuilder) {
        val s = run.style
        // XHTML 1.1 has no <u> or <s>: spans with CSS classes instead
        val tags = buildList {
            if (s and DocStyle.BOLD != 0) add("b" to "b")
            if (s and DocStyle.ITALIC != 0) add("i" to "i")
            if (s and DocStyle.UNDERLINE != 0) add("span class=\"u\"" to "span")
            if (s and DocStyle.STRIKE != 0) add("span class=\"s\"" to "span")
            if (s and DocStyle.CODE != 0) add("code" to "code")
            if (s and DocStyle.SUP != 0) add("sup" to "sup") else if (s and DocStyle.SUB != 0) add("sub" to "sub")
        }
        tags.forEach { out.append('<').append(it.first).append('>') }
        out.append(run.text.split('\n').joinToString("<br/>") { EpubBuilder.escapeXml(it) })
        tags.asReversed().forEach { out.append("</").append(it.second).append('>') }
    }

    // --- Plain text ---

    fun plainText(book: DocBook, notesTitle: String): String {
        val parts = plainBlocks(book.blocks).toMutableList()
        if (book.notes.isNotEmpty()) {
            parts += notesTitle
            parts += book.notes.mapIndexed { i, note -> "[${i + 1}] ${plainInline(note)}" }.joinToString("\n")
        }
        return parts.joinToString("\n\n")
    }

    /** Each block (a whole list counts as one) as text, ready to join with blank lines. */
    private fun plainBlocks(blocks: List<DocBlock>): List<String> {
        val parts = mutableListOf<String>()
        var i = 0
        while (i < blocks.size) {
            val b = blocks[i]
            if (b is DocBlock.ListItem) {
                var end = i
                while (end < blocks.size && blocks[end] is DocBlock.ListItem) end++
                parts += plainList(blocks.subList(i, end).map { it as DocBlock.ListItem })
                i = end
                continue
            }
            plainBlock(b).takeIf { it.isNotBlank() }?.let { parts += it }
            i++
        }
        return parts
    }

    private fun plainBlock(b: DocBlock): String = when (b) {
        is DocBlock.Heading -> plainInline(b.content)
        is DocBlock.Paragraph -> plainInline(b.content)
        is DocBlock.ListItem -> plainList(listOf(b))
        is DocBlock.Code -> b.text
        is DocBlock.Rule -> "* * *"
        is DocBlock.Quote -> plainBlocks(b.blocks).joinToString("\n\n").lines()
            .joinToString("\n") { if (it.isEmpty()) ">" else "> $it" }
        is DocBlock.Table -> b.rows.joinToString("\n") { row ->
            row.cells.joinToString(" | ") { plainInline(it.content).replace('\n', ' ') }
        }
    }

    private fun plainList(items: List<DocBlock.ListItem>): String {
        val counters = IntArray(10)
        val ordered = BooleanArray(10)
        return items.joinToString("\n") { item ->
            val level = item.level.coerceIn(0, 9)
            for (deeper in level + 1 until 10) counters[deeper] = 0
            if (ordered[level] != item.ordered) counters[level] = 0
            ordered[level] = item.ordered
            val marker = if (item.ordered) "${++counters[level]}." else "•"
            val indent = "  ".repeat(level)
            val pad = " ".repeat(indent.length + marker.length + 1)
            "$indent$marker " + plainInline(item.content).replace("\n", "\n$pad")
        }
    }

    /** Runs as text: a link keeps its address in brackets, a note mark becomes [n]. */
    fun plainInline(content: List<DocInline>): String {
        val out = StringBuilder()
        var i = 0
        while (i < content.size) {
            when (val run = content[i]) {
                is DocInline.Text -> {
                    if (run.href == null) {
                        out.append(run.text)
                    } else {
                        val start = out.length
                        while (i < content.size && (content[i] as? DocInline.Text)?.href == run.href) {
                            out.append((content[i] as DocInline.Text).text)
                            i++
                        }
                        val label = out.substring(start)
                        if (label != run.href && "mailto:$label" != run.href) out.append(" (").append(run.href).append(')')
                        continue
                    }
                }
                is DocInline.Picture -> if (run.alt.isNotBlank()) out.append('[').append(run.alt).append(']')
                is DocInline.NoteRef -> out.append('[').append(run.number).append(']')
            }
            i++
        }
        return out.toString()
    }
}
