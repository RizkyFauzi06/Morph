package com.morph.app

import com.morph.app.core.ImageOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageOrderTest {

    @Test
    fun numbersSortByValue() = assertEquals(
        listOf("IMG_2.jpg", "img_10.jpg", "IMG_0100.jpg", "IMG_99999999999999999999999.jpg"),
        listOf("IMG_0100.jpg", "IMG_99999999999999999999999.jpg", "img_10.jpg", "IMG_2.jpg").sortedWith(ImageOrder.naturalNames)
    )

    @Test
    fun plainNameComesBeforeItsNumberedCopy() = assertEquals(
        listOf("scan.jpg", "scan2.jpg", "scan10.jpg"),
        listOf("scan10.jpg", "scan2.jpg", "scan.jpg").sortedWith(ImageOrder.naturalNames)
    )

    @Test
    fun moveBothWays() {
        assertEquals(listOf(1, 2, 0, 3), ImageOrder.move(listOf(0, 1, 2, 3), 0, 2))
        assertEquals(listOf(3, 0, 1, 2), ImageOrder.move(listOf(0, 1, 2, 3), 3, 0))
    }

    @Test
    fun partKeepsOtherFilesInPlace() =
        assertEquals(listOf(4, 1, 2, 3, 0), ImageOrder.withPart(listOf(0, 1, 2, 3, 4), listOf(4, 2, 0)))

    @Test
    fun typedNameSurvivesReorder() {
        assertEquals("b", ImageOrder.nextName("a", "a", "b"))
        assertEquals("Laporan", ImageOrder.nextName("Laporan", "a", "b"))
    }
}
