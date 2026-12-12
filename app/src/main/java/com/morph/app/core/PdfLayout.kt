package com.morph.app.core

import com.morph.app.core.DocText.appendText
import kotlin.math.abs

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6 / 6.8 / 6.9: turns the characters, pictures and ruled tables PDFium reports per page
 * into a DocBook with heuristics (no OCR). Pass 1 ([addPage]) reduces each page to text lines,
 * kept pictures and tables; pass 2 ([build]) looks at the whole document: running heads, repeated
 * logos, body size, headings, paragraphs, lists, and picture/table placement. Pure JVM, so it is
 * unit-tested.
 *
 * shortcut: multi-column pages rely on PDFium's text order; there are no links or footnotes yet.
 * Upgrade when real books show columns read across.
 */
class PdfLayout {

    private class Line(
        val content: List<DocInline>, val text: String, val x0: Float, val x1: Float, val y0: Float, val y1: Float,
        val size: Float, val allBold: Boolean
    )

    private class PlacedTable(val box: PdfBox, val xs: FloatArray, val table: DocBlock.Table)

    private class Page(
        val height: Float,
        var lines: List<Line>,
        var pictures: List<PdfPicture>,
        val tables: List<PlacedTable>
    )

    private sealed interface Item {
        class Head(
            val level: Int,
            val content: List<DocInline>,
            val mergeKey: Int,
            val x0: Float,
            val x1: Float,
            val y0: Float,
            val y1: Float
        ) : Item
        class Body(val line: Line) : Item
        class Pic(val pic: PdfPicture) : Item
        class Tab(val box: PdfBox, val xs: FloatArray, val table: DocBlock.Table) : Item
    }

    private val pages = ArrayList<Page>()

    /** Populated after [build]: distinct pictures referenced by the book, in reading order. */
    var pictures: List<PdfPicture> = emptyList()
        private set

    /** [chars]: pageWidth, pageHeight, then 7 floats per char (see Pdfium.pageChars). */
    fun addPage(
        chars: FloatArray,
        pictures: List<PdfPicture> = emptyList(),
        grids: List<PdfGrid> = emptyList()
    ) {
        val charCount = maxOf(0, (chars.size - 2) / 7)
        val tables = ArrayList<PlacedTable>()
        var skipMask: BooleanArray? = null

        if (charCount > 0) {
            val crops = if (pictures.any { it.crop }) pictures.filter { it.crop } else emptyList()
            if (crops.isNotEmpty()) {
                val mask = BooleanArray(charCount)
                for (ord in 0 until charCount) {
                    val i = 2 + ord * 7
                    val cp = chars[i].toInt()
                    if (cp == '\n'.code || cp == '\r'.code) continue
                    val cx = (chars[i + 1] + chars[i + 3]) / 2f
                    val cy = (chars[i + 2] + chars[i + 4]) / 2f
                    for (c in crops) {
                        val b = c.box
                        if (cx in b.left..b.right && cy in b.bottom..b.top) {
                            mask[ord] = true
                            break
                        }
                    }
                }
                skipMask = mask
            }

            if (grids.isNotEmpty()) {
                val mask = skipMask ?: BooleanArray(charCount)
                acceptGrids(chars, charCount, grids, mask, tables)
                val alignedGrids = PdfTables.aligned(chars) { ord -> mask[ord] }
                if (alignedGrids.isNotEmpty()) acceptGrids(chars, charCount, alignedGrids, mask, tables)
                skipMask = mask
            } else if (skipMask != null) {
                val mask = skipMask
                val alignedGrids = PdfTables.aligned(chars) { ord -> mask[ord] }
                if (alignedGrids.isNotEmpty()) acceptGrids(chars, charCount, alignedGrids, mask, tables)
            } else {
                val alignedGrids = PdfTables.aligned(chars, NO_SKIP)
                if (alignedGrids.isNotEmpty()) {
                    val mask = BooleanArray(charCount)
                    acceptGrids(chars, charCount, alignedGrids, mask, tables)
                    skipMask = mask
                }
            }
        }

        val lines = extractLines(chars, indices = null, skip = skipMask, splitByPos = false)
        pages += Page(chars.getOrElse(1) { 0f }, lines, pictures, tables)
    }

    private fun acceptGrids(
        chars: FloatArray,
        charCount: Int,
        grids: List<PdfGrid>,
        inAcceptedTable: BooleanArray,
        tables: MutableList<PlacedTable>
    ) {
        val gridCells = Array(grids.size) { g ->
            val count = (grids[g].xs.size - 1) * (grids[g].ys.size - 1)
            Array(maxOf(0, count)) { ArrayList<Int>() }
        }
        for (ord in 0 until charCount) {
            if (inAcceptedTable[ord]) continue
            val i = 2 + ord * 7
            val cp = chars[i].toInt()
            if (cp == '\n'.code || cp == '\r'.code) continue
            val cx = (chars[i + 1] + chars[i + 3]) / 2f
            val cy = (chars[i + 2] + chars[i + 4]) / 2f
            for (g in grids.indices) {
                val cellIdx = grids[g].cellAt(cx, cy)
                if (cellIdx >= 0) {
                    gridCells[g][cellIdx] += ord
                    break
                }
            }
        }
        for (g in grids.indices) {
            val grid = grids[g]
            val cellsForGrid = gridCells[g]
            val cellContents = cellsForGrid.map { ords ->
                val cellLines = extractLines(chars, indices = ords, skip = null, splitByPos = true)
                if (cellLines.isEmpty()) {
                    emptyList()
                } else {
                    val sorted = cellLines.sortedWith(
                        compareByDescending<Line> { (it.y0 + it.y1) / 2f }.thenBy { it.x0 }
                    )
                    val open = Open(false, false, sorted[0], 0)
                    for (k in 1 until sorted.size) open.append(sorted[k])
                    open.toContent()
                }
            }
            val table = PdfTables.table(grid, cellContents)
            if (table != null) {
                tables += PlacedTable(grid.box, grid.xs, table)
                for (ords in cellsForGrid) {
                    for (ord in ords) inAcceptedTable[ord] = true
                }
            }
        }
    }

    private fun extractLines(
        chars: FloatArray,
        indices: List<Int>?,
        skip: BooleanArray?,
        splitByPos: Boolean
    ): List<Line> {
        val lines = ArrayList<Line>()
        var runs = ArrayList<DocInline>()
        val sizes = HashMap<Float, Int>()
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var allBold = true
        var lastSpace = true
        var hasPrev = false
        var prevCy = 0f
        var prevR = 0f
        var prevSize = 0f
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
            allBold = true; lastSpace = true; hasPrev = false
        }

        val count = if (indices != null) indices.size else maxOf(0, (chars.size - 2) / 7)
        for (pos in 0 until count) {
            val ord = if (indices != null) indices[pos] else pos
            if (skip != null && skip[ord]) continue
            val i = 2 + ord * 7
            var cp = chars[i].toInt()
            val flags = chars[i + 6].toInt()
            when {
                cp == '\n'.code -> { flush(); continue }
                cp == '\r'.code -> continue
                cp == 2 -> cp = 0xAD // PDFium joins a word wrapped at a hyphen into one line and reports the hyphen as U+0002 (resolved in flush)
                cp < 32 || cp == 0xA0 -> cp = ' '.code
            }
            if (!Character.isValidCodePoint(cp)) cp = ' '.code
            val space = Character.isWhitespace(cp) || Character.isSpaceChar(cp)

            val cl = chars[i + 1]
            val cb = chars[i + 2]
            val cr = chars[i + 3]
            val ct = chars[i + 4]
            val cSize = chars[i + 5]
            val cy = (cb + ct) / 2f

            if (splitByPos && !space) {
                if (hasPrev && abs(cy - prevCy) > 0.5f * maxOf(cSize, prevSize)) {
                    flush()
                } else if (hasPrev && !lastSpace && cl - prevR > 0.25f * maxOf(cSize, 1f)) {
                    if (pendingStyle != 0) { push(); pendingStyle = 0 }
                    pending.append(' ')
                    lastSpace = true
                }
            }

            if (!(space && lastSpace)) {
                val style = (if (flags and 1 != 0) DocStyle.BOLD else 0) or (if (flags and 2 != 0) DocStyle.ITALIC else 0)
                if (style != pendingStyle) { push(); pendingStyle = style }
                pending.appendCodePoint(cp)
                lastSpace = space
            }
            if (!space) {
                x0 = minOf(x0, cl); x1 = maxOf(x1, cr)
                y0 = minOf(y0, cb); y1 = maxOf(y1, ct)
                val size = Math.round(cSize * 2) / 2f
                sizes.merge(size, 1, Int::plus)
                if (flags and 1 == 0) allBold = false
                prevCy = cy
                prevR = cr
                prevSize = cSize
                hasPrev = true
            }
        }
        flush()
        return lines
    }

    fun build(): DocBook {
        dropRunningText()
        dropRepeatedPictures()
        val all = pages.flatMap { it.lines }
        if (all.isEmpty() && pages.all { it.pictures.isEmpty() && it.tables.isEmpty() }) {
            pictures = emptyList()
            return DocBook(emptyList())
        }

        val bodySize = commonSize(all)
        val headSizes = all.filter { isSizeHeading(it, bodySize) }.map { Math.round(it.size) }.distinct().sortedDescending()
        val sizeLevels = minOf(headSizes.size, 3)
        val boldLevel = minOf(sizeLevels + 1, 4)

        val bodySteps = ArrayList<Float>()
        for (page in pages) {
            for (n in 1 until page.lines.size) {
                val p = page.lines[n - 1]
                val c = page.lines[n]
                if (abs(p.size - bodySize) <= 0.5f && abs(c.size - bodySize) <= 0.5f && p.y0 > c.y0) {
                    bodySteps += p.y0 - c.y0
                }
            }
        }
        val lineStep = bodySteps.sorted().getOrNull((bodySteps.size - 1) / 2)

        // Pass 2a: each page's lines as headings (equal-size neighbours merged) and body lines, then place pictures
        val perPage = pages.map { page ->
            val items = ArrayList<Item>()
            page.lines.forEachIndexed { n, line ->
                val prev = items.lastOrNull()
                when {
                    isSizeHeading(line, bodySize) -> {
                        val key = Math.round(line.size)
                        val level = minOf(headSizes.indexOf(key) + 1, 3)
                        if (prev is Item.Head && prev.mergeKey == key) {
                            items[items.size - 1] = Item.Head(
                                level,
                                prev.content + DocInline.Text(" ") + line.content,
                                key,
                                minOf(prev.x0, line.x0),
                                maxOf(prev.x1, line.x1),
                                minOf(prev.y0, line.y0),
                                maxOf(prev.y1, line.y1)
                            )
                        } else {
                            items += Item.Head(level, line.content, key, line.x0, line.x1, line.y0, line.y1)
                        }
                    }
                    isBoldHeading(line, page.lines.getOrNull(n + 1), bodySize, lineStep) -> {
                        items += Item.Head(boldLevel, line.content, -1, line.x0, line.x1, line.y0, line.y1)
                    }
                    else -> items += Item.Body(line)
                }
            }
            val floats = ArrayList<Item>(page.pictures.size + page.tables.size)
            page.pictures.forEach { floats += Item.Pic(it) }
            page.tables.forEach { floats += Item.Tab(it.box, it.xs, it.table) }
            placeFloats(items, floats).toMutableList()
        }

        var prevItems: MutableList<Item>? = null
        for (items in perPage) {
            if (items.isEmpty()) continue
            val prev = prevItems
            if (prev != null) {
                val last = prev.lastOrNull()
                val first = items.firstOrNull()
                if (last is Item.Tab && first is Item.Tab) {
                    val merged = joinTables(last.table, last.xs, first.table, first.xs)
                    if (merged != null) {
                        prev[prev.size - 1] = Item.Tab(last.box, last.xs, merged)
                        items.removeAt(0)
                    }
                }
            }
            if (items.isNotEmpty()) prevItems = items
        }

        // Typical distance between two body lines of one paragraph
        val steps = ArrayList<Float>()
        for (items in perPage) for (n in 1 until items.size) {
            val a = items[n - 1]; val b = items[n]
            if (a is Item.Body && b is Item.Body && a.line.y0 > b.line.y0) steps += a.line.y0 - b.line.y0
        }
        val medianStep = steps.sorted().getOrNull((steps.size - 1) / 2)

        val blocks = ArrayList<DocBlock>()
        val emittedPics = ArrayList<PdfPicture>()
        val pendingFloats = ArrayList<Item>()
        var open: Open? = null

        fun emitFloat(item: Item) {
            when (item) {
                is Item.Pic -> {
                    emittedPics += item.pic
                    blocks += DocBlock.Paragraph(listOf(DocInline.Picture(item.pic.href, "")))
                }
                is Item.Tab -> blocks += item.table
                else -> Unit
            }
        }

        fun close() {
            open?.let { blocks += it.toBlock() }
            open = null
            if (pendingFloats.isNotEmpty()) {
                pendingFloats.forEach(::emitFloat)
                pendingFloats.clear()
            }
        }

        for (items in perPage) {
            val bodies = items.filterIsInstance<Item.Body>().map { it.line }
            val rightEdge = bodies.maxOfOrNull { it.x1 } ?: 0f
            val leftEdge = bodies.minOfOrNull { it.x0 } ?: 0f
            var prev: Line? = null
            for (item in items) {
                when (item) {
                    is Item.Pic, is Item.Tab -> {
                        if (open != null) pendingFloats += item else emitFloat(item)
                    }
                    is Item.Head -> {
                        close(); prev = null
                        blocks += DocBlock.Heading(item.level, item.content.map {
                            if (it is DocInline.Text) it.copy(style = it.style and DocStyle.BOLD.inv()) else it
                        })
                    }
                    is Item.Body -> {
                        val line = item.line
                        val rawMarker = listMarker.find(line.text)
                        val current = open
                        val markerNum = rawMarker?.groupValues?.get(1)?.trimEnd('.', ')')?.toIntOrNull()
                        val marker = if (rawMarker != null && current != null && current.list && markerNum != null) {
                            val indented = line.x0 - current.firstX0 > line.size
                            val seqBreak = current.ordered && current.listNumber != null &&
                                markerNum != current.listNumber + 1 && markerNum != 1 &&
                                !current.text.endsWithSentenceEnd()
                            if ((indented && markerNum != 1) || seqBreak) null else rawMarker
                        } else {
                            rawMarker
                        }
                        val continues = current != null && marker == null && !startsParagraph(
                            prev, line, current, medianStep, rightEdge, leftEdge, pendingFloats.isNotEmpty()
                        )
                        if (continues) {
                            current.append(line)
                        } else {
                            close()
                            open = if (marker != null) {
                                Open(true, marker.groupValues[1].first().isLetterOrDigit(), line, marker.value.length, markerNum)
                            } else {
                                Open(false, false, line, 0)
                            }
                        }
                        prev = line
                    }
                }
            }
        }
        close()
        pictures = emittedPics.distinctBy { it.href }
        return DocBook(blocks)
    }

    private fun floatBox(item: Item): PdfBox = when (item) {
        is Item.Pic -> item.pic.box
        is Item.Tab -> item.box
        else -> error("Not a float item")
    }

    private fun placeFloats(textItems: List<Item>, floats: List<Item>): List<Item> {
        if (floats.isEmpty()) return textItems
        val sorted = floats.sortedWith(
            compareByDescending<Item> { floatBox(it).top }.thenBy { floatBox(it).left }
        )
        if (textItems.isEmpty()) return sorted
        val slots = Array(textItems.size + 1) { ArrayList<Item>() }
        for (f in sorted) {
            val box = floatBox(f)
            val pCy = (box.bottom + box.top) / 2f
            var slot = -1
            for (k in textItems.indices.reversed()) {
                val t = textItems[k]
                if (overlapsX(box, t) && centerY(t) >= pCy) {
                    slot = k + 1
                    break
                }
            }
            if (slot < 0) {
                for (k in textItems.indices) {
                    val t = textItems[k]
                    if (overlapsX(box, t) && centerY(t) < pCy) {
                        slot = k
                        break
                    }
                }
            }
            if (slot < 0) {
                slot = textItems.indexOfFirst { centerY(it) < pCy }.let { if (it < 0) textItems.size else it }
            }
            slots[slot] += f
        }
        val out = ArrayList<Item>(textItems.size + floats.size)
        for (k in textItems.indices) {
            slots[k].forEach { out += it }
            out += textItems[k]
        }
        slots[textItems.size].forEach { out += it }
        return out
    }

    private fun overlapsX(box: PdfBox, item: Item): Boolean {
        val (ix0, ix1) = when (item) {
            is Item.Head -> item.x0 to item.x1
            is Item.Body -> item.line.x0 to item.line.x1
            is Item.Pic -> item.pic.box.left to item.pic.box.right
            is Item.Tab -> item.box.left to item.box.right
        }
        return minOf(box.right, ix1) > maxOf(box.left, ix0)
    }

    private fun centerY(item: Item): Float = when (item) {
        is Item.Head -> (item.y0 + item.y1) / 2f
        is Item.Body -> (item.line.y0 + item.line.y1) / 2f
        is Item.Pic -> (item.pic.box.bottom + item.pic.box.top) / 2f
        is Item.Tab -> (item.box.bottom + item.box.top) / 2f
    }

    private fun startsParagraph(
        prev: Line?,
        cur: Line,
        open: Open,
        medianStep: Float?,
        rightEdge: Float,
        leftEdge: Float,
        afterPendingPic: Boolean
    ): Boolean {
        if (prev == null) {
            // First line of a page (or after a heading): only an unfinished paragraph runs on
            return open.list || open.text.endsWithSentenceEnd() || !cur.text.first().isLowerCase()
        }
        val indent = !open.list && cur.x0 - prev.x0 > cur.size && prev.x0 - leftEdge <= cur.size
        if (afterPendingPic) {
            return open.list || open.text.endsWithSentenceEnd() || !cur.text.first().isLowerCase() || indent
        }
        val step = medianStep ?: (cur.size * 1.3f)
        if (prev.y0 - cur.y0 > 1.4f * step) return true
        if (indent) return true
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

    /** Logos repeated in the top/bottom band (>=3 pages) or at the same place (>=3 pages and >=half of pages). */
    private fun dropRepeatedPictures() {
        val bandPages = HashMap<Long, MutableSet<Int>>()
        val byHash = HashMap<Long, MutableList<Pair<Int, PdfPicture>>>()
        pages.forEachIndexed { pageIdx, page ->
            for (pic in page.pictures) {
                val cy = (pic.box.bottom + pic.box.top) / 2f
                if (page.height > 0f && (cy > page.height * 0.92f || cy < page.height * 0.08f)) {
                    bandPages.getOrPut(pic.hash) { HashSet() } += pageIdx
                }
                byHash.getOrPut(pic.hash) { ArrayList() } += pageIdx to pic
            }
        }
        pages.forEachIndexed { pageIdx, page ->
            page.pictures = page.pictures.filter { pic ->
                val cy = (pic.box.bottom + pic.box.top) / 2f
                val cx = (pic.box.left + pic.box.right) / 2f
                val inBand = page.height > 0f && (cy > page.height * 0.92f || cy < page.height * 0.08f)
                if (inBand && (bandPages[pic.hash]?.size ?: 0) >= 3) return@filter false
                val samePlacePages = byHash[pic.hash]?.asSequence()
                    ?.filter { (_, other) ->
                        val ocx = (other.box.left + other.box.right) / 2f
                        val ocy = (other.box.bottom + other.box.top) / 2f
                        abs(cx - ocx) <= 4f && abs(cy - ocy) <= 4f
                    }
                    ?.map { it.first }
                    ?.distinct()
                    ?.count() ?: 0
                !(samePlacePages >= 3 && samePlacePages * 2 >= pages.size)
            }
        }
    }

    private fun inBand(line: Line, page: Page) = line.y1 > page.height * 0.92f || line.y0 < page.height * 0.08f

    private fun key(text: String) = text.replace(digit, "#")

    /** Most common line size, weighted by characters. */
    private fun commonSize(lines: List<Line>): Float =
        lines.groupBy { it.size }.maxByOrNull { (_, v) -> v.sumOf { it.text.length } }?.key ?: 0f

    private fun isSizeHeading(line: Line, bodySize: Float) =
        line.size >= 1.2f * bodySize && line.text.length <= 120 && !line.text.endsWith(",")

    private fun isBoldHeading(line: Line, next: Line?, bodySize: Float, lineStep: Float?): Boolean {
        if (!line.allBold || abs(line.size - bodySize) > 0.5f || line.text.length > 80 || line.text.last() in ".,;:") {
            return false
        }
        if (next == null || !next.allBold) return true
        if (lineStep != null && line.y0 - next.y0 > 1.25f * lineStep) return true
        return subSectionPrefix.containsMatchIn(next.text)
    }

    private class Open(
        val list: Boolean,
        var ordered: Boolean,
        first: Line,
        markerLength: Int,
        val listNumber: Int? = null
    ) {
        val firstX0: Float = first.x0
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

        fun toContent(): List<DocInline> {
            softToHard()
            return content
        }

        fun toBlock(): DocBlock {
            val c = toContent()
            return if (list) DocBlock.ListItem(ordered, 0, c) else DocBlock.Paragraph(c)
        }
    }

    internal companion object {
        private val NO_SKIP: (Int) -> Boolean = { false }
        private val digit = Regex("\\d")
        private val softBetweenLetters = Regex("(\\p{L}+)\u00AD(\\p{L}+)")
        private val subSectionPrefix = Regex("^\\d+\\.\\d+\\.?\\s+")

        /** Reduplication (anak-anak, sehari-hari): the word after a wrapping hyphen repeats the one before. */
        private fun repeats(fragment: String, word: String) =
            word.isNotEmpty() && (word.startsWith(fragment, true) || fragment.endsWith(word, true))

        /**
         * A wrapped word joined mid-line: reduplication keeps its hyphen, any other word is made whole.
         * Runs once per text run: skip the regex (costly matcher on Android) when there is no soft hyphen.
         */
        private fun resolveSoftHyphens(text: String) = if ('\u00AD' !in text) text else softBetweenLetters.replace(text) {
            val (f, w) = it.destructured
            if (repeats(f, w)) "$f-$w" else f + w
        }
        val listMarker = Regex("^([•◦▪●·–\\-*]|\\d{1,3}[.)]|[A-Za-z]\\))\\s+")
        private val numberText = Regex(
            "^(?:(?:page|halaman|hal)\\.?\\s*)?(?:\\d+|[ivxlcdm]{1,7})(?:\\s*(?:of|dari|/)\\s*(?:\\d+|[ivxlcdm]{1,7}))?$",
            RegexOption.IGNORE_CASE
        )

        private fun isPageNumber(text: String): Boolean =
            text.length <= 20 && numberText.matches(text.trim { it in "-–—. \t" })

        private fun String.endsWithSentenceEnd() = isNotEmpty() && last() in ".!?:\"”’)"

        /** Joins two tables across a page break when column count and inner [xs] match within 4 pt. */
        internal fun joinTables(
            first: DocBlock.Table,
            firstXs: FloatArray,
            next: DocBlock.Table,
            nextXs: FloatArray
        ): DocBlock.Table? {
            if (firstXs.size != nextXs.size || firstXs.size < 3) return null
            for (k in 1 until firstXs.size - 1) {
                if (abs(firstXs[k] - nextXs[k]) > 4f) return null
            }
            if (next.rows.isEmpty()) return first
            val sameHeader = first.rows.isNotEmpty() &&
                first.rows[0].cells.size == next.rows[0].cells.size &&
                first.rows[0].cells.indices.all { c ->
                    first.rows[0].cells[c].span == next.rows[0].cells[c].span &&
                        DocRenderer.plainInline(first.rows[0].cells[c].content).trim() ==
                        DocRenderer.plainInline(next.rows[0].cells[c].content).trim()
                }
            val startRow = if (sameHeader) 1 else 0
            val tail = next.rows.drop(startRow).map { it.copy(header = false) }
            return DocBlock.Table(first.rows + tail)
        }
    }
}
