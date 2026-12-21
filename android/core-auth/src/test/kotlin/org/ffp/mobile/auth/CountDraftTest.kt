package org.ffp.mobile.auth

import org.junit.Assert.*
import org.junit.Test

class CountDraftTest {
    @Test fun physicalQuantities() {
        for (text in listOf("", "0", "0.0", "922337203685477.5807"))
            assertTrue(validPhysical(text))
        for (text in listOf(" ", "-2","1e3","1.","922337203685477.5808","1.23456","NaN","4,2","1.2.3"))
            assertFalse(validPhysical(text))
    }
}
