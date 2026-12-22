package org.ffp.mobile.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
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
        compose.waitForIdle()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.waitForIdle(250, 10000)
        val bitmap = requireNotNull(automation.takeScreenshot())
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"fixture-$name.png")
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }
    @Test fun exactCodeAndIdentity() {
        val original = BlindLine(1,"001","Soap","Blue","Box","Good",null,1,2,"0003")
        val other = original.copy(id = 2,unitId = 3)
        val lines = listOf(original,other)
        assertEquals(lines,codeLines(lines,"0003\r\n"))
        assertTrue(codeLines(lines,"3").isEmpty())
        assertTrue(codeLines(lines,"001").isEmpty())
        assertTrue(codeLines(lines,"Soap").isEmpty())
        assertFalse(original.sameStock(other))
        assertFalse(original.sameStock(original.copy(expiry="2028-01-01")))
        assertFalse(original.sameStock(original.copy(conditionId=4)))
        assertTrue(original.sameStock(original.copy(code="0004")))
    }

    @Test fun scanAndResolve() {
        val first = BlindLine(1,null,"Soap","Blue","Box","Good",null,1,2,"0003")
        val other = first.copy(id=2,unitId=3,unit="Each",codes=listOf("0003","0005"))
        val extra = first.copy(id=7,code="0004")
        val sheet = BlindSheet(CountHeader(1,2,"North","001","Test",null,null,2),
            listOf(first,other),listOf(extra),listOf(CountReference(1,"Box")),listOf(CountReference(2,"Good")),canAdd=true)
        var opened = 0L
        val code = mutableStateOf("0003")
        compose.setContent {
            androidx.compose.foundation.layout.Row {
                CountTools(sheet,code.value,true,mapOf(1L to "42"),null,{ opened=it.id },{ _,_->fail() })
            }
        }
        compose.onNodeWithText("Find Code").performClick()
        compose.onNodeWithText("Select count line").assertExists()
        capture("matches")
        compose.onNodeWithText("Count 42",substring=true).performClick()
        compose.runOnIdle { assertEquals(1L,opened); code.value="0005" }
        compose.onNodeWithText("Find Code").performClick()
        compose.runOnIdle { assertEquals(2L,opened); code.value="0004" }
        compose.onNodeWithText("Find Code").performClick()
        compose.onNodeWithText("Count").performTextInput("8")
        capture("add")
        compose.onNodeWithText("Add").performClick()
        compose.onNodeWithText("Open Existing Item").assertExists()
        capture("duplicate")
        compose.onNodeWithText("Open Existing Item").performClick()
        compose.runOnIdle { assertEquals(1L,opened); code.value="999" }
        compose.onNodeWithText("Find Code").performClick()
        compose.onNodeWithText("Code could not be verified",substring=true).assertExists()
    }

    @Test fun postedAndLockedAreReadOnly() {
        val posted=CountState(1,3,"003","Posted",null,1,null,true,false)
        val locked=posted.copy(sheetId=4,number="004",posted=false,locked=true,status="Locked")
        compose.setContent { ClosedSheets(listOf(posted,locked)) }
        compose.onNodeWithText("Posted or locked (2)").performClick()
        compose.onNodeWithText("003 · Posted").assertExists()
        compose.onNodeWithText("004 · Locked").assertExists()
        compose.onNodeWithText("Submit for Processing").assertDoesNotExist()
    }

    @Test fun blindDraft() = draft(false)
    @Test fun assignedRecount() = draft(true)
    private fun draft(assigned: Boolean) {
        val account = AccountSession("Tester",Instant.now().plusSeconds(600),setOf("stock-counts"),accountId="tester")
        val header = CountHeader(3,2,"North","007","Cycle A",null,"2026-12-01",100,team=if(assigned)
            TeamScope(23,1,"Annual count","Pair 1","A","Main","01","Leader",listOf("Counter")) else null)
        val sheet = BlindSheet(header,(1L..100L).map {
            BlindLine(it,"00" + it,if (it == 1L) "Rice" else "Box $it","Description","kg","Good","2028-04-01",code = "00" + it)
        },revision = "revision-1",canSubmit=assigned,
            previous=if(assigned) mapOf(1L to "0",2L to "42.125") else null,
            readOnlyLines=if(assigned) setOf(1L) else null)
        var queued = 0
        val values = sheet.previous.orEmpty().toMutableMap()
        val source = object: DraftSource {
            override fun status(account: AccountSession,sheet: BlindSheet) = kotlinx.coroutines.flow.flowOf<String?>(null)
            override suspend fun returnSheet(account: AccountSession,state: CountState,reason: String) = fail("Unexpected return")
            override suspend fun revise(account: AccountSession,sheet: BlindSheet) = fail("Unexpected correction")
            override suspend fun add(account: AccountSession,sheet: BlindSheet,line: BlindLine,quantity: String) = fail("Unexpected addition")
            override suspend fun submit(account: AccountSession,sheet: BlindSheet) {
                assertEquals("revision-1",sheet.snapshotId)
                queued++
            }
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
        if (assigned) {
            compose.onNodeWithText("Team A",substring=true).assertExists()
            compose.onNodeWithText("Leader:",substring=true).performClick()
            compose.onNodeWithText("Counter").assertExists()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithContentDescription("Count for Rice").assert(hasText("0"))
            compose.onNodeWithContentDescription("Count for Box 2").assert(hasText("42.125"))
            capture("recount")
            compose.onNodeWithContentDescription("Count for Box 2").performTextReplacement("41")
            compose.runOnIdle { assertEquals("41",values[2L]); assertEquals("0",values[1L]) }
            return
        }
        compose.onNodeWithText("0 / 100 entered").assertExists()
        compose.onNodeWithContentDescription("Count for Rice").performTextInput("0")
        compose.onNodeWithContentDescription("Count for Box 2").performTextInput("42.75")
        compose.onNodeWithText("2 / 100 entered").assertExists()
        compose.onNodeWithText("Save Progress").performClick()
        compose.onNodeWithText("007 · Cycle A").performClick()
        compose.onNodeWithContentDescription("Count for Rice").assert(hasText("0"))
        compose.onNodeWithContentDescription("Count for Box 3").assert(hasText("0"))
        compose.onNodeWithText("42.75").assertExists()
        compose.onNodeWithText("Offline copy",substring = true).assertExists()
        capture("count")
        compose.onNodeWithText("Name, description or Code").performTextInput("001")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Rice").assertExists()
        compose.onNodeWithText("Box 2").assertDoesNotExist()
        compose.runOnIdle { assertEquals(mapOf(1L to "0",2L to "42.75"),values) }
        compose.onNodeWithText("Submit for Processing").performClick()
        compose.onNodeWithText("Defaulted to zero 98",substring = true).assertExists()
        compose.onNodeWithText("Confirm").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1,queued) }
    }
}
