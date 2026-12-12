package com.morph.app.core

import com.morph.app.core.DocText.appendText
import kotlin.math.abs

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

class PdfRule(val horizontal: Boolean, val pos: Float, val from: Float, val to: Float)

/** xs ascending, ys descending. rightEdge[r][c] / bottomEdge[r][c]: is there a line on that side of the cell. */
class PdfGrid(
    val xs: FloatArray,
    val ys: FloatArray,
    val rightEdge: Array<BooleanArray>,
    val bottomEdge: Array<BooleanArray>,
    val hasNestedGrid: Boolean = false
) {
    val box: PdfBox = if (xs.isNotEmpty() && ys.isNotEmpty()) {
        PdfBox(xs.first(), ys.last(), xs.last(), ys.first())
    } else {
        PdfBox(0f, 0f, 0f, 0f)
    }

    val tooComplex: Boolean
        get() = hasNestedGrid || computeTooComplex()

    private fun computeTooComplex(): Boolean {
        val rows = ys.size - 1
        val cols = xs.size - 1
        if (rows <= 0 || cols <= 0) return false
        val total = rows * cols

        var vMerged = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if ((r > 0 && !bottomEdge[r - 1][c]) || (r < rows - 1 && !bottomEdge[r][c])) {
                    vMerged++
                }
            }
        }
        if (vMerged * 10 > total * 3) return true

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        for (start in 0 until total) {
            if (visited[start]) continue
            visited[start] = true
            var head = 0
            var tail = 0
            queue[tail++] = start
            var minR = start / cols
            var maxR = minR
            var minC = start % cols
            var maxC = minC
            while (head < tail) {
                val cur = queue[head++]
                val r = cur / cols
                val c = cur % cols
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (c < minC) minC = c
                if (c > maxC) maxC = c
                if (c + 1 < cols && !rightEdge[r][c]) {
                    val n = cur + 1
                    if (!visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
                if (c > 0 && !rightEdge[r][c - 1]) {
                    val n = cur - 1
                    if (!visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
                if (r + 1 < rows && !bottomEdge[r][c]) {
                    val n = cur + cols
                    if (!visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
                if (r > 0 && !bottomEdge[r - 1][c]) {
                    val n = cur - cols
                    if (!visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
            }
            if (tail == 1) continue
            if (tail != (maxR - minR + 1) * (maxC - minC + 1)) return true
            for (rr in minR..maxR) {
                for (cc in minC..maxC) {
                    if (cc < maxC && rightEdge[rr][cc]) return true
                    if (rr < maxR && bottomEdge[rr][cc]) return true
                }
            }
        }
        return false
    }

    fun cellAt(x: Float, y: Float): Int {
        val rows = ys.size - 1
        val cols = xs.size - 1
        if (rows <= 0 || cols <= 0) return -1
        if (x < xs[0] || x > xs[cols] || y > ys[0] || y < ys[rows]) return -1

        var col = -1
        for (c in 0 until cols) {
            if (x >= xs[c] && (x < xs[c + 1] || (c == cols - 1 && x <= xs[c + 1]))) {
                col = c
                break
            }
        }
        if (col < 0) return -1

        var row = -1
        for (r in 0 until rows) {
            if (y <= ys[r] && (y > ys[r + 1] || (r == rows - 1 && y >= ys[r + 1]))) {
                row = r
                break
            }
        }
        return if (row < 0) -1 else row * cols + col
    }
}

/**
 * PBI 6.9: converts native [Pdfium.RULE] records into snapped [PdfGrid]s and [DocBlock.Table]s.
 * Pure JVM so all grid and merge heuristics are unit-tested.
 */
object PdfTables {

    private const val MAX_RULE_THICKNESS = 3f
    private const val MIN_RULE_LENGTH = 8f
    private const val SNAP_TOL = 2f
    private const val JOIN_GAP = 3f
    private const val TOUCH_TOL = 3f
    private const val EDGE_COVERAGE = 0.80f

    fun rules(objects: DoubleArray): List<PdfRule> {
        if (objects.size < 5) return emptyList()
        val pageL = objects[0].toFloat()
        val pageB = objects[1].toFloat()
        val pageR = objects[2].toFloat()
        val pageT = objects[3].toFloat()
        val hasPage = pageR > pageL && pageT > pageB

        val out = ArrayList<PdfRule>()
        var i = 5
        while (i + 7 < objects.size) {
            if (objects[i].toInt() == Pdfium.RULE) {
                val x0 = objects[i + 1].toFloat()
                val y0 = objects[i + 2].toFloat()
                val x1 = objects[i + 3].toFloat()
                val y1 = objects[i + 4].toFloat()
                val l = minOf(x0, x1)
                val r = maxOf(x0, x1)
                val b = minOf(y0, y1)
                val t = maxOf(y0, y1)
                if (!hasPage || (r > pageL && l < pageR && t > pageB && b < pageT)) {
                    val w = r - l
                    val h = t - b
                    if (h <= MAX_RULE_THICKNESS && w >= MIN_RULE_LENGTH) {
                        out += PdfRule(true, (b + t) / 2f, l, r)
                    } else if (w <= MAX_RULE_THICKNESS && h >= MIN_RULE_LENGTH) {
                        out += PdfRule(false, (l + r) / 2f, b, t)
                    }
                }
            }
            i += 8
        }
        return out
    }

    fun grids(rules: List<PdfRule>): List<PdfGrid> {
        if (rules.isEmpty()) return emptyList()
        val merged = snapAndMerge(rules.filter { it.horizontal }, horizontal = true) +
            snapAndMerge(rules.filter { !it.horizontal }, horizontal = false)
        if (merged.isEmpty()) return emptyList()

        val visited = BooleanArray(merged.size)
        val grids = ArrayList<PdfGrid>()
        val queue = ArrayDeque<Int>()
        for (start in merged.indices) {
            if (visited[start]) continue
            visited[start] = true
            queue.addLast(start)
            val comp = ArrayList<PdfRule>()
            while (queue.isNotEmpty()) {
                val curIdx = queue.removeFirst()
                val cur = merged[curIdx]
                comp += cur
                for (otherIdx in merged.indices) {
                    if (!visited[otherIdx] && touches(cur, merged[otherIdx])) {
                        visited[otherIdx] = true
                        queue.addLast(otherIdx)
                    }
                }
            }
            buildGrid(comp)?.let { grids += it }
        }
        if (grids.size > 1) {
            val nested = BooleanArray(grids.size)
            val dropped = BooleanArray(grids.size)
            for (i in grids.indices) {
                val inner = grids[i]
                val innerArea = inner.box.width * inner.box.height
                for (j in grids.indices) {
                    if (i == j) continue
                    val outer = grids[j]
                    val outerArea = outer.box.width * outer.box.height
                    if (innerArea < outerArea &&
                        inner.box.left >= outer.box.left - SNAP_TOL &&
                        inner.box.right <= outer.box.right + SNAP_TOL &&
                        inner.box.bottom >= outer.box.bottom - SNAP_TOL &&
                        inner.box.top <= outer.box.top + SNAP_TOL
                    ) {
                        nested[j] = true
                        dropped[i] = true
                    }
                }
            }
            val filtered = ArrayList<PdfGrid>(grids.size)
            for (i in grids.indices) {
                if (dropped[i]) continue
                val g = grids[i]
                filtered += if (nested[i]) PdfGrid(g.xs, g.ys, g.rightEdge, g.bottomEdge, hasNestedGrid = true) else g
            }
            filtered.sortWith(compareByDescending<PdfGrid> { it.box.top }.thenBy { it.box.left })
            return filtered
        }
        grids.sortWith(compareByDescending<PdfGrid> { it.box.top }.thenBy { it.box.left })
        return grids
    }

    private fun snapAndMerge(rules: List<PdfRule>, horizontal: Boolean): List<PdfRule> {
        if (rules.isEmpty()) return emptyList()
        val sorted = rules.sortedBy { it.pos }
        val out = ArrayList<PdfRule>()
        var start = 0
        while (start < sorted.size) {
            val anchor = sorted[start].pos
            var end = start + 1
            var sum = anchor
            while (end < sorted.size && sorted[end].pos - anchor <= SNAP_TOL) {
                sum += sorted[end].pos
                end++
            }
            val snappedPos = sum / (end - start)
            val segs = sorted.subList(start, end).sortedWith(compareBy<PdfRule> { it.from }.thenBy { it.to })
            var curFrom = segs[0].from
            var curTo = segs[0].to
            for (k in 1 until segs.size) {
                val s = segs[k]
                if (s.from <= curTo + JOIN_GAP) {
                    curTo = maxOf(curTo, s.to)
                } else {
                    out += PdfRule(horizontal, snappedPos, curFrom, curTo)
                    curFrom = s.from
                    curTo = s.to
                }
            }
            out += PdfRule(horizontal, snappedPos, curFrom, curTo)
            start = end
        }
        return out
    }

    private fun touches(a: PdfRule, b: PdfRule): Boolean {
        if (a.horizontal != b.horizontal) {
            val h = if (a.horizontal) a else b
            val v = if (a.horizontal) b else a
            return v.pos in (h.from - TOUCH_TOL)..(h.to + TOUCH_TOL) &&
                h.pos in (v.from - TOUCH_TOL)..(v.to + TOUCH_TOL)
        }
        return abs(a.pos - b.pos) <= TOUCH_TOL && minOf(a.to, b.to) >= maxOf(a.from, b.from) - TOUCH_TOL
    }

    private fun buildGrid(comp: List<PdfRule>): PdfGrid? {
        val vByX = HashMap<Float, MutableList<PdfRule>>()
        val hByY = HashMap<Float, MutableList<PdfRule>>()
        for (r in comp) {
            if (r.horizontal) hByY.getOrPut(r.pos) { ArrayList() } += r
            else vByX.getOrPut(r.pos) { ArrayList() } += r
        }
        val xs = vByX.keys.sorted().toFloatArray()
        val ys = hByY.keys.sortedDescending().toFloatArray()
        if (xs.size < 3 || ys.size < 3) return null

        val rows = ys.size - 1
        val cols = xs.size - 1
        val rightEdge = Array(rows) { BooleanArray(cols) }
        val bottomEdge = Array(rows) { BooleanArray(cols) }
        for (r in 0 until rows) {
            val yTop = ys[r]
            val yBot = ys[r + 1]
            for (c in 0 until cols) {
                rightEdge[r][c] = coverage(vByX[xs[c + 1]], yBot, yTop) >= EDGE_COVERAGE
                bottomEdge[r][c] = coverage(hByY[ys[r + 1]], xs[c], xs[c + 1]) >= EDGE_COVERAGE
            }
        }
        return PdfGrid(xs, ys, rightEdge, bottomEdge)
    }

    private fun coverage(rules: List<PdfRule>?, start: Float, end: Float): Float {
        val len = end - start
        if (rules.isNullOrEmpty() || len <= 0f) return 0f
        val clipped = rules.mapNotNull { r ->
            val a = maxOf(start, r.from)
            val b = minOf(end, r.to)
            if (b > a) a to b else null
        }.sortedBy { it.first }
        if (clipped.isEmpty()) return 0f

        var covered = 0f
        var curA = clipped[0].first
        var curB = clipped[0].second
        for (k in 1 until clipped.size) {
            val (a, b) = clipped[k]
            if (a <= curB) {
                curB = maxOf(curB, b)
            } else {
                covered += curB - curA
                curA = a
                curB = b
            }
        }
        covered += curB - curA
        return covered / len
    }

    /** [cells] by cellAt index. Null when it isn't really a table. */
    fun table(grid: PdfGrid, cells: List<List<DocInline>>): DocBlock.Table? {
        val rows = grid.ys.size - 1
        val cols = grid.xs.size - 1
        if (rows < 2 || cols < 2) return null

        val runs = Array(rows) { r ->
            Array(cols) { c ->
                val idx = r * cols + c
                val src = cells.getOrNull(idx) ?: emptyList()
                ArrayList(src)
            }
        }

        // Vertical merge first: text stays in the top cell of a merged span, lower cells stay empty.
        for (c in 0 until cols) {
            var anchor = 0
            for (r in 0 until rows) {
                if (r > anchor && runs[r][c].isNotEmpty()) {
                    appendCellRuns(runs[anchor][c], runs[r][c])
                    runs[r][c].clear()
                }
                if (r < rows - 1 && grid.bottomEdge[r][c]) {
                    anchor = r + 1
                }
            }
        }

        // Horizontal merge second: missing right edge merges into the cell on the left (span).
        val rawRows = ArrayList<List<Pair<Int, DocCell>>>(rows)
        for (r in 0 until rows) {
            val rowCells = ArrayList<Pair<Int, DocCell>>()
            var c = 0
            while (c < cols) {
                val merged = ArrayList(runs[r][c])
                var span = 1
                while (c + span < cols && !grid.rightEdge[r][c + span - 1]) {
                    appendCellRuns(merged, runs[r][c + span])
                    span++
                }
                rowCells += c to DocCell(DocText.trim(merged), span)
                c += span
            }
            if (rowCells.any { !DocText.isBlank(it.second.content) }) {
                rawRows += rowCells
            }
        }

        if (rawRows.size < 2) return null
        val nonEmptyCols = BooleanArray(cols)
        var totalChars = 0
        var maxCellChars = 0
        for (rowCells in rawRows) {
            for ((colStart, cell) in rowCells) {
                if (!DocText.isBlank(cell.content)) {
                    nonEmptyCols[colStart] = true
                    val len = DocRenderer.plainInline(cell.content).length
                    totalChars += len
                    if (len > maxCellChars) maxCellChars = len
                }
            }
        }
        if (nonEmptyCols.count { it } < 2 || totalChars == 0) return null
        if (maxCellChars > 600 && maxCellChars * 10 > totalChars * 6) return null

        val docRows = rawRows.mapIndexed { rIdx, rowCells ->
            val header = rIdx == 0 && rowCells.any { !DocText.isBlank(it.second.content) } &&
                rowCells.all { (_, cell) -> DocText.isBlank(cell.content) || isAllBold(cell.content) }
            DocRow(rowCells.map { it.second }, header)
        }
        return DocBlock.Table(docRows)
    }

    private fun appendCellRuns(dest: MutableList<DocInline>, src: List<DocInline>) {
        if (src.isEmpty()) return
        if (dest.isNotEmpty() && !DocText.isBlank(dest) && !DocText.isBlank(src)) {
            dest.appendText(" ")
        }
        for (run in src) {
            if (run is DocInline.Text) dest.appendText(run.text, run.style, run.href)
            else dest += run
        }
    }

    private fun isAllBold(content: List<DocInline>): Boolean {
        var hasText = false
        for (run in content) {
            if (run is DocInline.Text && run.text.isNotBlank()) {
                hasText = true
                if (run.style and DocStyle.BOLD == 0) return false
            }
        }
        return hasText
    }

    private class Seg(val l: Float, val b: Float, val r: Float, val t: Float, val text: String)

    private class VisualRow(
        val cy: Float,
        val yBot: Float,
        val yTop: Float,
        val size: Float,
        val segments: List<Seg>
    )

    private class LogicalRow(
        var yBot: Float,
        val yTop: Float,
        val colsUsed: MutableSet<Int>,
        val visualRows: MutableList<VisualRow>
    )

    /** PBI 6.10: detects borderless tables from aligned text segments; skips chars where [skip] is true. */
    fun aligned(chars: FloatArray, skip: (charIndex: Int) -> Boolean): List<PdfGrid> {
        val charCount = maxOf(0, (chars.size - 2) / 7)
        if (charCount == 0 || !mightHaveAlignedTable(chars, charCount, skip)) return emptyList()

        val visualRows = extractVisualRows(chars, charCount, skip)
        if (visualRows.count { it.segments.size >= 2 } < 3) return emptyList()

        val pageSteps = ArrayList<Float>(visualRows.size)
        for (k in 1 until visualRows.size) {
            val dy = visualRows[k - 1].cy - visualRows[k].cy
            if (dy > 0f) pageSteps += dy
        }
        val pageMedianDist = pageSteps.sorted().getOrNull((pageSteps.size - 1) / 2)

        val out = ArrayList<PdfGrid>()
        var i = 0
        while (i < visualRows.size) {
            if (visualRows[i].segments.size < 2) {
                i++
                continue
            }
            val band = ArrayList<VisualRow>()
            band += visualRows[i]
            var sizeSum = visualRows[i].size
            for (j in i + 1 until visualRows.size) {
                val bandSize = sizeSum / band.size
                val refDist = bandMedianDist(band) ?: pageMedianDist ?: (bandSize * 1.3f)
                val dy = band.last().cy - visualRows[j].cy
                if (dy > 2.5f * maxOf(refDist, bandSize * 0.8f)) break
                band += visualRows[j]
                if (corridors(band, 0.8f * bandSize).isEmpty()) {
                    band.removeAt(band.size - 1)
                    break
                }
                sizeSum += visualRows[j].size
            }

            var medDist = bandMedianDist(band) ?: pageMedianDist ?: (band[0].size * 1.3f)
            val cutAt = (1 until band.size).firstOrNull { k ->
                band[k - 1].cy - band[k].cy > 2.5f * maxOf(medDist, band[0].size * 0.8f)
            }
            if (cutAt != null) {
                while (band.size > cutAt) band.removeAt(band.size - 1)
                medDist = bandMedianDist(band) ?: pageMedianDist ?: (band[0].size * 1.3f)
            }

            val bandSize = band.sumOf { it.size.toDouble() }.toFloat() / band.size
            while (band.size > 1 && band.last().segments.size < 2) {
                val c = corridors(band, 0.8f * bandSize)
                if (c.isEmpty()) {
                    band.removeAt(band.size - 1)
                    continue
                }
                val firstSplit = (c[0].first + c[0].second) / 2f
                val prev = band[band.size - 2]
                val last = band.last()
                val col0Empty = last.segments.all { (it.l + it.r) / 2f >= firstSplit }
                if (!col0Empty || prev.cy - last.cy > 1.3f * medDist) {
                    band.removeAt(band.size - 1)
                } else {
                    break
                }
            }

            if (band.count { it.segments.size >= 2 } < 3) {
                i++
                continue
            }
            val finalCorridors = corridors(band, 0.8f * bandSize)
            if (finalCorridors.isEmpty()) {
                i++
                continue
            }

            val minLeft = band.minOf { r -> r.segments.minOf { it.l } }
            val maxRight = band.maxOf { r -> r.segments.maxOf { it.r } }
            val xs = FloatArray(finalCorridors.size + 2)
            xs[0] = minLeft - 1f
            for (cIdx in finalCorridors.indices) {
                xs[cIdx + 1] = (finalCorridors[cIdx].first + finalCorridors[cIdx].second) / 2f
            }
            xs[xs.lastIndex] = maxRight + 1f
            val cols = xs.size - 1

            val logicalRows = ArrayList<LogicalRow>(band.size)
            for (rIdx in band.indices) {
                val vr = band[rIdx]
                val used = HashSet<Int>()
                for (seg in vr.segments) used += colOf(seg, xs)
                val continues = logicalRows.isNotEmpty() &&
                    used.none { it == 0 } &&
                    (band[rIdx - 1].cy - vr.cy) <= 1.3f * medDist
                if (continues) {
                    val prevLr = logicalRows.last()
                    prevLr.yBot = minOf(prevLr.yBot, vr.yBot)
                    prevLr.colsUsed += used
                    prevLr.visualRows += vr
                } else {
                    logicalRows += LogicalRow(vr.yBot, vr.yTop, used, mutableListOf(vr))
                }
            }

            if (logicalRows.size < 2 || rejectBand(logicalRows, cols, xs)) {
                i++
                continue
            }

            val rows = logicalRows.size
            val ys = FloatArray(rows + 1)
            ys[0] = logicalRows[0].yTop + 1f
            for (rIdx in 1 until rows) {
                ys[rIdx] = (logicalRows[rIdx - 1].yBot + logicalRows[rIdx].yTop) / 2f
            }
            ys[rows] = logicalRows.last().yBot - 1f

            val rightEdge = Array(rows) { BooleanArray(cols) { true } }
            val bottomEdge = Array(rows) { BooleanArray(cols) { true } }
            out += PdfGrid(xs, ys, rightEdge, bottomEdge)
            i += band.size
        }

        out.sortWith(compareByDescending<PdfGrid> { it.box.top }.thenBy { it.box.left })
        return out
    }

    private fun mightHaveAlignedTable(chars: FloatArray, charCount: Int, skip: (Int) -> Boolean): Boolean {
        var hasChar = false
        var rowCy = 0f
        var rowSize = 0f
        var prevR = 0f
        var rowHasGap = false
        var multiSegRows = 0
        for (ord in 0 until charCount) {
            if (skip(ord)) continue
            val i = 2 + ord * 7
            val cp = chars[i].toInt()
            if (cp != 2 && cp <= 32) continue
            if (cp > 126 && (cp == 0xA0 || !Character.isValidCodePoint(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp))) continue

            val cl = chars[i + 1]
            val cr = chars[i + 3]
            val size = maxOf(chars[i + 5], 1f)
            val cy = (chars[i + 2] + chars[i + 4]) / 2f

            if (!hasChar) {
                rowCy = cy
                rowSize = size
                prevR = cr
                hasChar = true
                rowHasGap = false
            } else {
                val maxS = maxOf(size, rowSize)
                if (abs(cy - rowCy) < 0.5f * maxS) {
                    if (cl < prevR - 0.5f * size) return true
                    if (!rowHasGap && cl - prevR >= 1.5f * maxS) {
                        rowHasGap = true
                        multiSegRows++
                        if (multiSegRows >= 3) return true
                    }
                    prevR = cr
                } else if (cy > rowCy) {
                    return true
                } else {
                    rowCy = cy
                    rowSize = size
                    prevR = cr
                    rowHasGap = false
                }
            }
        }
        return false
    }

    private fun extractVisualRows(
        chars: FloatArray,
        charCount: Int,
        skip: (Int) -> Boolean
    ): List<VisualRow> {
        val ords = IntArray(charCount)
        var n = 0
        var inOrder = true
        var prevOrd = -1
        var rowCy = 0f
        var rowSize = 0f
        var prevR = 0f

        for (ord in 0 until charCount) {
            if (skip(ord)) continue
            val i = 2 + ord * 7
            val cp = chars[i].toInt()
            if (cp != 2 && cp <= 32) continue
            if (cp > 126 && (cp == 0xA0 || !Character.isValidCodePoint(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp))) continue

            val cl = chars[i + 1]
            val cb = chars[i + 2]
            val cr = chars[i + 3]
            val ct = chars[i + 4]
            val size = maxOf(chars[i + 5], 1f)
            val cy = (cb + ct) / 2f

            if (inOrder && prevOrd >= 0) {
                val sameRow = abs(cy - rowCy) < 0.5f * maxOf(size, rowSize)
                if (sameRow) {
                    if (cl < prevR - 0.5f * size) inOrder = false
                } else if (cy > rowCy) {
                    inOrder = false
                } else {
                    rowCy = cy
                    rowSize = size
                }
            } else if (prevOrd < 0) {
                rowCy = cy
                rowSize = size
            }
            prevOrd = ord
            prevR = cr
            ords[n++] = ord
        }
        if (n == 0) return emptyList()

        val ordered = if (inOrder) {
            ords.copyOf(n)
        } else {
            ords.copyOf(n).apply {
                val boxed = this.toTypedArray()
                boxed.sortWith { a, b ->
                    val ia = 2 + a * 7
                    val ib = 2 + b * 7
                    val cya = (chars[ia + 2] + chars[ia + 4]) / 2f
                    val cyb = (chars[ib + 2] + chars[ib + 4]) / 2f
                    val cmp = cyb.compareTo(cya)
                    if (cmp != 0) cmp else chars[ia + 1].compareTo(chars[ib + 1])
                }
                for (k in boxed.indices) this[k] = boxed[k]
            }
        }

        val rows = ArrayList<VisualRow>()
        var start = 0
        while (start < ordered.size) {
            val i0 = 2 + ordered[start] * 7
            var cySum = (chars[i0 + 2] + chars[i0 + 4]) / 2f
            var curRowCy = cySum
            var curRowSize = maxOf(chars[i0 + 5], 1f)
            var end = start + 1
            while (end < ordered.size) {
                val ik = 2 + ordered[end] * 7
                val cyk = (chars[ik + 2] + chars[ik + 4]) / 2f
                val sk = maxOf(chars[ik + 5], 1f)
                if (abs(cyk - curRowCy) >= 0.5f * maxOf(sk, curRowSize)) break
                cySum += cyk
                end++
                curRowCy = cySum / (end - start)
                curRowSize = (curRowSize * (end - start - 1) + sk) / (end - start)
            }

            val slice = ordered.copyOfRange(start, end)
            if (!inOrder && slice.size > 1) {
                val boxed = slice.toTypedArray()
                boxed.sortBy { chars[2 + it * 7 + 1] }
                for (k in boxed.indices) slice[k] = boxed[k]
            }

            val segs = splitRowSegments(chars, slice, curRowSize)
            if (segs.isNotEmpty()) {
                val yBot = segs.minOf { it.b }
                val yTop = segs.maxOf { it.t }
                rows += VisualRow(curRowCy, yBot, yTop, curRowSize, segs)
            }
            start = end
        }
        return rows
    }

    private fun splitRowSegments(chars: FloatArray, rowOrds: IntArray, rowSize: Float): List<Seg> {
        val segs = ArrayList<Seg>(2)
        val sb = StringBuilder()
        var segL = 0f
        var segB = 0f
        var segR = 0f
        var segT = 0f
        var lastR = 0f
        var hasChar = false

        fun flushSeg() {
            if (!hasChar) return
            segs += Seg(segL, segB, segR, segT, sb.toString())
            sb.setLength(0)
            hasChar = false
        }

        for (ord in rowOrds) {
            val i = 2 + ord * 7
            var cp = chars[i].toInt()
            if (cp == 2) cp = '-'.code
            val cl = chars[i + 1]
            val cb = chars[i + 2]
            val cr = chars[i + 3]
            val ct = chars[i + 4]
            if (hasChar) {
                val gap = cl - lastR
                if (gap >= 1.5f * rowSize) {
                    flushSeg()
                } else if (gap > 0.25f * rowSize) {
                    sb.append(' ')
                }
            }
            if (!hasChar) {
                segL = cl; segB = cb; segR = cr; segT = ct
                hasChar = true
            } else {
                segL = minOf(segL, cl); segB = minOf(segB, cb)
                segR = maxOf(segR, cr); segT = maxOf(segT, ct)
            }
            sb.appendCodePoint(cp)
            lastR = cr
        }
        flushSeg()
        return segs
    }

    private fun bandMedianDist(band: List<VisualRow>): Float? {
        if (band.size < 2) return null
        val gaps = ArrayList<Float>(band.size - 1)
        for (k in 1 until band.size) {
            val d = band[k - 1].cy - band[k].cy
            if (d > 0f) gaps += d
        }
        return gaps.sorted().getOrNull((gaps.size - 1) / 2)
    }

    private fun corridors(rows: List<VisualRow>, minGap: Float): List<Pair<Float, Float>> {
        val intervals = ArrayList<Pair<Float, Float>>()
        for (r in rows) for (s in r.segments) intervals += s.l to s.r
        if (intervals.size < 2) return emptyList()
        intervals.sortBy { it.first }
        var curEnd = intervals[0].second
        val out = ArrayList<Pair<Float, Float>>()
        for (k in 1 until intervals.size) {
            val (a, b) = intervals[k]
            if (a <= curEnd) {
                curEnd = maxOf(curEnd, b)
            } else {
                if (a - curEnd >= minGap) out += curEnd to a
                curEnd = b
            }
        }
        return out
    }

    private fun colOf(seg: Seg, xs: FloatArray): Int {
        val cx = (seg.l + seg.r) / 2f
        val cols = xs.size - 1
        for (c in 0 until cols) {
            if (cx < xs[c + 1] || c == cols - 1) return c
        }
        return cols - 1
    }

    private fun rejectBand(logicalRows: List<LogicalRow>, cols: Int, xs: FloatArray): Boolean {
        val colSegs = Array(cols) { ArrayList<Seg>() }
        for (lr in logicalRows) {
            for (vr in lr.visualRows) {
                for (seg in vr.segments) {
                    colSegs[colOf(seg, xs)] += seg
                }
            }
        }

        var proseCols = 0
        for (c in 0 until cols) {
            val segs = colSegs[c]
            if (segs.isEmpty()) continue
            val colWidth = segs.maxOf { it.r } - segs.minOf { it.l }
            if (colWidth <= 0f) continue
            val fullCount = segs.count { (it.r - it.l) >= 0.85f * colWidth }
            val avgLen = segs.sumOf { it.text.length }.toFloat() / segs.size
            if (fullCount.toFloat() / segs.size >= 0.60f && avgLen >= 25f) {
                proseCols++
            }
        }
        if (proseCols >= 2) return true

        val col0 = colSegs[0]
        if (col0.isNotEmpty() && col0.all { PdfLayout.listMarker.matches("${it.text.trim()} ") }) {
            return true
        }

        val singleSegRows = logicalRows.count { it.colsUsed.size <= 1 }
        return singleSegRows * 10 > logicalRows.size * 3
    }
}
