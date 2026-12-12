package com.morph.app.core

import com.morph.app.core.DocText.appendText

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6: turns the characters PDFium reports per page into a DocBook with heuristics (no page
 * model, no OCR). Pass 1 ([addPage]) reduces each page to text lines and drops the char array;
 * pass 2 ([build]) looks at the whole document: running heads, body size, headings, paragraphs,
 * lists. Pure JVM, so it is unit-tested with synthetic pages.
 *
 * shortcut: multi-column pages rely on PDFium's text order; there are no images, tables, links or
 * footnotes. Upgrade when real books show columns read across or tables flattened.
 */
class PdfLayout {

    private class Line(
        val content: List<DocInline>, val text: String, val x0: Float, val x1: Float, val y0: Float, val y1: Float,
        val size: Float, val allBold: Boolean
    )

    private class Page(val height: Float, var lines: List<Line>)

    private sealed interface Item {
        class Head(val level: Int, val content: List<DocInline>, val mergeKey: Int) : Item
        class Body(val line: Line) : Item
    }

    private val pages = ArrayList<Page>()

    /** [chars]: pageWidth, pageHeight, then 7 floats per char (see Pdfium.pageChars). */
    fun addPage(chars: FloatArray) {
        val lines = ArrayList<Line>()
        var runs = ArrayList<DocInline>()
        val sizes = HashMap<Float, Int>()
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var allBold = true
        var lastSpace = true
        // Characters of one style are collected and added as one run: a run copy per character is slow
        val pending = StringBuilder()
        var pendingStyle = 0
        fun push() { runs.appendText(pending.toString(), pendingStyle); pending.setLength(0) }

        fun flush() {
            push()
            val content = DocText.trim(runs).map { if (it is DocInline.Text) it.copy(text = resolveSoftHyphens(it.text)) else it }
            val text = DocRenderer.plainInline(content)
            if (sizes.isNotEmpty() && text.isNotEmpty()) {
                val size = sizes.entries.maxWith(compareBy({ it.value }, { it.key })).key
                lines += Line(content, text, x0, x1, y0, y1, size, allBold)
            }
            runs = ArrayList(); sizes.clear()
            x0 = Float.MAX_VALUE; x1 = -Float.MAX_VALUE; y0 = Float.MAX_VALUE; y1 = -Float.MAX_VALUE
            allBold = true; lastSpace = true
        }

        var i = 2
        while (i + 6 < chars.size) {
            var cp = chars[i].toInt()
            val flags = chars[i + 6].toInt()
            when {
                cp == '\n'.code -> { flush(); i += 7; continue }
                cp == '\r'.code -> { i += 7; continue }
                cp == 2 -> cp = 0xAD // PDFium joins a word wrapped at a hyphen into one line and reports the hyphen as U+0002 (resolved in flush)
                cp < 32 || cp == 0xA0 -> cp = ' '.code
            }
            if (!Character.isValidCodePoint(cp)) cp = ' '.code
            val space = Character.isWhitespace(cp) || Character.isSpaceChar(cp)
            if (!(space && lastSpace)) {
                val style = (if (flags and 1 != 0) DocStyle.BOLD else 0) or (if (flags and 2 != 0) DocStyle.ITALIC else 0)
                if (style != pendingStyle) { push(); pendingStyle = style }
                pending.appendCodePoint(cp)
                lastSpace = space
            }
            if (!space) {
                x0 = minOf(x0, chars[i + 1]); x1 = maxOf(x1, chars[i + 3])
                y0 = minOf(y0, chars[i + 2]); y1 = maxOf(y1, chars[i + 4])
                val size = Math.round(chars[i + 5] * 2) / 2f
                sizes.merge(size, 1, Int::plus)
                if (flags and 1 == 0) allBold = false
            }
            i += 7
        }
        flush()
        pages += Page(chars.getOrElse(1) { 0f }, lines)
    }

    fun build(): DocBook {
        dropRunningText()
        val all = pages.flatMap { it.lines }
        if (all.isEmpty()) return DocBook(emptyList())

        val bodySize = commonSize(all)
        val headSizes = all.filter { isSizeHeading(it, bodySize) }.map { Math.round(it.size) }.distinct().sortedDescending()
        val sizeLevels = minOf(headSizes.size, 3)
        val boldLevel = minOf(sizeLevels + 1, 4)

        // Pass 2a: each page's lines as headings (equal-size neighbours merged) and body lines
        val perPage = pages.map { page ->
            val items = ArrayList<Item>()
            page.lines.forEachIndexed { n, line ->
                val prev = items.lastOrNull()
                when {
                    isSizeHeading(line, bodySize) -> {
                        val key = Math.round(line.size)
                        val level = minOf(headSizes.indexOf(key) + 1, 3)
                        if (prev is Item.Head && prev.mergeKey == key) {
                            items[items.size - 1] = Item.Head(level, prev.content + DocInline.Text(" ") + line.content, key)
                        } else {
                            items += Item.Head(level, line.content, key)
                        }
                    }
                    isBoldHeading(line, page.lines.getOrNull(n + 1), bodySize) -> items += Item.Head(boldLevel, line.content, -1)
                    else -> items += Item.Body(line)
                }
            }
            items
        }

        // Typical distance between two body lines of one paragraph
        val steps = ArrayList<Float>()
        for (items in perPage) for (n in 1 until items.size) {
            val a = items[n - 1]; val b = items[n]
            if (a is Item.Body && b is Item.Body && a.line.y0 > b.line.y0) steps += a.line.y0 - b.line.y0
        }
        val medianStep = steps.sorted().getOrNull((steps.size - 1) / 2)

        val blocks = ArrayList<DocBlock>()
        var open: Open? = null
        fun close() {
            open?.let { blocks += it.toBlock() }
            open = null
        }

        for (items in perPage) {
            val bodies = items.filterIsInstance<Item.Body>().map { it.line }
            val rightEdge = bodies.maxOfOrNull { it.x1 } ?: 0f
            val leftEdge = bodies.minOfOrNull { it.x0 } ?: 0f
            var prev: Line? = null
            for (item in items) {
                if (item is Item.Head) {
                    close(); prev = null
                    blocks += DocBlock.Heading(item.level, item.content.map {
                        if (it is DocInline.Text) it.copy(style = it.style and DocStyle.BOLD.inv()) else it
                    })
                    continue
                }
                val line = (item as Item.Body).line
                val marker = listMarker.find(line.text)
                val current = open
                val continues = current != null && marker == null && !startsParagraph(
                    prev, line, current, medianStep, rightEdge, leftEdge
                )
                if (continues) {
                    current.append(line)
                } else {
                    close()
                    open = if (marker != null) {
                        Open(true, marker.groupValues[1].first().isLetterOrDigit(), line, marker.value.length)
                    } else {
                        Open(false, false, line, 0)
                    }
                }
                prev = line
            }
        }
        close()
        return DocBook(blocks)
    }

    private fun startsParagraph(prev: Line?, cur: Line, open: Open, medianStep: Float?, rightEdge: Float, leftEdge: Float): Boolean {
        if (prev == null) {
            // First line of a page (or after a heading): only an unfinished paragraph runs on
            return open.list || open.text.endsWithSentenceEnd() || !cur.text.first().isLowerCase()
        }
        if (medianStep != null && prev.y0 - cur.y0 > 1.4f * medianStep) return true
        if (!open.list && cur.x0 - prev.x0 > cur.size && prev.x0 - leftEdge <= cur.size) return true
        return prev.x1 < rightEdge - 3 * cur.size && prev.text.endsWithSentenceEnd()
    }

    /** Page numbers, then headers/footers that repeat on enough pages. */
    private fun dropRunningText() {
        val bandKeys = HashMap<String, Int>()
        // A chapter heading in the top band must outlive the running heads that repeat its text
        val commonSize = commonSize(pages.flatMap { it.lines })
        for (page in pages) {
            page.lines = page.lines.filter { !(inBand(it, page) && isPageNumber(it.text)) }
            page.lines.filter { inBand(it, page) }.map { key(it.text) }.distinct().forEach { bandKeys.merge(it, 1, Int::plus) }
        }
        for (page in pages) page.lines = page.lines.filter {
            !(inBand(it, page) && (bandKeys[key(it.text)] ?: 0) >= 3 && !isSizeHeading(it, commonSize))
        }
    }

    private fun inBand(line: Line, page: Page) = line.y1 > page.height * 0.92f || line.y0 < page.height * 0.08f

    private fun key(text: String) = text.replace(digit, "#")

    /** Most common line size, weighted by characters. */
    private fun commonSize(lines: List<Line>): Float =
        lines.groupBy { it.size }.maxByOrNull { (_, v) -> v.sumOf { it.text.length } }?.key ?: 0f

    private fun isSizeHeading(line: Line, bodySize: Float) =
        line.size >= 1.2f * bodySize && line.text.length <= 120 && !line.text.endsWith(",")

    private fun isBoldHeading(line: Line, next: Line?, bodySize: Float) =
        line.allBold && Math.abs(line.size - bodySize) <= 0.5f && line.text.length <= 80 &&
            line.text.last() !in ".,;:" && (next == null || !next.allBold)

    private class Open(val list: Boolean, var ordered: Boolean, first: Line, markerLength: Int) {
        val content = ArrayList<DocInline>()
        val sb = StringBuilder()
        val text: String get() = sb.toString()

        init {
            // The marker is plain text at the start of the first run
            var skip = markerLength
            for (run in first.content) {
                if (run !is DocInline.Text) continue
                val t = if (skip >= run.text.length) "" else run.text.substring(skip)
                skip = maxOf(0, skip - run.text.length)
                content.appendText(t, run.style)
            }
            sb.append(DocRenderer.plainInline(content))
        }

        fun append(line: Line) {
            val last = content.lastOrNull() as? DocInline.Text
            val hyphen = sb.length >= 2 && (sb.last() == '-' || sb.last() == '\u00AD') && sb[sb.length - 2].isLetter() &&
                line.text.first().isLowerCase()
            if (hyphen && repeatsWord(line.text)) {
                softToHard() // reduplication keeps its hyphen: anak-anak, sehari-hari
            } else if (hyphen && last != null) {
                content[content.size - 1] = last.copy(text = last.text.dropLast(1))
                if (last.text.length == 1) content.removeAt(content.size - 1)
                sb.setLength(sb.length - 1)
            } else {
                softToHard()
                content.appendText(" ")
                sb.append(' ')
            }
            for (run in line.content) if (run is DocInline.Text) content.appendText(run.text, run.style)
            sb.append(line.text)
        }

        /** The word before the wrapping hyphen and the first word of [next] repeat each other. */
        private fun repeatsWord(next: String): Boolean {
            return repeats(sb.dropLast(1).takeLastWhile { it.isLetter() }.toString(), next.takeWhile { it.isLetter() })
        }

        /** A wrapping hyphen that was not joined is an ordinary one. */
        private fun softToHard() {
            val last = content.lastOrNull() as? DocInline.Text ?: return
            if (last.text.endsWith("\u00AD")) content[content.size - 1] = last.copy(text = last.text.dropLast(1) + "-")
            if (sb.endsWith("\u00AD")) sb.setCharAt(sb.length - 1, '-')
        }

        fun toBlock(): DocBlock {
            softToHard()
            return if (list) DocBlock.ListItem(ordered, 0, content) else DocBlock.Paragraph(content)
        }
    }

    private companion object {
        val digit = Regex("\\d")
        val softBetweenLetters = Regex("(\\p{L}+)\u00AD(\\p{L}+)")

        /** Reduplication (anak-anak, sehari-hari): the word after a wrapping hyphen repeats the one before. */
        fun repeats(fragment: String, word: String) =
            word.isNotEmpty() && (word.startsWith(fragment, true) || fragment.endsWith(word, true))

        /**
         * A wrapped word joined mid-line: reduplication keeps its hyphen, any other word is made whole.
         * Runs once per text run: skip the regex (costly matcher on Android) when there is no soft hyphen.
         */
        fun resolveSoftHyphens(text: String) = if ('\u00AD' !in text) text else softBetweenLetters.replace(text) {
            val (f, w) = it.destructured
            if (repeats(f, w)) "$f-$w" else f + w
        }
        val listMarker = Regex("^([•◦▪●·–\\-*]|\\d{1,3}[.)]|[A-Za-z]\\))\\s+")
        val numberText = Regex(
            "^(?:(?:page|halaman|hal)\\.?\\s*)?(?:\\d+|[ivxlcdm]{1,7})(?:\\s*(?:of|dari|/)\\s*(?:\\d+|[ivxlcdm]{1,7}))?$",
            RegexOption.IGNORE_CASE
        )

        fun isPageNumber(text: String): Boolean =
            text.length <= 20 && numberText.matches(text.trim { it in "-–—. \t" })

        fun String.endsWithSentenceEnd() = isNotEmpty() && last() in ".!?:\"”’)"
    }
}
