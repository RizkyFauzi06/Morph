package com.morph.app.core

import kotlin.math.abs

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
    val hash: Long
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
    private const val FNV_PRIME = 1099511628211L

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
}
