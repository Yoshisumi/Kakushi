package app.yoshisumi.kakushi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGeoLayoutTest {
    @Test fun reserveAnEntireTextColumnOrStackBelowTheCode() {
        assertTrue(TvGeoLayout(576f, 436f, 1f).inline)
        assertTrue(TvGeoLayout(520f, 180f, 1.4f).inline)
        assertFalse(TvGeoLayout(576f, 436f, 2f).inline)
        assertFalse(TvGeoLayout(264f, 436f, 1f).inline)
    }

    @Test fun firstViewportFitsTheWholeSquareWithoutShrinkingForLargeFonts() {
        for (width in listOf(0f, 136f, 264f, 576f)) {
            for (height in listOf(0f, 150f, 222f, 436f)) {
                val normal = TvGeoLayout(width, height, 1f)
                assertTrue(normal.side in 0f..minOf(width, height))
                assertEquals(normal.side, TvGeoLayout(width, height, 2f).side, 0f)
            }
        }
        assertEquals(240f, TvGeoLayout(264f, 436f, 2f).side, 0f)
    }
}
