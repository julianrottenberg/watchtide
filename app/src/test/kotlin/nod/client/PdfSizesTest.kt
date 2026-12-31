package nod.client

import nod.client.pdf.PdfSize
import nod.client.pdf.PdfSizes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The memory for a page is measured before anything is known about the page. */
class PdfSizesTest {
    @Test
    fun aPageFitsTheWidthAndTheMemory() {
        val memory = PdfSizes.memoryFor(1_600)
        assertEquals(PdfSize(1_600, 2_264), PdfSizes.fit(595, 842, 1_600, memory))
        for ((wide, high) in listOf(595 to 842, 842 to 595, 1 to 14_400, 14_400 to 1, 100 to 5_000)) {
            val size = PdfSizes.fit(wide, high, 1_600, memory)
            assertTrue("$wide x $high gives $size", size.width in 1..1_600 && size.height >= 1)
            assertEquals(size, PdfSizes.checked(size.width, size.height, memory))
        }
    }

    @Test
    fun anImpossibleAnswerIsRefused() {
        val memory = PdfSizes.memoryFor(100)
        assertNull(PdfSizes.checked(100, 201, memory))
        assertNull(PdfSizes.checked(0, 10, memory))
        assertNull(PdfSizes.checked(10, -1, memory))
        assertNull(PdfSizes.checked(Int.MAX_VALUE, Int.MAX_VALUE, memory))
    }
}
