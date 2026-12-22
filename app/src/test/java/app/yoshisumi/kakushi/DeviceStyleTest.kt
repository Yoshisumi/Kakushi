package app.yoshisumi.kakushi

import org.junit.Assert.*
import org.junit.Test

class DeviceStyleTest {
    @Test fun phone3Builds() {
        for (build in listOf("C5.0-261127-1550", "Metroid-C5.1-261127-1550", "Metroid_C5.0-261127-1550",
            "Nothing OS 5", "Nothing OS 5.0.1", "Nothing OS C5.0")) {
            assertTrue(build, supportsNothing("Nothing", "A024", build))
        }
    }

    @Test fun rejectOtherModelsAndBrands() {
        for (model in listOf("A065", "A024P", "A069", "Nothing Phone (3a)", "")) {
            assertFalse(supportsNothing("Nothing", model, "C5.0-261127-1550"))
        }
        assertFalse(supportsNothing("Other", "A024", "C5.0-261127-1550"))
    }

    @Test fun unknownOrOtherVersionsKeepMaterial() {
        for (build in listOf("", "unknown", "Android 17", "B4.1-260414", "Nothing OS 50", "D6.0", "CQ2A.260522.002",
            "CustomROM-5.1-202612", "Custom-C5.1", "5.0", "Nothing OS 4.0-5.0")) {
            assertFalse(build, supportsNothing("Nothing", "A024", build))
        }
    }
}
