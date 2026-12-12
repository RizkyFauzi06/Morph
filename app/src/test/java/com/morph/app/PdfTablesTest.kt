package com.morph.app

import com.morph.app.core.*
import org.junit.Assert.*
import org.junit.Test

/** PBI 6.9: pure-JVM ruled-table recognition and layout integration tests. */
class PdfTablesTest {

    private fun ruleObjects(
        vararg boxes: FloatArray,
        pageL: Float = 0f,
        pageB: Float = 0f,
        pageR: Float = 600f,
        pageT: Float = 800f
    ): DoubleArray {
        val out = ArrayList<Double>(5 + boxes.size * 8)
        out += pageL.toDouble()
        out += pageB.toDouble()
        out += pageR.toDouble()
        out += pageT.toDouble()
        out += 0.0
        for (b in boxes) {
            out += Pdfium.RULE.toDouble()
            out += b[0].toDouble()
            out += b[1].toDouble()
            out += b[2].toDouble()
            out += b[3].toDouble()
            out += 0.0
            out += 0.0
            out += 0.0
        }
        return out.toDoubleArray()
    }

    private fun grid3x3Rules(
        xs: FloatArray = floatArrayOf(50f, 150f, 250f, 350f),
        ys: FloatArray = floatArrayOf(700f, 670f, 640f, 610f)
    ): List<PdfRule> {
        val rules = ArrayList<PdfRule>()
        for (y in ys) rules += PdfRule(true, y, xs.first(), xs.last())
        for (x in xs) rules += PdfRule(false, x, ys.last(), ys.first())
        return rules
    }

    private fun appendChars(
        out: MutableList<Float>,
        text: String,
        x: Float,
        yTop: Float,
        size: Float = 11f,
        bold: Boolean = false
    ) {
        val w = size * 0.5f
        text.forEachIndexed { idx, c ->
            out += c.code.toFloat()
            out += x + idx * w
            out += yTop - size
            out += x + (idx + 1) * w
            out += yTop
            out += size
            out += if (bold) 1f else 0f
        }
    }

    private fun textRun(s: String, bold: Boolean = false): List<DocInline> =
        listOf(DocInline.Text(s, if (bold) DocStyle.BOLD else 0))

    @Test
    fun plainGrid() {
        val grid = PdfTables.grids(grid3x3Rules()).single()
        val cells = listOf(
            textRun("Kol1", bold = true), textRun("Kol2", bold = true), textRun("Kol3", bold = true),
            textRun("a"), textRun("b"), textRun("c"),
            textRun("d"), textRun("e"), textRun("f")
        )
        val table = PdfTables.table(grid, cells)!!
        assertEquals(3, table.rows.size)
        assertTrue(table.rows[0].header)
        assertFalse(table.rows[1].header)
        assertEquals(listOf("Kol1", "Kol2", "Kol3"), table.rows[0].cells.map { DocRenderer.plainInline(it.content) })
        assertEquals(listOf("a", "b", "c"), table.rows[1].cells.map { DocRenderer.plainInline(it.content) })
        assertEquals(listOf("d", "e", "f"), table.rows[2].cells.map { DocRenderer.plainInline(it.content) })
        val plain = DocRenderer.plainText(DocBook(listOf(table)), "")
        assertTrue(plain, "a | b | c" in plain)
        assertTrue(plain, "d | e | f" in plain)
    }

    @Test
    fun thinBoxesAreLines() {
        val xs = floatArrayOf(50f, 150f, 250f, 350f)
        val ys = floatArrayOf(700f, 670f, 640f, 610f)
        val boxes = ArrayList<FloatArray>()
        for (y in ys) boxes += floatArrayOf(xs.first(), y - 0.5f, xs.last(), y + 0.5f)
        for (x in xs) boxes += floatArrayOf(x - 0.5f, ys.last(), x + 0.5f, ys.first())
        // Large cell shading box (100 x 30 pt) must be ignored as a rule
        boxes += floatArrayOf(50f, 670f, 150f, 700f)

        val rules = PdfTables.rules(ruleObjects(*boxes.toTypedArray()))
        assertEquals(8, rules.size)
        val grid = PdfTables.grids(rules).single()
        assertEquals(4, grid.xs.size)
        assertEquals(4, grid.ys.size)
    }

    @Test
    fun mergedHeaderSpansColumns() {
        val grid = PdfTables.grids(grid3x3Rules()).single()
        grid.rightEdge[0][0] = false
        val cells = listOf(
            textRun("Gabungan", bold = true), emptyList(), textRun("Kanan", bold = true),
            textRun("a"), textRun("b"), textRun("c"),
            textRun("d"), textRun("e"), textRun("f")
        )
        val table = PdfTables.table(grid, cells)!!
        assertTrue(table.rows[0].header)
        assertEquals(2, table.rows[0].cells.size)
        assertEquals(2, table.rows[0].cells[0].span)
        assertEquals(1, table.rows[0].cells[1].span)
        assertEquals("Gabungan", DocRenderer.plainInline(table.rows[0].cells[0].content))
        val xhtml = DocRenderer.xhtml(listOf(table), null)
        assertTrue(xhtml, "colspan=\"2\"" in xhtml)
    }

    @Test
    fun verticalMergeKeepsTextOnce() {
        val grid = PdfTables.grids(grid3x3Rules()).single()
        grid.bottomEdge[0][0] = false
        val cells = listOf(
            textRun("Atas"), textRun("b1"), textRun("c1"),
            textRun("Bawah"), textRun("b2"), textRun("c2"),
            textRun("a3"), textRun("b3"), textRun("c3")
        )
        val table = PdfTables.table(grid, cells)!!
        assertEquals("Atas Bawah", DocRenderer.plainInline(table.rows[0].cells[0].content))
        assertEquals("", DocRenderer.plainInline(table.rows[1].cells[0].content))
        val plain = DocRenderer.plainText(DocBook(listOf(table)), "")
        assertEquals(1, Regex("Atas Bawah").findAll(plain).count())
        assertEquals(1, Regex("Bawah").findAll(plain).count())
    }

    @Test
    fun pageFrameIsNotATable() {
        val xs = floatArrayOf(40f, 300f, 560f)
        val ys = floatArrayOf(760f, 700f, 40f)
        val rules = ArrayList<PdfRule>()
        for (y in ys) rules += PdfRule(true, y, xs.first(), xs.last())
        for (x in xs) rules += PdfRule(false, x, ys.last(), ys.first())
        val grid = PdfTables.grids(rules).single()

        val longBody = "Ini isi paragraf panjang di dalam bingkai halaman. ".repeat(15)
        assertNull(
            PdfTables.table(
                grid,
                listOf(
                    textRun("Judul"), textRun("Bab"),
                    textRun(longBody), textRun("Catatan")
                )
            )
        )

        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            appendChars(this, "Judul\n", 50f, 740f)
            appendChars(this, "Bab\n", 320f, 740f)
            repeat(20) { lineIdx ->
                appendChars(
                    this,
                    "Ini isi paragraf panjang bingkai $lineIdx.\n",
                    50f,
                    660f - lineIdx * 16f
                )
            }
            appendChars(this, "Catatan\n", 320f, 660f)
        }.toFloatArray()

        val withoutFrame = PdfLayout().apply { addPage(chars) }.build()
        val withFrame = PdfLayout().apply { addPage(chars, grids = listOf(grid)) }.build()
        assertEquals(
            DocRenderer.plainText(withoutFrame, ""),
            DocRenderer.plainText(withFrame, "")
        )
    }

    @Test
    fun brokenLinesStillMakeOneGrid() {
        val rules = ArrayList<PdfRule>()
        val ys = floatArrayOf(700f, 670f, 640f, 610f)
        val xs = floatArrayOf(50f, 150f, 250f, 350f)
        for (y in ys) {
            rules += PdfRule(true, y, 50f, 199f)
            rules += PdfRule(true, y, 201f, 350f) // 2 pt gap
        }
        for (x in xs) {
            rules += PdfRule(false, x, 610f, 654f)
            rules += PdfRule(false, x, 656f, 700f) // 2 pt gap
        }
        val grids = PdfTables.grids(rules)
        assertEquals(1, grids.size)
        val g = grids[0]
        assertEquals(4, g.xs.size)
        assertEquals(4, g.ys.size)
        assertTrue(g.rightEdge.all { row -> row.all { it } })
        assertTrue(g.bottomEdge.all { row -> row.all { it } })
    }

    @Test
    fun wrappedBoldHeaderAndHyphenInsideCellWork() {
        val grid = PdfTables.grids(
            grid3x3Rules(
                xs = floatArrayOf(50f, 200f, 350f),
                ys = floatArrayOf(700f, 650f, 600f)
            )
        ).single()
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            // Header row with wrapped bold text (no \n inside cell box)
            appendChars(this, "Nama", 60f, 690f, bold = true)
            appendChars(this, "Lengkap", 60f, 674f, bold = true)
            appendChars(this, "Nilai", 210f, 690f, bold = true)
            // Body row with hyphenated wrapped word inside cell
            appendChars(this, "kemer-", 60f, 640f)
            appendChars(this, "dekaan", 60f, 624f)
            appendChars(this, "95", 210f, 640f)
        }.toFloatArray()

        val book = PdfLayout().apply { addPage(chars, grids = listOf(grid)) }.build()
        val table = book.blocks.single() as DocBlock.Table
        assertTrue(table.rows[0].header)
        assertEquals("Nama Lengkap", DocRenderer.plainInline(table.rows[0].cells[0].content))
        assertEquals("kemerdekaan", DocRenderer.plainInline(table.rows[1].cells[0].content))
        assertEquals("95", DocRenderer.plainInline(table.rows[1].cells[1].content))
    }

    @Test
    fun alignedColumnsBecomeATable() {
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            val rows = listOf(
                listOf("Produk", "Stok", "Harga") to true,
                listOf("a", "b", "c") to false,
                listOf("d", "e", "f") to false,
                listOf("g", "h", "i") to false
            )
            val xs = floatArrayOf(50f, 180f, 300f)
            rows.forEachIndexed { r, (cols, bold) ->
                val y = 700f - r * 20f
                cols.forEachIndexed { c, s -> appendChars(this, s, xs[c], y, bold = bold) }
                appendChars(this, "\n", xs.last() + 50f, y)
            }
        }.toFloatArray()

        val grids = PdfTables.aligned(chars) { false }
        assertEquals(1, grids.size)
        val g = grids[0]
        assertEquals(4, g.xs.size)
        assertEquals(5, g.ys.size)
        assertTrue(g.rightEdge.all { row -> row.all { it } })
        assertTrue(g.bottomEdge.all { row -> row.all { it } })

        val book = PdfLayout().apply { addPage(chars) }.build()
        val table = book.blocks.single() as DocBlock.Table
        assertEquals(4, table.rows.size)
        assertTrue(table.rows[0].header)
        assertTrue("a | b | c" in DocRenderer.plainText(book, ""))
    }

    @Test
    fun wrappedCellStaysInItsRow() {
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            appendChars(this, "Kode", 50f, 700f, bold = true)
            appendChars(this, "Keterangan", 160f, 700f, bold = true)
            appendChars(this, "Nilai\n", 360f, 700f, bold = true)

            appendChars(this, "R1", 50f, 680f)
            appendChars(this, "Baris satu", 160f, 680f)
            appendChars(this, "10\n", 360f, 680f)

            // Continuation line: col 0 is empty, sits <= 1.3 * lineDist below (14 <= 1.3 * 20)
            appendChars(this, "lanjutannya\n", 160f, 666f)

            appendChars(this, "R2", 50f, 646f)
            appendChars(this, "Baris dua", 160f, 646f)
            appendChars(this, "20\n", 360f, 646f)
        }.toFloatArray()

        val grids = PdfTables.aligned(chars) { false }
        assertEquals(1, grids.size)
        assertEquals(4, grids[0].ys.size) // 3 logical rows

        val book = PdfLayout().apply { addPage(chars) }.build()
        val table = book.blocks.single() as DocBlock.Table
        assertEquals(3, table.rows.size)
        assertEquals("Baris satu lanjutannya", DocRenderer.plainInline(table.rows[1].cells[1].content))
    }

    @Test
    fun twoColumnArticleIsNotATable() {
        fun buildTwoCol(colByCol: Boolean): FloatArray {
            val out = ArrayList<Float>().apply { add(600f); add(800f) }
            if (colByCol) {
                for (r in 0 until 30) {
                    val y = 760f - r * 14f
                    appendChars(out, "Kolom kiri baris ${r.toString().padStart(2, '0')} berisi kalimat panjang sekali.\n", 40f, y, size = 10f)
                }
                for (r in 0 until 30) {
                    val y = 760f - r * 14f
                    appendChars(out, "Kolom kanan baris ${r.toString().padStart(2, '0')} juga berisi teks panjang.\n", 330f, y, size = 10f)
                }
            } else {
                for (r in 0 until 30) {
                    val y = 760f - r * 14f
                    appendChars(out, "Kolom kiri baris ${r.toString().padStart(2, '0')} berisi kalimat panjang sekali.", 40f, y, size = 10f)
                    appendChars(out, "Kolom kanan baris ${r.toString().padStart(2, '0')} juga berisi teks panjang.\n", 330f, y, size = 10f)
                }
            }
            return out.toFloatArray()
        }
        assertTrue(PdfTables.aligned(buildTwoCol(false)) { false }.isEmpty())
        assertTrue(PdfTables.aligned(buildTwoCol(true)) { false }.isEmpty())
    }

    @Test
    fun numberedListIsNotATable() {
        val numbered = ArrayList<Float>().apply {
            add(600f); add(800f)
            for (n in 1..4) {
                val y = 700f - n * 18f
                appendChars(this, "$n.", 50f, y)
                appendChars(this, "Butir daftar bernomor ke $n.\n", 95f, y)
            }
        }.toFloatArray()
        assertTrue(PdfTables.aligned(numbered) { false }.isEmpty())

        val bulleted = ArrayList<Float>().apply {
            add(600f); add(800f)
            for (n in 1..4) {
                val y = 700f - n * 18f
                appendChars(this, "•", 50f, y)
                appendChars(this, "Butir daftar bertanda ke $n.\n", 95f, y)
            }
        }.toFloatArray()
        assertTrue(PdfTables.aligned(bulleted) { false }.isEmpty())
    }

    @Test
    fun threeColumnArticleIsNotATable() {
        val chars = ArrayList<Float>().apply {
            add(700f); add(800f)
            for (r in 0 until 25) {
                val y = 760f - r * 14f
                appendChars(this, "Kolom satu baris ${r.toString().padStart(2, '0')} teks penuh.", 30f, y, size = 9f)
                appendChars(this, "Kolom dua baris ${r.toString().padStart(2, '0')} teks penuh.", 240f, y, size = 9f)
                appendChars(this, "Kolom tiga baris ${r.toString().padStart(2, '0')} teks penuh.\n", 450f, y, size = 9f)
            }
        }.toFloatArray()
        assertTrue(PdfTables.aligned(chars) { false }.isEmpty())
    }

    @Test
    fun labelAndLongTextIsATable() {
        val chars = ArrayList<Float>().apply {
            add(600f); add(800f)
            val rows = listOf(
                "Nama" to "Budi Santoso yang bekerja di bagian pengembangan sistem.",
                "Alamat" to "Jalan Merdeka nomor empat puluh lima Jakarta Pusat.",
                "Status" to "Aktif mengikuti seluruh rangkaian kegiatan tahun ini.",
                "Catatan" to "Sudah menyelesaikan semua tahap evaluasi dokumen akhir."
            )
            var y = 700f
            for ((label, desc) in rows) {
                appendChars(this, label, 50f, y, size = 10f)
                appendChars(this, desc + "\n", 160f, y, size = 10f)
                y -= 18f
            }
        }.toFloatArray()

        val grids = PdfTables.aligned(chars) { false }
        assertEquals(1, grids.size)
        val book = PdfLayout().apply { addPage(chars) }.build()
        val table = book.blocks.single() as DocBlock.Table
        assertEquals(4, table.rows.size)
        assertEquals(2, table.rows[0].cells.size)
        assertEquals("Nama", DocRenderer.plainInline(table.rows[0].cells[0].content))
    }

    @Test
    fun nestedGridIsTooComplex() {
        val rules = ArrayList<PdfRule>()
        // Outer 2x2 grid: xs [50, 200, 400], ys [700, 620, 500]
        for (y in floatArrayOf(700f, 620f, 500f)) rules += PdfRule(true, y, 50f, 400f)
        for (x in floatArrayOf(50f, 200f, 400f)) rules += PdfRule(false, x, 500f, 700f)
        // Inner 2x2 grid inside outer cell (1, 1): xs [220, 300, 380], ys [600, 560, 520]
        for (y in floatArrayOf(600f, 560f, 520f)) rules += PdfRule(true, y, 220f, 380f)
        for (x in floatArrayOf(220f, 300f, 380f)) rules += PdfRule(false, x, 520f, 600f)

        val grids = PdfTables.grids(rules)
        assertEquals(1, grids.size)
        assertTrue(grids[0].tooComplex)

        // > 30% vertically merged cells -> tooComplex
        val gVertical = PdfTables.grids(grid3x3Rules()).single()
        gVertical.bottomEdge[0][0] = false // 2 cells
        gVertical.bottomEdge[0][1] = false // +2 cells = 4/9 (44% > 30%)
        assertTrue(gVertical.tooComplex)

        // L-shaped non-rectangular merge -> tooComplex
        val gLShape = PdfTables.grids(grid3x3Rules()).single()
        gLShape.rightEdge[0][0] = false
        gLShape.bottomEdge[0][0] = false
        assertTrue(gLShape.tooComplex)
    }

    @Test
    fun simpleMergeIsNotTooComplex() {
        val g = PdfTables.grids(grid3x3Rules()).single()
        g.rightEdge[0][0] = false // simple 1x2 horizontal header merge
        g.bottomEdge[1][2] = false // 2/9 = 22% <= 30%, rectangular 2x1 vertical merge
        assertFalse(g.tooComplex)
    }
}
