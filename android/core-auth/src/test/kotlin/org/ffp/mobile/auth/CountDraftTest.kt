package org.ffp.mobile.auth

import org.junit.Assert.*
import org.junit.Test
import org.ffp.mobile.network.BlindSheet
import org.ffp.mobile.network.CountHeader
import org.ffp.mobile.network.TeamScope

class CountDraftTest {
    @Test fun defaultZerosPreserveManualCountsAndNewItems() {
        val edits = mapOf(2L to "42.7500", 3L to "0")
        assertEquals(mapOf(1L to "0", 2L to "42.7500", 3L to "0", -1L to "0"),
            physicalSnapshot(listOf(1L,2L,3L,-1L), edits))
        assertEquals(mapOf(1L to "0"), physicalSnapshot(listOf(1L), emptyMap()))
        assertTrue(runCatching { physicalSnapshot(listOf(1L), edits) }.isFailure)
        assertTrue(runCatching { physicalSnapshot(listOf(1L), mapOf(1L to "bad")) }.isFailure)
    }
    @Test fun recountLeavesOtherQuantitiesReadOnly() {
        val team=TeamScope(5,1,"Annual","Pair 1","B","Main","01","Leader",listOf("Counter"))
        val header=CountHeader(4503599627370499L,1,"Main","123","Stock",null,null,2,team=team)
        val sheet=BlindSheet(header,emptyList(),canSubmit=true,previous=mapOf(7L to "0",8L to "42.125"),
            readOnlyLines=setOf(8L))
        assertEquals("0",sheet.previous?.get(7L))
        assertFalse(sheet.editableLine(8))
        assertTrue(sheet.editableLine(7))
        assertFalse(sheet.copy(canSubmit=false).editableLine(7))
        assertFalse(sheet.copy(readOnlyLines=null).editableLine(7))
    }

    @Test fun physicalQuantities() {
        for (text in listOf("", "0", "0.0", "922337203685477.5807"))
            assertTrue(validPhysical(text))
        for (text in listOf(" ", "-2","1e3","1.","922337203685477.5808","1.23456","NaN","4,2","1.2.3"))
            assertFalse(validPhysical(text))
    }
}
