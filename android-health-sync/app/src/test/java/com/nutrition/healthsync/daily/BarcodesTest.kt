package com.nutrition.healthsync.daily

import org.junit.Assert.*
import org.junit.Test

class BarcodesTest {
    @Test fun equivalentsMatchWithoutChangingShortCodes() {
        assertEquals("042100005264", normalizedBarcode(" 00042100005264 "))
        assertEquals("042100005264", normalizedBarcode("0042100005264"))
        assertEquals("96385074", normalizedBarcode("96385074"))
        assertEquals("4006381333931", normalizedBarcode("4006381333931"))
        listOf("", "123", "04252614", "ABC85074", "96385075", "９６３８５０７４").forEach {
            assertNull(it, normalizedBarcode(it))
        }
    }

    @Test fun scannerExpandsUpceAndVerifiesTheExpandedCheckDigit() {
        assertEquals("042100005264", expandUpce("04252614"))
        assertEquals("012000003455", expandUpce("01234505"))
        assertEquals("012300000451", expandUpce("01234531"))
        assertEquals("012340000053", expandUpce("01234543"))
        assertEquals("012345000072", expandUpce("01234572"))
        assertEquals("112345000093", expandUpce("11234593"))
        assertNull(expandUpce("04252611"))
        assertNull(expandUpce("24252614"))
        assertNull(expandUpce("123456"))
        assertNull(expandUpce("0123a456"))
    }
}
