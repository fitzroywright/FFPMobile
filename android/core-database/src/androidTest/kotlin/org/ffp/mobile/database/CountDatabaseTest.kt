package org.ffp.mobile.database

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.ffp.mobile.security.KeystoreVault
import org.junit.Assert.*
import org.junit.Test

class CountDatabaseTest {
    @Test fun persistentBlindCounts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = KeystoreVault(context)
        val owner = "test-" + java.util.UUID.randomUUID()
        val db = CountDatabase.open(context,vault)
        try {
            db.counts().store(Download(owner,1,2,"test".toByteArray()))
            db.counts().save(PhysicalCount(owner,1,2,3,"0"))
            db.counts().add(CountAddition(owner,1,2,-1,"new".toByteArray()),PhysicalCount(owner,1,2,-1,"2"))
            db.counts().save(PhysicalCount(owner,1,2,4,"123456789012345.6789"))
        } finally { db.close() }
        val reopened = CountDatabase.open(context,vault)
        try {
            val dao = reopened.counts()
            assertEquals("test",dao.load(owner,1,2)?.decodeToString())
            assertNull(dao.load("other",1,2))
            assertTrue(dao.counts("other",1,2).isEmpty())
            assertTrue(dao.counts(owner,2,2).isEmpty())
            assertEquals("new",dao.additions(owner,1,2).single().decodeToString())
            assertEquals(1,dao.progress(owner).single().added)
            assertTrue(dao.additions("other",1,2).isEmpty())
            val revision=owner+"-r1"
            val pointer=Download(owner+"-latest",1,2,revision.toByteArray())
            val snapshot=Download(revision,1,2,"sheet".toByteArray())
            dao.storeSnapshot(snapshot,pointer,emptyList(),owner)
            assertEquals(3,dao.currentProgress(pointer.owner).single().counted)
            assertEquals("new",dao.additions(revision,1,2).single().decodeToString())
            dao.clear(revision,1,2,3)
            dao.storeSnapshot(snapshot,pointer,listOf(PhysicalCount(revision,1,2,3,"99")))
            assertEquals(2,dao.currentProgress(pointer.owner).single().counted)
            assertEquals(3,dao.counts(owner,1,2).size)
            dao.clear(owner,1,2,-1)
            assertEquals(setOf("0","123456789012345.6789"),dao.counts(owner,1,2).map { it.quantity }.toSet())
            dao.clear(owner,1,2,3)
            assertEquals(4L,dao.counts(owner,1,2).single().line)
        } finally { reopened.close() }
    }
}
