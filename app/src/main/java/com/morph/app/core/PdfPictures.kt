package com.morph.app.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

class PdfBox(val left: Float, val bottom: Float, val right: Float, val top: Float) {
    val width: Float get() = right - left
    val height: Float get() = top - bottom
}

/** [image] is the index for Pdfium.jpegBytes, -1 for a page area. */
class PdfPicture(
    val page: Int,
    val box: PdfBox,
    val kind: Int,
    val image: Int,
    val pxWidth: Int,
    val pxHeight: Int,
    val hash: Long,
    val crop: Boolean = false
) {
    val href: String
        get() = "images/${hash.toULong().toString(16)}.${if (kind == Pdfium.IMAGE_PNG) "png" else "jpg"}"
}

/**
 * PBI 6.8: filters and merges raw PDF page image objects into EPUB-ready [PdfPicture] entries.
 * Pure JVM so all selection heuristics are unit-tested.
 */
object PdfPictures {

    private const val HASH_MASK_53 = (1L shl 53) - 1L
    private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME = 1099511628211L
    private const val CROP_DOMAIN_TAG = 0x63726f70 // "crop"
    private const val CROP_PX_PER_PT = 2.5f
    private const val MAX_CROP_PX = 2400
    private const val RASTER_CELL_PT = 8f
    private const val MAX_RASTER_CELLS = 1024
    private const val CLUSTER_EXPAND_PT = 5f
    private const val RULE_GRID_TOL = 3f
    private const val MIN_CLUSTER_DRAWINGS = 3
    private const val MIN_CLUSTER_SIDE_PT = 60f
    private const val MAX_CLUSTER_PAGE_RATIO = 0.90f
    private const val MAX_CLUSTER_CHARS = 400
    private const val MAX_LABEL_CHARS = 30
    private const val LABEL_GROW_PT = 14f
    private const val RENDER_MARGIN_PT = 2f

    private val captionPrefix = Regex(
        "^(?:gambar|figure|fig\\.?|tabel|table|grafik|chart)\\b",
        RegexOption.IGNORE_CASE
    )

    internal fun crop(page: Int, box: PdfBox): PdfPicture {
        val rawW = (box.width * CROP_PX_PER_PT).roundToInt()
        val rawH = (box.height * CROP_PX_PER_PT).roundToInt()
        val longSide = maxOf(rawW, rawH)
        val (pxW, pxH) = if (longSide > MAX_CROP_PX) {
            val scale = MAX_CROP_PX.toDouble() / longSide
            maxOf(1, (rawW * scale).roundToInt()) to maxOf(1, (rawH * scale).roundToInt())
        } else {
            maxOf(1, rawW) to maxOf(1, rawH)
        }
        return PdfPicture(
            page = page,
            box = box,
            kind = Pdfium.IMAGE_PNG,
            image = -1,
            pxWidth = pxW,
            pxHeight = pxH,
            hash = cropHash53(page, box),
            crop = true
        )
    }

    private fun fnvInt(h: Long, v: Int): Long {
        var x = h
        x = (x xor (v and 0xff).toLong()) * FNV_PRIME
        x = (x xor ((v ushr 8) and 0xff).toLong()) * FNV_PRIME
        x = (x xor ((v ushr 16) and 0xff).toLong()) * FNV_PRIME
        x = (x xor ((v ushr 24) and 0xff).toLong()) * FNV_PRIME
        return x
    }

    private fun cropHash53(page: Int, box: PdfBox): Long {
        var h = FNV_OFFSET
        h = fnvInt(h, CROP_DOMAIN_TAG)
        h = fnvInt(h, page)
        h = fnvInt(h, (box.left * 10f).roundToInt())
        h = fnvInt(h, (box.bottom * 10f).roundToInt())
        h = fnvInt(h, (box.right * 10f).roundToInt())
        h = fnvInt(h, (box.top * 10f).roundToInt())
        return h and HASH_MASK_53
    }

    fun select(page: Int, objects: DoubleArray, textChars: Int): List<PdfPicture> {
        if (objects.size < 5) return emptyList()
        val pageL = objects[0].toFloat()
        val pageB = objects[1].toFloat()
        val pageR = objects[2].toFloat()
        val pageT = objects[3].toFloat()
        val pageW = pageR - pageL
        val pageH = pageT - pageB
        if (pageW <= 0f || pageH <= 0f) return emptyList()
        val pageArea = pageW * pageH

        // 1. Keep track of raw image indices before dropping/merging so Pdfium.jpegBytes stays aligned.
        val clipped = ArrayList<PdfPicture>()
        var imageIndex = 0
        var i = 5
        while (i + 7 < objects.size) {
            val kind = objects[i].toInt()
            if (kind !in Pdfium.IMAGE_PNG..Pdfium.IMAGE_JPEG) {
                i += 8
                continue
            }
            val idx = imageIndex++
            val rawL = objects[i + 1].toFloat()
            val rawB = objects[i + 2].toFloat()
            val rawR = objects[i + 3].toFloat()
            val rawT = objects[i + 4].toFloat()
            val l = minOf(rawL, rawR)
            val r = maxOf(rawL, rawR)
            val b = minOf(rawB, rawT)
            val t = maxOf(rawB, rawT)
            val pxW = objects[i + 5].toInt()
            val pxH = objects[i + 6].toInt()
            val hash = objects[i + 7].toLong()
            i += 8

            if (r <= pageL || l >= pageR || t <= pageB || b >= pageT) continue
            val cl = maxOf(l, pageL)
            val cb = maxOf(b, pageB)
            val cr = minOf(r, pageR)
            val ct = minOf(t, pageT)
            if (cr <= cl || ct <= cb) continue

            clipped += PdfPicture(page, PdfBox(cl, cb, cr, ct), kind, idx, pxW, pxH, hash)
        }

        // 2. Join horizontal strips cut from one picture (top to bottom).
        clipped.sortWith(compareByDescending<PdfPicture> { it.box.top }.thenBy { it.box.left })
        val merged = ArrayList<PdfPicture>(clipped.size)
        for (item in clipped) {
            val matchIdx = merged.indexOfLast { g ->
                abs(g.box.left - item.box.left) <= 1f &&
                    abs(g.box.right - item.box.right) <= 1f &&
                    (g.box.bottom - item.box.top) in -1f..1f
            }
            if (matchIdx >= 0) {
                val g = merged[matchIdx]
                val union = PdfBox(
                    minOf(g.box.left, item.box.left),
                    minOf(g.box.bottom, item.box.bottom),
                    maxOf(g.box.right, item.box.right),
                    maxOf(g.box.top, item.box.top)
                )
                val kind = if (g.kind == Pdfium.IMAGE_PNG && item.kind == Pdfium.IMAGE_PNG) {
                    Pdfium.IMAGE_PNG
                } else {
                    Pdfium.IMAGE_JPEG
                }
                val combinedHash = ((g.hash * FNV_PRIME) xor item.hash) and HASH_MASK_53
                merged[matchIdx] = PdfPicture(
                    page,
                    union,
                    kind,
                    -1,
                    maxOf(g.pxWidth, item.pxWidth),
                    g.pxHeight + item.pxHeight,
                    combinedHash
                )
            } else {
                merged += item
            }
        }

        // 3. Drop small decoration, then 4. drop full-page background behind text.
        return merged.filter { pic ->
            val minPt = minOf(pic.box.width, pic.box.height)
            val minPx = minOf(pic.pxWidth, pic.pxHeight)
            if (minPt < 24f || minPx < 16) return@filter false
            if (textChars >= 50 && pic.box.width * pic.box.height >= 0.90f * pageArea) return@filter false
            true
        }
    }

    private class LabelLine(val text: String, val l: Float, val b: Float, val r: Float, val t: Float)

    /** PBI 6.11: clusters vector drawings and free rules into cropped PNG diagram regions. */
    fun drawings(
        page: Int,
        objects: DoubleArray,
        chars: FloatArray,
        grids: List<PdfGrid>
    ): List<PdfPicture> {
        if (objects.size < 5) return emptyList()
        var hasDrawing = false
        var scan = 5
        while (scan + 7 < objects.size) {
            if (objects[scan].toInt() == Pdfium.DRAWING) {
                hasDrawing = true
                break
            }
            scan += 8
        }
        if (!hasDrawing) return emptyList()

        val pageL = objects[0].toFloat()
        val pageB = objects[1].toFloat()
        val pageR = objects[2].toFloat()
        val pageT = objects[3].toFloat()
        val pageW = pageR - pageL
        val pageH = pageT - pageB
        if (pageW <= 0f || pageH <= 0f) return emptyList()
        val pageArea = pageW * pageH
        val maxArea = MAX_CLUSTER_PAGE_RATIO * pageArea

        val maxItems = (objects.size - 5) / 8
        val itemL = FloatArray(maxItems)
        val itemB = FloatArray(maxItems)
        val itemR = FloatArray(maxItems)
        val itemT = FloatArray(maxItems)
        val itemIsDrawing = BooleanArray(maxItems)
        var itemCount = 0
        var totalDrawings = 0

        var i = 5
        while (i + 7 < objects.size) {
            val kind = objects[i].toInt()
            if (kind == Pdfium.DRAWING || kind == Pdfium.RULE) {
                val rawL = objects[i + 1].toFloat()
                val rawB = objects[i + 2].toFloat()
                val rawR = objects[i + 3].toFloat()
                val rawT = objects[i + 4].toFloat()
                val l = minOf(rawL, rawR)
                val r = maxOf(rawL, rawR)
                val b = minOf(rawB, rawT)
                val t = maxOf(rawB, rawT)
                val onPage = if (kind == Pdfium.DRAWING) {
                    r > pageL && l < pageR && t > pageB && b < pageT
                } else {
                    r >= pageL && l <= pageR && t >= pageB && b <= pageT
                }
                if (onPage) {
                    val cl = maxOf(l, pageL)
                    val cb = maxOf(b, pageB)
                    val cr = minOf(r, pageR)
                    val ct = minOf(t, pageT)
                    if (kind == Pdfium.DRAWING) {
                        val area = (cr - cl) * (ct - cb)
                        if (area < maxArea) {
                            val cx = (cl + cr) * 0.5f
                            val cy = (cb + ct) * 0.5f
                            var inGrid = false
                            for (g in grids) {
                                val gb = g.box
                                if (cx in gb.left..gb.right && cy in gb.bottom..gb.top) {
                                    inGrid = true
                                    break
                                }
                            }
                            if (!inGrid) {
                                itemL[itemCount] = cl
                                itemB[itemCount] = cb
                                itemR[itemCount] = cr
                                itemT[itemCount] = ct
                                itemIsDrawing[itemCount] = true
                                itemCount++
                                totalDrawings++
                            }
                        }
                    } else {
                        var inGrid = false
                        for (g in grids) {
                            val gb = g.box
                            if (l >= gb.left - RULE_GRID_TOL && r <= gb.right + RULE_GRID_TOL &&
                                b >= gb.bottom - RULE_GRID_TOL && t <= gb.top + RULE_GRID_TOL
                            ) {
                                inGrid = true
                                break
                            }
                        }
                        if (!inGrid) {
                            itemL[itemCount] = cl
                            itemB[itemCount] = cb
                            itemR[itemCount] = cr
                            itemT[itemCount] = ct
                            itemIsDrawing[itemCount] = false
                            itemCount++
                        }
                    }
                }
            }
            i += 8
        }
        if (totalDrawings < MIN_CLUSTER_DRAWINGS) return emptyList()

        val cellW = maxOf(RASTER_CELL_PT, pageW / MAX_RASTER_CELLS)
        val cellH = maxOf(RASTER_CELL_PT, pageH / MAX_RASTER_CELLS)
        val gridW = minOf(MAX_RASTER_CELLS, maxOf(1, ceil(pageW / cellW).toInt()))
        val gridH = minOf(MAX_RASTER_CELLS, maxOf(1, ceil(pageH / cellH).toInt()))
        val gridSize = gridW * gridH

        fun cellX(x: Float): Int {
            val v = (x - pageL) / cellW
            return if (v <= 0f) 0 else minOf(gridW - 1, v.toInt())
        }

        fun cellY(y: Float): Int {
            val v = (y - pageB) / cellH
            return if (v <= 0f) 0 else minOf(gridH - 1, v.toInt())
        }

        val comp = IntArray(gridSize)
        for (k in 0 until itemCount) {
            val x0 = cellX(itemL[k] - CLUSTER_EXPAND_PT)
            val x1 = cellX(itemR[k] + CLUSTER_EXPAND_PT)
            val y0 = cellY(itemB[k] - CLUSTER_EXPAND_PT)
            val y1 = cellY(itemT[k] + CLUSTER_EXPAND_PT)
            for (gy in y0..y1) {
                val rowOff = gy * gridW
                comp.fill(-1, rowOff + x0, rowOff + x1 + 1)
            }
        }

        val queue = IntArray(gridSize)
        var clusterCount = 0
        for (cell in 0 until gridSize) {
            if (comp[cell] != -1) continue
            clusterCount++
            comp[cell] = clusterCount
            var head = 0
            var tail = 0
            queue[tail++] = cell
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % gridW
                val cy = cur / gridW
                if (cx > 0 && comp[cur - 1] == -1) {
                    comp[cur - 1] = clusterCount
                    queue[tail++] = cur - 1
                }
                if (cx + 1 < gridW && comp[cur + 1] == -1) {
                    comp[cur + 1] = clusterCount
                    queue[tail++] = cur + 1
                }
                if (cy > 0 && comp[cur - gridW] == -1) {
                    comp[cur - gridW] = clusterCount
                    queue[tail++] = cur - gridW
                }
                if (cy + 1 < gridH && comp[cur + gridW] == -1) {
                    comp[cur + gridW] = clusterCount
                    queue[tail++] = cur + gridW
                }
            }
        }

        val cL = FloatArray(clusterCount + 1) { Float.MAX_VALUE }
        val cB = FloatArray(clusterCount + 1) { Float.MAX_VALUE }
        val cR = FloatArray(clusterCount + 1) { -Float.MAX_VALUE }
        val cT = FloatArray(clusterCount + 1) { -Float.MAX_VALUE }
        val cDrawings = IntArray(clusterCount + 1)

        for (k in 0 until itemCount) {
            val id = comp[cellY(itemB[k]) * gridW + cellX(itemL[k])]
            if (id <= 0) continue
            if (itemL[k] < cL[id]) cL[id] = itemL[k]
            if (itemB[k] < cB[id]) cB[id] = itemB[k]
            if (itemR[k] > cR[id]) cR[id] = itemR[k]
            if (itemT[k] > cT[id]) cT[id] = itemT[k]
            if (itemIsDrawing[k]) cDrawings[id]++
        }

        val candidateIds = ArrayList<Int>()
        for (id in 1..clusterCount) {
            if (cDrawings[id] < MIN_CLUSTER_DRAWINGS) continue
            val w = cR[id] - cL[id]
            val h = cT[id] - cB[id]
            if (w < MIN_CLUSTER_SIDE_PT || h < MIN_CLUSTER_SIDE_PT) continue
            if (w * h >= maxArea) continue
            candidateIds += id
        }
        if (candidateIds.isEmpty()) return emptyList()

        val charCount = maxOf(0, (chars.size - 2) / 7)
        val charCx = FloatArray(charCount)
        val charCy = FloatArray(charCount)
        var nonWsCount = 0
        for (ord in 0 until charCount) {
            val ci = 2 + ord * 7
            val cp = chars[ci].toInt()
            if (isNonWhitespaceCodePoint(cp)) {
                charCx[nonWsCount] = (chars[ci + 1] + chars[ci + 3]) * 0.5f
                charCy[nonWsCount] = (chars[ci + 2] + chars[ci + 4]) * 0.5f
                nonWsCount++
            }
        }

        fun countCharsInside(l: Float, b: Float, r: Float, t: Float): Int {
            var count = 0
            for (k in 0 until nonWsCount) {
                if (charCx[k] in l..r && charCy[k] in b..t) count++
            }
            return count
        }

        val labelLines = if (nonWsCount > 0) extractShortLines(chars, charCount, grids) else emptyList()

        val out = ArrayList<PdfPicture>(candidateIds.size)
        for (id in candidateIds) {
            val vL = cL[id]
            val vB = cB[id]
            val vR = cR[id]
            val vT = cT[id]
            if (countCharsInside(vL, vB, vR, vT) > MAX_CLUSTER_CHARS) continue

            var gL = vL
            var gB = vB
            var gR = vR
            var gT = vT
            for (line in labelLines) {
                val dx = maxOf(0f, maxOf(vL - line.r, line.l - vR))
                val dy = maxOf(0f, maxOf(vB - line.t, line.b - vT))
                if (dx <= LABEL_GROW_PT && dy <= LABEL_GROW_PT) {
                    if (line.l < gL) gL = line.l
                    if (line.b < gB) gB = line.b
                    if (line.r > gR) gR = line.r
                    if (line.t > gT) gT = line.t
                }
            }

            val fL = maxOf(pageL, gL - RENDER_MARGIN_PT)
            val fB = maxOf(pageB, gB - RENDER_MARGIN_PT)
            val fR = minOf(pageR, gR + RENDER_MARGIN_PT)
            val fT = minOf(pageT, gT + RENDER_MARGIN_PT)
            if ((fR - fL) * (fT - fB) >= maxArea) continue
            if (countCharsInside(fL, fB, fR, fT) > MAX_CLUSTER_CHARS) continue

            out += crop(page, PdfBox(fL, fB, fR, fT))
        }
        out.sortWith(compareByDescending<PdfPicture> { it.box.top }.thenBy { it.box.left })
        return out
    }

    private fun isNonWhitespaceCodePoint(cp: Int): Boolean {
        if (cp <= 32 || cp == 0xA0) return false
        return Character.isValidCodePoint(cp) && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)
    }

    private fun extractShortLines(
        chars: FloatArray,
        charCount: Int,
        grids: List<PdfGrid>
    ): List<LabelLine> {
        val out = ArrayList<LabelLine>()
        val sb = StringBuilder()
        var l = 0f
        var b = 0f
        var r = 0f
        var t = 0f
        var lineCy = 0f
        var lineSize = 0f
        var prevR = 0f
        var hasChar = false
        var pendingSpace = false

        fun flush() {
            if (!hasChar) return
            val text = sb.toString().trim()
            sb.setLength(0)
            hasChar = false
            pendingSpace = false
            if (text.isEmpty() || text.length > MAX_LABEL_CHARS) return
            if (captionPrefix.containsMatchIn(text)) return
            val cx = (l + r) * 0.5f
            val cy = (b + t) * 0.5f
            for (g in grids) {
                val gb = g.box
                if (cx in gb.left..gb.right && cy in gb.bottom..gb.top) return
            }
            out += LabelLine(text, l, b, r, t)
        }

        for (ord in 0 until charCount) {
            val ci = 2 + ord * 7
            var cp = chars[ci].toInt()
            if (cp == '\n'.code) {
                flush()
                continue
            }
            if (cp == '\r'.code) continue
            if (cp == 2) cp = '-'.code
            if (!isNonWhitespaceCodePoint(cp)) {
                pendingSpace = true
                continue
            }
            val cl = chars[ci + 1]
            val cb = chars[ci + 2]
            val cr = chars[ci + 3]
            val ct = chars[ci + 4]
            val s = maxOf(chars[ci + 5], 1f)
            val cy = (cb + ct) * 0.5f

            if (hasChar) {
                val maxS = maxOf(s, lineSize)
                if (abs(cy - lineCy) > 0.5f * maxS || cl < prevR - 0.5f * s || cl - prevR > 2.5f * maxS) {
                    flush()
                } else if (pendingSpace || cl - prevR > 0.25f * maxS) {
                    sb.append(' ')
                }
            }
            if (!hasChar) {
                l = cl; b = cb; r = cr; t = ct
                lineCy = cy; lineSize = s
                hasChar = true
            } else {
                if (cl < l) l = cl
                if (cb < b) b = cb
                if (cr > r) r = cr
                if (ct > t) t = ct
            }
            sb.appendCodePoint(cp)
            prevR = cr
            pendingSpace = false
        }
        flush()
        return out
    }
}
