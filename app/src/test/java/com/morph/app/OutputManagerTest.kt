package com.morph.app

import com.morph.app.core.ConversionValidator
import com.morph.app.core.OutputManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutputManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testCleanTempFiles() {
        val f1 = tempFolder.newFile("temp1.tmp")
        val f2 = tempFolder.newFile("temp2.tmp")
        assertTrue(f1.exists())
        assertTrue(f2.exists())

        OutputManager.cleanTempFiles(f1, f2)
        assertFalse(f1.exists())
        assertFalse(f2.exists())
    }

    @Test
    fun staleTempCleanupOnlyDeletesMorphWorkFiles() {
        val tmp = tempFolder.newFolder("morph_tmp")
        val cache = tempFolder.newFolder("cache")
        val leftovers = listOf(
            java.io.File(tmp, "in_media_ab12cd34.mp4"),
            java.io.File(tmp, "x264_es_0f1e2d3c.h264"),
            java.io.File(cache, "pdf_page_3_deadbeef.png") // pre-1.1.0 location
        )
        val keep = listOf(
            java.io.File(cache, "notes.txt"),                 // not ours
            java.io.File(cache, "in_media_ABCDEFGH.mp4"),     // not an 8-hex id
            java.io.File(tmp, "My Video_ab12cd34.mp4")        // space: never produced by createTempFile
        )
        (leftovers + keep).forEach { it.writeText("x") }
        java.io.File(cache, "pipes").mkdirs() // FFmpegKit's pipe folder must survive

        assertEquals(3, OutputManager.deleteStaleTempFiles(listOf(tmp, cache)))
        leftovers.forEach { assertFalse(it.name, it.exists()) }
        keep.forEach { assertTrue(it.name, it.exists()) }
        assertTrue(java.io.File(cache, "pipes").isDirectory)
    }

    @Test
    fun testValidationForEmptyAndNonExistentFiles() {
        val nonExistent = tempFolder.root.resolve("does_not_exist.mp4")
        val result1 = ConversionValidator.validateFile(nonExistent, "mp4")
        assertTrue(result1 is ConversionValidator.ValidationResult.Invalid)

        val emptyFile = tempFolder.newFile("empty.txt")
        val result2 = ConversionValidator.validateFile(emptyFile, "txt")
        assertTrue(result2 is ConversionValidator.ValidationResult.Invalid)

        val validTxt = tempFolder.newFile("valid.txt")
        validTxt.writeText("Morph conversion output text content.")
        val result3 = ConversionValidator.validateFile(validTxt, "txt")
        assertTrue(result3 is ConversionValidator.ValidationResult.Valid)
    }

    // --- PBI 6.1: output names ---

    @Test
    fun collisionsGetUnderscoreNumberSuffix() {
        assertEquals("Laporan.pdf", OutputManager.buildFileName("Laporan", "pdf", 0, keepOriginalName = true))
        assertEquals("Laporan_1.pdf", OutputManager.buildFileName("Laporan", "pdf", 1, keepOriginalName = true))
        assertEquals("Laporan_2.pdf", OutputManager.buildFileName("Laporan", "pdf", 2, keepOriginalName = true))
    }

    @Test
    fun keepNameOffMarksTheOutput() {
        assertEquals("Laporan_morph_converted.pdf", OutputManager.buildFileName("Laporan", "pdf", 0, keepOriginalName = false))
        assertEquals("Laporan_morph_converted_1.pdf", OutputManager.buildFileName("Laporan", "pdf", 1, keepOriginalName = false))
    }

    @Test
    fun typedOutputNameReplacesTheInputName() {
        assertEquals("Video Liburan.mp4", OutputManager.outputNameFor("Video Liburan.mp4", null))
        assertEquals("Trip Bali.mp4", OutputManager.outputNameFor("Video Liburan.mp4", "  Trip Bali  "))
        // A dot inside the typed name is not taken for an extension
        assertEquals("v1.2 final", OutputManager.sanitizedBaseName(OutputManager.outputNameFor("scan.pdf", "v1.2 final")))
        // Blank counts as "not typed"
        assertEquals("scan.pdf", OutputManager.outputNameFor("scan.pdf", "   "))
    }

    @Test
    fun baseNameOfExtensionlessFileIsTheNameItself() {
        // Was "file" for any name without a dot
        assertEquals("IMG-2026", OutputManager.sanitizedBaseName("IMG-2026"))
        assertEquals("Foto", OutputManager.sanitizedBaseName(OutputManager.outputNameFor("IMG-2026", "Foto")))
        assertEquals("a_b", OutputManager.sanitizedBaseName("a/b.png"))
    }

    @Test
    fun fileNameValidation() {
        assertEquals(OutputManager.FileNameError.Empty, OutputManager.fileNameError(""))
        assertEquals(OutputManager.FileNameError.Empty, OutputManager.fileNameError("   "))
        assertEquals(OutputManager.FileNameError.InvalidChars, OutputManager.fileNameError("a:b"))
        assertEquals(OutputManager.FileNameError.InvalidChars, OutputManager.fileNameError("a/b"))
        assertEquals(OutputManager.FileNameError.InvalidChars, OutputManager.fileNameError("a\nb"))
        assertEquals(OutputManager.FileNameError.TooLong, OutputManager.fileNameError("x".repeat(OutputManager.MAX_BASE_NAME_LENGTH + 1)))
        assertNull(OutputManager.fileNameError("Laporan Akhir 2026"))
        assertNull(OutputManager.fileNameError("x".repeat(OutputManager.MAX_BASE_NAME_LENGTH)))
    }
}
