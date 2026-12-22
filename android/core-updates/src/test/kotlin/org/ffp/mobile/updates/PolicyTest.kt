package org.ffp.mobile.updates

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

class PolicyTest {
    private val bytes = "example apk".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val json = """{"schema":1,"package":"sample.app","versionCode":5,"minimumSupported":4,
        "versionName":"1.5","minSdk":26,"notes":"Update","bytes":${bytes.size},"sha256":"$digest"}"""
    private fun sign(body:String):String {
        val raw=body.toByteArray()
        val signer=Signature.getInstance("SHA256withRSA")
        signer.initSign(pair.private)
        signer.update(raw)
        return Base64.getEncoder().encodeToString(raw)+"."+Base64.getEncoder().encodeToString(signer.sign())
    }

    @Test fun installedVersionAndAndroidEligibility() {
        val r=Policy.verify(sign(json),pair.public,"sample.app",0)
        assertTrue(r.eligible(4,26))
        assertFalse(r.eligible(4,25))
        assertFalse(r.eligible(5,36))
        assertFalse(r.eligible(6,36))
        assertEquals(4L,r.minSupported)
    }

    @Test fun wrongAppWrongKeyTamperReplayAndMalformedFeedFailClosed() {
        val feed=sign(json)
        assertThrows(Exception::class.java) { Policy.verify(feed,other.public,"sample.app",0) }
        assertThrows(Exception::class.java) { Policy.verify(feed,pair.public,"other.app",0) }
        assertThrows(Exception::class.java) { Policy.verify(feed,pair.public,"sample.app",6) }
        for(raw in listOf("A"+feed.drop(1),feed.take(15),"",feed+".",sign("{}"),
            sign(json.replace(":4,",":6,")),sign(json.replace(digest,"invalid")))) {
            assertThrows(Exception::class.java) { Policy.verify(raw,pair.public,"sample.app",0) }
        }
    }

    @Test fun boundedTransferRejectsTruncationOverrunAndWrongDigest() {
        val r=Policy.verify(sign(json),pair.public,"sample.app",0)
        val output=ByteArrayOutputStream()
        var progress=0
        Policy.copy(bytes.inputStream(),output,r) { progress=it }
        assertEquals(100,progress)
        assertArrayEquals(bytes,output.toByteArray())
        for(bad in listOf(bytes+1.toByte(),bytes.copyOf(2),ByteArray(bytes.size))) {
            assertThrows(Exception::class.java) { Policy.copy(bad.inputStream(),ByteArrayOutputStream(),r) {} }
        }
    }

    companion object {
        private val generator=KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        private val pair=generator.generateKeyPair()
        private val other=generator.generateKeyPair()
    }
}