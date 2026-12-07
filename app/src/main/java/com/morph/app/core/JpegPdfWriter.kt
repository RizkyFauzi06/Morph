package com.morph.app.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Minimal PDF 1.4 writer whose pages are full-page JPEG images (DCTDecode).
 *
 * Why not android.graphics.pdf.PdfDocument: Skia stores every drawn Bitmap as raw pixels with
 * Flate, so a "compressed" PDF built that way is often larger than the original. Embedding the
 * JPEG bytes as-is keeps the JPEG compression. Pure JVM, streams page by page (low memory).
 */
class JpegPdfWriter internal constructor(
    output: OutputStream,
    private val xrefStreamAfter: Long = 9_900_000_000L // test seam; classic xref offsets have 10 digits
) : Closeable {


    private val out = CountingOutputStream(output)
    private val offsets = mutableMapOf<Int, Long>()
    private val pageIds = mutableListOf<Int>()
    private var nextId = 3 // 1 = Catalog, 2 = Pages (written at close, once Kids are known)
    private var closed = false

    init {
        out.writeAscii("%PDF-1.4\n%âãÏÓ\n")
    }

    /**
     * Adds one page showing [jpeg] stretched to [pageWidthPt] x [pageHeightPt] points.
     * [pixelWidth]/[pixelHeight] must be the JPEG's real pixel size.
     */
    fun addPage(jpeg: ByteArray, pixelWidth: Int, pixelHeight: Int, pageWidthPt: Float, pageHeightPt: Float) {
        check(!closed) { "Writer already closed" }
        require(pixelWidth > 0 && pixelHeight > 0 && pageWidthPt > 0f && pageHeightPt > 0f)
        val imageId = nextId++
        val contentId = nextId++
        val pageId = nextId++
        val w = fmt(pageWidthPt)
        val h = fmt(pageHeightPt)

        beginObject(imageId)
        out.writeAscii(
            "<< /Type /XObject /Subtype /Image /Width $pixelWidth /Height $pixelHeight " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n"
        )
        out.write(jpeg)
        out.writeAscii("\nendstream\nendobj\n")

        val content = "q $w 0 0 $h 0 0 cm /Im0 Do Q".toByteArray(Charsets.US_ASCII)
        beginObject(contentId)
        out.writeAscii("<< /Length ${content.size} >>\nstream\n")
        out.write(content)
        out.writeAscii("\nendstream\nendobj\n")

        beginObject(pageId)
        out.writeAscii(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $w $h] " +
                "/Resources << /XObject << /Im0 $imageId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n"
        )
        pageIds += pageId
    }

    /**
     * Adds one page by streaming [jpeg] (whole file, copied as-is) without decoding it.
     * [orientation] is the EXIF value; it is applied by the page matrix, not by touching pixels.
     * shortcut: Ultra HDR/MPO JPEGs are copied whole, including data after the first EOI (gain map);
     * upgrade if a viewer chokes on them.
     */
    internal fun addJpegPage(jpeg: InputStream, info: JpegInfo, orientation: Int) {
        check(!closed) { "Writer already closed" }
        val swap = orientation in 5..8
        val dw = (if (swap) info.height else info.width).toFloat()
        val dh = (if (swap) info.width else info.height).toFloat()
        val s = minOf(1f, 8192f / maxOf(dw, dh))
        val pw = dw * s
        val ph = dh * s
        val imageId = nextId++
        val lengthId = nextId++
        val contentId = nextId++
        val pageId = nextId++

        beginObject(imageId)
        out.writeAscii(
            "<< /Type /XObject /Subtype /Image /Width ${info.width} /Height ${info.height} " +
                "/ColorSpace /${if (info.components == 1) "DeviceGray" else "DeviceRGB"} " +
                "/BitsPerComponent 8 /Filter /DCTDecode /Length $lengthId 0 R >>\nstream\n"
        )
        val before = out.count
        jpeg.copyTo(out, 64 * 1024)
        val length = out.count - before
        out.writeAscii("\nendstream\nendobj\n")
        beginObject(lengthId)
        out.writeAscii("$length\nendobj\n")

        val m = orientationMatrix(orientation, pw, ph).joinToString(" ") { fmt(it) }
        val content = "q $m cm /Im0 Do Q".toByteArray(Charsets.US_ASCII)
        beginObject(contentId)
        out.writeAscii("<< /Length ${content.size} >>\nstream\n")
        out.write(content)
        out.writeAscii("\nendstream\nendobj\n")

        beginObject(pageId)
        out.writeAscii(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${fmt(pw)} ${fmt(ph)}] " +
                "/Resources << /XObject << /Im0 $imageId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n"
        )
        pageIds += pageId
    }

    val pageCount: Int get() = pageIds.size

    override fun close() {
        if (closed) return
        closed = true
        val useXrefStream = out.count > xrefStreamAfter
        beginObject(1)
        out.writeAscii(
            if (useXrefStream) "<< /Type /Catalog /Pages 2 0 R /Version /1.5 >>\nendobj\n"
            else "<< /Type /Catalog /Pages 2 0 R >>\nendobj\n"
        )
        beginObject(2)
        out.writeAscii("<< /Type /Pages /Kids [${pageIds.joinToString(" ") { "$it 0 R" }}] /Count ${pageIds.size} >>\nendobj\n")

        if (useXrefStream) {
            val xrefId = nextId++
            val size = nextId
            val xrefOffset = out.count
            offsets[xrefId] = xrefOffset
            val body = ByteArrayOutputStream(size * 11)
            body.write(0); repeat(8) { body.write(0) }; body.write(0xFF); body.write(0xFF)
            for (id in 1 until size) {
                body.write(1)
                val off = offsets.getValue(id)
                for (shift in 56 downTo 0 step 8) body.write((off ushr shift).toInt() and 0xFF)
                body.write(0); body.write(0)
            }
            out.writeAscii("$xrefId 0 obj\n<< /Type /XRef /Size $size /W [1 8 2] /Root 1 0 R /Length ${body.size()} >>\nstream\n")
            out.write(body.toByteArray())
            out.writeAscii("\nendstream\nendobj\nstartxref\n$xrefOffset\n%%EOF\n")
        } else {
            val xrefOffset = out.count
            val size = nextId
            val sb = StringBuilder("xref\n0 $size\n0000000000 65535 f \n")
            for (id in 1 until size) {
                sb.append(String.format(Locale.US, "%010d 00000 n \n", offsets.getValue(id)))
            }
            sb.append("trailer\n<< /Size $size /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
            out.writeAscii(sb.toString())
        }
        out.close()
    }

    private fun beginObject(id: Int) {
        offsets[id] = out.count
        out.writeAscii("$id 0 obj\n")
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)

    private class CountingOutputStream(private val target: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) { target.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { target.write(b, off, len); count += len }
        override fun flush() = target.flush()
        override fun close() = target.close()

        fun writeAscii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    }
}

internal data class JpegInfo(val width: Int, val height: Int, val components: Int)

/**
 * Reads size and component count from a baseline/progressive 8-bit Gray or RGB JPEG header.
 * Returns null for anything a PDF viewer might not handle (CMYK, 12-bit, lossless, arithmetic) or bad data.
 * shortcut: CMYK JPEGs fall back to the decode path; upgrade by adding /Decode [1 0 ...] for Adobe CMYK.
 */
internal fun readJpegInfo(input: InputStream): JpegInfo? {
    fun byte(): Int = input.read()
    if (byte() != 0xFF || byte() != 0xD8) return null
    var scanned = 2L
    while (scanned <= 4L * 1024 * 1024) {
        var m = byte()
        if (m != 0xFF) return null
        while (m == 0xFF) { m = byte(); scanned++ }
        if (m < 0) return null
        scanned++
        if (m in 0xD0..0xD7 || m == 0x01) continue
        if (m == 0xD9 || m == 0xDA) return null
        val hi = byte(); val lo = byte()
        if (hi < 0 || lo < 0) return null
        val len = (hi shl 8) or lo
        if (len < 2) return null
        scanned += len
        val isSof = m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC
        if (isSof) {
            if (m > 0xC2 || len < 8) return null
            val b = ByteArray(6)
            var got = 0
            while (got < 6) { val n = input.read(b, got, 6 - got); if (n < 0) return null; got += n }
            val precision = b[0].toInt() and 0xFF
            val height = ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() and 0xFF)
            val width = ((b[3].toInt() and 0xFF) shl 8) or (b[4].toInt() and 0xFF)
            val comps = b[5].toInt() and 0xFF
            return if (precision == 8 && width > 0 && height > 0 && (comps == 1 || comps == 3)) JpegInfo(width, height, comps) else null
        }
        var left = len - 2L
        while (left > 0) {
            val n = input.skip(left)
            if (n > 0) left -= n else if (byte() < 0) return null else left--
        }
    }
    return null
}

/**
 * The `cm` numbers [a b c d e f] that draw the unit-square image upright on a W x H display page
 * for EXIF [orientation]. Unknown values are treated as 1.
 */
internal fun orientationMatrix(orientation: Int, w: Float, h: Float): FloatArray = when (orientation) {
    2 -> floatArrayOf(-w, 0f, 0f, h, w, 0f)
    3 -> floatArrayOf(-w, 0f, 0f, -h, w, h)
    4 -> floatArrayOf(w, 0f, 0f, -h, 0f, h)
    5 -> floatArrayOf(0f, -h, -w, 0f, w, h)
    6 -> floatArrayOf(0f, -h, w, 0f, 0f, h)
    7 -> floatArrayOf(0f, h, w, 0f, 0f, 0f)
    8 -> floatArrayOf(0f, h, -w, 0f, w, 0f)
    else -> floatArrayOf(w, 0f, 0f, h, 0f, 0f)
}
