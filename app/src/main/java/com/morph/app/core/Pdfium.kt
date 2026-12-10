package com.morph.app.core

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6: JNI bridge to libmorph-pdf (prebuilt PDFium text API, app/src/main/cpp/morph_pdf.cpp).
 * PDFium is not thread-safe: hold synchronized(Pdfium) for a whole document.
 */
internal object Pdfium {
    /** False in JVM unit tests and on builds without the library. */
    val isAvailable: Boolean = runCatching { System.loadLibrary("morph-pdf") }.isSuccess

    const val ERR_PASSWORD = 4L

    /** open's error results are -FPDF_GetLastError(), -64..0; any other value is a handle (arm64 heap tagging can make it negative). */
    fun isOpenError(handle: Long): Boolean = handle in -64L..0L

    @JvmStatic external fun open(path: String): Long

    @JvmStatic external fun pageCount(doc: Long): Int

    /** [width, height, then 7 floats per char: code point, left, bottom, right, top, size, flags (1 bold, 2 italic)]; null if the page fails to load. */
    @JvmStatic external fun pageChars(doc: Long, index: Int): FloatArray?

    @JvmStatic external fun close(doc: Long)
}
