package com.morph.app.core

import android.graphics.Bitmap

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.6 / 6.8: JNI bridge to libmorph-pdf (prebuilt PDFium API, app/src/main/cpp/morph_pdf.cpp).
 * PDFium is not thread-safe: hold synchronized(Pdfium) for a whole document.
 */
internal object Pdfium {
    /** False in JVM unit tests and on builds without the library. */
    val isAvailable: Boolean = runCatching { System.loadLibrary("morph-pdf") }.isSuccess

    const val ERR_PASSWORD = 4L
    const val IMAGE_PNG = 1
    const val IMAGE_COPY = 2
    const val IMAGE_JPEG = 3
    const val RULE = 4
    const val DRAWING = 5

    /** open's error results are -FPDF_GetLastError(), -64..0; any other value is a handle (arm64 heap tagging can make it negative). */
    fun isOpenError(handle: Long): Boolean = handle in -64L..0L

    @JvmStatic external fun open(path: String): Long

    @JvmStatic external fun pageCount(doc: Long): Int

    /** [width, height, then 7 floats per char: code point, left, bottom, right, top, size, flags (1 bold, 2 italic)]; null if the page fails to load. */
    @JvmStatic external fun pageChars(doc: Long, index: Int): FloatArray?

    /** [left, bottom, right, top, rotation 0..3] of the page, then 8 per object: kind, left, bottom, right, top, pxWidth, pxHeight, hash */
    @JvmStatic external fun pageObjects(doc: Long, index: Int): DoubleArray?

    /** Stored JPEG stream of the n-th picture (0-based, pageObjects order); null if it is not a single DCTDecode stream */
    @JvmStatic external fun jpegBytes(doc: Long, index: Int, image: Int): ByteArray?

    /** Draws that page area over white into an ARGB_8888 bitmap, filling it */
    @JvmStatic external fun renderRegion(doc: Long, index: Int, left: Float, bottom: Float, right: Float, top: Float, bitmap: Bitmap): Boolean

    @JvmStatic external fun close(doc: Long)
}
