package org.ffp.mobile.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.ffp.mobile.auth.*
import org.ffp.mobile.network.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.Instant

class InventoryScreenTest {
    @get:Rule val compose = createComposeRule()
    private val account = AccountSession("Test",Instant.now().plusSeconds(600),
        setOf("inventory-reports"), accountId = "test")
    private val row = InventoryRow(8,"F-7","Fixture rice","kg","Good","2030-02-12",
        BigDecimal("12345.750"),BigDecimal("1200"),BigDecimal("11145.75"),1,2,"Sample box","S-100",null,category = "Food",subCategory = "Grains",location = "A-01")
    private val options = listOf(WarehouseOption(1,"A","Test warehouse"),WarehouseOption(2,"B","Second"))
    private fun capture(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"fixture-$name.png")
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }

    @Test fun inventoryColumnOrderAndLocation() {
        assertEquals(listOf("Warehouse","Category","SubCategory","Name","Description","Unit Of Measure",
            "Purpose","Condition","Location","Bin","Lot No","Date Received","Date Expired","On Hand","Pending",
            "Available","Item code","Container No"),StockColumn.entries.map { it.label })
        assertEquals("—",StockColumn.Location.value(row.copy(location = null),""))
        assertEquals("Multiple",StockColumn.Location.value(row.copy(location = null,multipleLocations = true),""))
        assertEquals("B-09",StockColumn.Bin.value(row.copy(bin = "B-09"),""))
        assertEquals("—",StockColumn.Bin.value(row,""))
        assertEquals("A-01",StockColumn.Location.value(row,""))
    }

    @Test fun inventorySelectionNavigationOfflineAndRefresh() {
        val online = mutableStateOf(true)
        val loaded = CompletableDeferred<Unit>()
        val source = object : InventorySource {
            override suspend fun read(account: AccountSession,request: InventoryRequest,online: Boolean): InventoryResult {
                loaded.await()
                if (request.search == "error") error("test")
                val rows = if (request.search == "missing") emptyList() else listOf(row)
                return InventoryResult(options,InventoryPage(request.warehouse ?: 1,"2026-01-01T12:00:00Z",
                    1,30,rows.size,rows),!online,if (online) null else "Offline")
            }
        }
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            if (open) InventoryScreen(source,account,online.value,{ open = false },{ fail() })
            else Dashboard("Warehouse Operations","Warehouse","Food For The Poor",menu(MobileApplication.WAREHOUSE),
                "Offline",{},{},{}) { op -> if (op.permission == "inventory-reports") ({ open = true }) else null }
        }
        compose.onNodeWithText("Inventory").performClick()
        compose.onNodeWithText("Loading…").assertExists()
        loaded.complete(Unit)
        compose.waitUntil(10000) { compose.onAllNodesWithText("Fixture rice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("12,345.75").assertExists()
        listOf("Name","Unit Of Measure","On Hand","Pending","Available").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Purpose").assertDoesNotExist()
        compose.onNodeWithText("inventory balance",substring = true).assertDoesNotExist()
        capture("inventory")
        compose.onNodeWithText("Columns").performClick()
        compose.onNodeWithText("Category").performScrollTo().performClick()
        compose.onNodeWithText("SubCategory").performScrollTo().performClick()
        compose.onNodeWithText("Location").performScrollTo().performClick()
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithText("Food").assertExists()
        compose.onNodeWithText("Grains").assertExists()
        compose.onNodeWithText("A-01").assertExists()
        capture("categories")
        compose.onNodeWithText("Columns").performClick()
        compose.onNodeWithText("Purpose").performScrollTo().performClick()
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithText("Purpose").assertExists()
        compose.onNodeWithText("Filters").performClick()
        compose.onNode(hasText("Category") and hasSetTextAction()).performScrollTo().performTextInput("Food")
        compose.onNode(hasText("SubCategory") and hasSetTextAction()).performScrollTo().performTextInput("Grains")
        compose.onNodeWithText("Container No").performScrollTo().performTextInput("C2")
        compose.onNodeWithText("Date Received from (YYYY-MM-DD)").performScrollTo().performTextInput("2026-01-31")
        compose.onNodeWithText("Date Received through (YYYY-MM-DD)").performScrollTo().performTextInput("2026-01-30")
        compose.onNodeWithText("Apply").assertIsNotEnabled()
        compose.onNodeWithText("Date Received through (YYYY-MM-DD)").performTextReplacement("2026-01-31")
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithText("Filters (5)").performClick()
        compose.onNodeWithText("C2").assertExists()
        compose.onNodeWithText("Clear filters").performScrollTo().performClick()
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithText("Test warehouse",substring = true).performClick()
        compose.onNodeWithText("B · Second").performClick()
        compose.onNodeWithText("B · Second  ▾").assertExists()
        compose.onNodeWithText("Fixture rice").performScrollTo().performClick()
        compose.onNodeWithText("Serial S-100").assertExists()
        compose.onNodeWithText("Pending 1,200 · Available 11,145.75").assertExists()
        compose.onNodeWithText("Category: Food").assertExists()
        compose.onNodeWithText("SubCategory: Grains").assertExists()
        compose.onNodeWithText("Location: A-01").assertExists()
        capture("detail")
        compose.runOnIdle { online.value = false }
        compose.onNodeWithText("Cached",substring = true).assertExists()
        compose.runOnIdle { online.value = true }
        compose.onNodeWithText("Online").assertExists()
        compose.onNodeWithText("‹ Inventory").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("missing")
        compose.onNodeWithText("Search").performClick()
        compose.onNodeWithText("No matching inventory").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("error")
        compose.onNodeWithText("Search").performClick()
        compose.onNodeWithText("Inventory unavailable. Try again.").assertExists()
    }
}
