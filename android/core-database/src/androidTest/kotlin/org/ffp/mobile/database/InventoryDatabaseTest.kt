package org.ffp.mobile.database

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.ffp.mobile.security.KeystoreVault
import org.junit.Assert.*
import org.junit.Test

class InventoryDatabaseTest {
    @Test fun encryptedSnapshotSurvivesRestartAndRejectsOtherScopes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = KeystoreVault(context)
        val payload = "inventory-fixture-only"
        InventoryDatabase.open(context, vault).let { db ->
            try {
                db.inventory().replace(InventorySnapshotEntity(origin = "https://test/", account = "a",
                    snapshot = payload.toByteArray()))
            } finally { db.close() }
        }
        val bytes = context.getDatabasePath("ffp-inventory.db").readBytes()
        assertFalse(bytes.decodeToString().contains(payload))
        InventoryDatabase.open(context, vault).let { db ->
            try {
                assertNull(db.inventory().load("https://test/","b"))
                assertNull(db.inventory().load("https://other/","a"))
                assertEquals(payload,db.inventory().load("https://test/","a")?.decodeToString())
                db.inventory().clear("https://test/","a")
                assertNull(db.inventory().load("https://test/","a"))
            } finally { db.close() }
        }
    }
}
