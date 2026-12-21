package org.ffp.mobile.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.ffp.mobile.auth.*
import org.ffp.mobile.network.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant

class CountScreenTest {
    @get:Rule val compose = createComposeRule()
    private fun capture(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"fixture-$name.png")
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }
    @Test fun blindDraft() {
        val account = AccountSession("Tester",Instant.now().plusSeconds(600),setOf("stock-counts"),accountId="tester")
        val header = CountHeader(3,2,"North","007","Cycle A",null,"2026-12-01",100)
        val sheet = BlindSheet(header,(1L..100L).map {
            BlindLine(it,"00" + it,if (it == 1L) "Rice" else "Box $it","Description","kg","Good","2028-04-01")
        })
        val values = mutableMapOf<Long,String>()
        val source = object: DraftSource {
            override suspend fun read(account: AccountSession,online: Boolean,selected: CountHeader?) =
                DraftView(listOf(header),if (selected == null) null else sheet,values.toMap(),!online)
            override suspend fun record(account: AccountSession,sheet: BlindSheet,line: Long,value: String) {
                if (value.isBlank()) values.remove(line) else values[line] = value
            }
        }
        compose.setContent {
            var opened by remember { mutableStateOf(false) }
            if (opened) CountScreen(source,account,false,{ opened = false },{ fail() })
            else Dashboard("Warehouse Operations","North","Food For The Poor",menu(MobileApplication.WAREHOUSE),
                "Offline",{},{},{}) { item -> if (item.permission == "stock-counts") ({ opened = true }) else null }
        }
        compose.onNodeWithText("Stock Count").performScrollTo().performClick()
        compose.onNodeWithText("007 · Cycle A").assertIsDisplayed()
        capture("sheets")
        compose.onNodeWithText("007 · Cycle A").performClick()
        compose.onNodeWithText("0 / 100 counted").assertExists()
        compose.onNodeWithContentDescription("Count for Rice").performTextInput("0")
        compose.onNodeWithContentDescription("Count for Box 2").performTextInput("42.75")
        compose.onNodeWithText("2 / 100 counted").assertExists()
        compose.onNodeWithText("Save Progress").performClick()
        compose.onNodeWithText("007 · Cycle A").performClick()
        compose.onNodeWithText("0").assertExists()
        compose.onNodeWithText("42.75").assertExists()
        compose.onNodeWithText("Offline copy",substring = true).assertExists()
        capture("count")
        compose.onNodeWithText("Name, description or product number").performTextInput("001")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Rice").assertExists()
        compose.onNodeWithText("Box 2").assertDoesNotExist()
        compose.runOnIdle { assertEquals(mapOf(1L to "0",2L to "42.75"),values) }
    }
}
