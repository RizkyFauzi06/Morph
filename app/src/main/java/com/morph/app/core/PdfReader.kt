package com.morph.app.core

import java.io.Closeable
import java.io.File
import java.io.IOException

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6: reads the text of a digital PDF (PDFium via [Pdfium]) into a DocBook with [PdfLayout].
 * A scan has no text layer and fails with a clear message: there is no OCR.
 */
class PdfReader(private val file: File) : Closeable {

    /** The document is opened and closed inside [read]; nothing stays open. */
    override fun close() = Unit

    /** @param checkCancelled called once per page; throw to stop */
    fun read(checkCancelled: () -> Unit = {}): DocBook {
        val strings = AppStrings.get()
        if (!Pdfium.isAvailable) throw IOException(strings.engineErrPdfNoEngine)
        // PDFium is not thread-safe: one document at a time
        synchronized(Pdfium) {
            val doc = Pdfium.open(file.absolutePath)
            if (Pdfium.isOpenError(doc)) {
                throw IOException(if (-doc == Pdfium.ERR_PASSWORD) strings.engineErrPdfPassword else strings.engineErrPdfDamaged)
            }
            try {
                val layout = PdfLayout()
                for (i in 0 until Pdfium.pageCount(doc)) {
                    checkCancelled()
                    Pdfium.pageChars(doc, i)?.let { layout.addPage(it) }
                }
                val book = layout.build()
                if (book.blocks.isEmpty()) throw IOException(strings.engineErrPdfNoText)
                return book
            } finally {
                Pdfium.close(doc)
            }
        }
    }
}
