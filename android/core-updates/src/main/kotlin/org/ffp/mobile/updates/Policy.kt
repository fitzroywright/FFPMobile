package org.ffp.mobile.updates

import com.google.gson.JsonParser
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

internal const val MAX_BYTES = 512L * 1024 * 1024
internal const val CHECK_INTERVAL = 6 * 60 * 60 * 1000L

internal data class Release(
    val packageName: String, val version: Long, val name: String, val minSupported: Long,
    val minSdk: Int, val notes: String, val bytes: Long, val digest: String
) {
    val fileName get() = "$version-$digest.apk"
    fun eligible(installed: Long, sdk: Int) = version > installed && sdk >= minSdk
}

internal object Policy {
    fun verify(raw: String, key: PublicKey, expected: String, highest: Long): Release {
        require(raw.length in 1..32768)
        val parts = raw.trim().split('.')
        require(parts.size == 2)
        val payload = Base64.getDecoder().decode(parts[0])
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(key)
        signature.update(payload)
        require(signature.verify(Base64.getDecoder().decode(parts[1])))
        val json = JsonParser.parseString(payload.toString(Charsets.UTF_8)).asJsonObject
        fun text(field: String) = json.getAsJsonPrimitive(field).also { require(it.isString) }.asString
        fun number(field: String) = json.getAsJsonPrimitive(field).also { require(it.isNumber) }.asString.toLong()
        require(number("schema") == 1L && text("package") == expected)
        val version = number("versionCode")
        require(version in 1L..2100000000L && version >= highest)
        val minimum = number("minimumSupported")
        val sdk = number("minSdk")
        require(minimum in 1..version && sdk in 1..1000)
        val digest = text("sha256")
        val notes = text("notes")
        val name = text("versionName")
        val bytes = number("bytes")
        require(digest.matches(Regex("[a-f0-9]{64}")) && bytes in 1..MAX_BYTES)
        require(notes.isNotBlank() && notes.length <= 4000 && name.isNotBlank() && name.length <= 64)
        return Release(expected,version,name,minimum,sdk.toInt(),notes,bytes,digest)
    }

    fun copy(input: InputStream, out: OutputStream, release: Release, progress: (Int)->Unit) {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var size = 0L
        var percent = -1
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            size += n
            require(size <= release.bytes)
            md.update(buffer,0,n)
            out.write(buffer,0,n)
            val current = (100 * size / release.bytes).toInt()
            if (current != percent) { progress(current); percent = current }
        }
        require(size == release.bytes && md.digest().joinToString("") { "%02x".format(it) } == release.digest)
    }
}
