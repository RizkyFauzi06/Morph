package com.morph.app.core

import android.graphics.Bitmap
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.roundToInt

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6 / 6.8: reads a digital PDF (PDFium via [Pdfium]) into a DocBook with [PdfLayout].
 * When [read] is called with `withPictures = true`, the native handle stays open until [close]
 * so the EPUB writer can stream pictures directly without temporary files.
 */
class PdfReader(private val file: File) : Closeable {

    private var doc: Long = 0L
    private var pageRotations = IntArray(0)

    override fun close() {
        if (doc != 0L) {
            synchronized(Pdfium) {
                if (doc != 0L) {
                    Pdfium.close(doc)
                    doc = 0L
                }
            }
        }
    }

    /** @param checkCancelled called once per page; throw to stop */
    fun read(withPictures: Boolean = false, checkCancelled: () -> Unit = {}): DocBook {
        val strings = AppStrings.get()
        if (!Pdfium.isAvailable) throw IOException(strings.engineErrPdfNoEngine)

        synchronized(Pdfium) {
            close()
            pageRotations = IntArray(0)
            val handle = Pdfium.open(file.absolutePath)
            if (Pdfium.isOpenError(handle)) {
                throw IOException(if (-handle == Pdfium.ERR_PASSWORD) strings.engineErrPdfPassword else strings.engineErrPdfDamaged)
            }
            doc = handle
        }

        try {
            val layout = PdfLayout()
            // PDFium is not thread-safe: hold synchronized(Pdfium) per page batch inside the open doc.
            synchronized(Pdfium) {
                val count = Pdfium.pageCount(doc)
                if (withPictures) pageRotations = IntArray(count)
                for (i in 0 until count) {
                    checkCancelled()
                    val chars = Pdfium.pageChars(doc, i) ?: continue
                    val objs = Pdfium.pageObjects(doc, i)
                    val allGrids = if (objs != null) PdfTables.grids(PdfTables.rules(objs)) else emptyList()
                    val pics: List<PdfPicture>
                    val grids: List<PdfGrid>
                    if (withPictures && objs != null) {
                        pageRotations[i] = objs.getOrNull(4)?.toInt() ?: 0
                        var textChars = 0
                        var ci = 2
                        while (ci + 6 < chars.size) {
                            val cp = chars[ci].toInt()
                            if (cp > 32 && cp != 0xA0 && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                                textChars++
                            }
                            ci += 7
                        }
                        val pageArea = if (objs.size >= 4) {
                            maxOf(0f, (objs[2] - objs[0]).toFloat()) * maxOf(0f, (objs[3] - objs[1]).toFloat())
                        } else {
                            0f
                        }
                        val (complexGrids, normalGrids) = allGrids.partition { it.tooComplex }
                        val selected = PdfPictures.select(i, objs, textChars)
                        val drawn = PdfPictures.drawings(i, objs, chars, allGrids)
                        val tableCrops = if (pageArea > 0f) {
                            complexGrids.filter { it.box.width * it.box.height < 0.90f * pageArea }
                                .map { PdfPictures.crop(i, it.box) }
                        } else {
                            emptyList()
                        }
                        pics = if (drawn.isEmpty() && tableCrops.isEmpty()) selected else selected + drawn + tableCrops
                        grids = normalGrids
                    } else {
                        pics = emptyList()
                        grids = allGrids
                    }
                    layout.addPage(chars, pics, grids)
                }
            }
            val book = layout.build()
            if (book.blocks.isEmpty()) throw IOException(strings.engineErrPdfNoText)
            if (!withPictures || layout.pictures.isEmpty()) {
                close()
                return book
            }
            val resources = layout.pictures.map { pic ->
                val mediaType = if (pic.kind == Pdfium.IMAGE_PNG) "image/png" else "image/jpeg"
                EpubBuilder.Resource(pic.href, mediaType) { out -> writePicture(pic, out) }
            }
            return book.copy(resources = resources)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun writePicture(pic: PdfPicture, out: OutputStream) {
        if (pic.kind == Pdfium.IMAGE_COPY && pic.image >= 0) {
            val raw = synchronized(Pdfium) {
                if (doc == 0L) null else Pdfium.jpegBytes(doc, pic.page, pic.image)
            }
            if (raw != null && readJpegInfo(ByteArrayInputStream(raw)) != null) {
                out.write(raw)
                return
            }
        }

        val rot = pageRotations.getOrElse(pic.page) { 0 }
        val rotSwap = rot == 1 || rot == 3
        val (w0, h0) = if (pic.pxWidth > 0 && pic.pxHeight > 0) {
            val ctmSwap = (pic.box.width > pic.box.height) != (pic.pxWidth > pic.pxHeight) &&
                pic.box.width != pic.box.height && pic.pxWidth != pic.pxHeight
            if (rotSwap xor ctmSwap) pic.pxHeight to pic.pxWidth else pic.pxWidth to pic.pxHeight
        } else {
            val bw = (pic.box.width * 2f).roundToInt()
            val bh = (pic.box.height * 2f).roundToInt()
            if (rotSwap) bh to bw else bw to bh
        }
        val longSide = maxOf(w0, h0)
        val (w, h) = if (longSide > MAX_RENDER_PX) {
            val scale = MAX_RENDER_PX.toDouble() / longSide
            maxOf(1, (w0 * scale).roundToInt()) to maxOf(1, (h0 * scale).roundToInt())
        } else {
            maxOf(1, w0) to maxOf(1, h0)
        }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val rendered = synchronized(Pdfium) {
                doc != 0L && Pdfium.renderRegion(doc, pic.page, pic.box.left, pic.box.bottom, pic.box.right, pic.box.top, bitmap)
            }
            if (!rendered) throw IOException("Failed to render PDF picture on page ${pic.page + 1}")
            val fmt = if (pic.kind == Pdfium.IMAGE_PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (pic.kind == Pdfium.IMAGE_PNG) 100 else 90
            bitmap.compress(fmt, quality, out)
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val MAX_RENDER_PX = 2400
    }
}
