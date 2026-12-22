package org.ffp.mobile.auth

import com.google.gson.Gson
import org.ffp.mobile.network.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class InventoryCacheTest {
    @Test fun emptySearchAndLocalNetwork() {
        assertFalse(InventoryRequest().parameters().containsKey("search"))
        assertFalse(InventoryRequest(search = "  ", records = true).parameters().containsKey("search"))
        assertEquals("rice", InventoryRequest(search = " rice ").parameters()["search"])
        assertEquals("https://mobile-api.ffpja.org/", privateEndpoint(KRATOS_ENDPOINT))
        assertFalse(canReachInventory(KRATOS_ENDPOINT, false))
        assertNotEquals(KRATOS_ENDPOINT, MockSignIn.isolatedEndpoint)
        assertEquals(MockSignIn.available, canReachInventory("https://localhost:7241/", false))
        assertFalse(canReachInventory("https://warehouse.example/", false))
        assertTrue(canReachInventory("https://warehouse.example/", true))
    }

    @Test fun decimalJsonIsolationAndFailedRefresh() {
        val json = """{"warehouseId":4,"page":1,"size":30,"total":1,"retrievedAt":"2026-01-01T10:00:00Z",
            "rows":[{"id":12,"name":"Rice","unit":"kg","onHand":123456789.123456789,"lines":1}]}"""
        val gson = Gson()
        val page = gson.fromJson(json, InventoryPage::class.java)
        val req = InventoryRequest(4)
        val saved = InventorySnapshot("https://bridge/","alice",listOf(WarehouseOption(4,"A","A")),emptyList()).save(req,page)
        val restored = gson.fromJson(gson.toJson(saved),InventorySnapshot::class.java)
        assertTrue(restored.matches("https://bridge/","alice"))
        assertFalse(restored.matches("https://bridge/","bob"))
        assertFalse(restored.matches("https://other/","alice"))
        assertTrue(runCatching { restored.save(req,page.copy(warehouseId=5)) }.isFailure)
        assertEquals(BigDecimal("123456789.123456789"),restored.pages.single().value.rows.single().onHand)
        assertNull(restored.pages.single().value.rows.single().available)
        assertTrue(restored.restrict(emptyList()).pages.isEmpty())
        val demo = restored.warehouses.map { it.copy(demoData = true) }
        assertTrue(restored.restrict(demo).pages.isEmpty())
        assertTrue(runCatching { restored.save(req,page.copy(demoData=true)) }.isFailure)
    }
}
