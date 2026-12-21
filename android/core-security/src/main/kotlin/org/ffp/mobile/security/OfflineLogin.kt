package org.ffp.mobile.security

import android.content.Context
import android.content.RestrictionsManager
import android.os.SystemClock
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton

internal fun verifier(password: String, salt: ByteArray): ByteArray {
    val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
    return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
    finally { spec.clearPassword() }
}

data class OfflineIdentity(val account: String, val display: String, val modules: Set<String>, val expiry: Instant)

@Singleton
class OfflineLogin(
    private val context: Context,
    private val vault: KeystoreVault,
    private val grants: OfflineAuthorizationCache,
    private val installation: InstallationKey,
    private val trustedKey: () -> RSAPublicKey?,
) {
    @Inject constructor(@ApplicationContext context: Context, vault: KeystoreVault,
        grants: OfflineAuthorizationCache, installation: InstallationKey) :
        this(context, vault, grants, installation, { managedKey(context) })

    private val record = "offline-login-v1"
    private fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
    private companion object {
        fun managedKey(context: Context): RSAPublicKey? {
            val encoded = context.getSystemService(RestrictionsManager::class.java)
                .applicationRestrictions.getString("offlinePublicKey") ?: return null
            return (KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) as RSAPublicKey)
                .also { require(it.modulus.bitLength() >= 2048) }
        }
    }

    @Synchronized fun clear() {
        vault.remove(record)
        grants.clear()
    }

    @Synchronized fun provision(origin: String, app: String, account: String, display: String,
        username: String, password: String, document: String, signature: String): Instant? {
        clear()
        val trusted = trustedKey() ?: return null
        val scope = AuthorizationScope(app, installation.installationId(), account)
        val bytes = Base64.getDecoder().decode(document)
        val now = Instant.now()
        val elapsed = SystemClock.elapsedRealtime()
        if (!grants.save(bytes, Base64.getDecoder().decode(signature), trusted, scope, now)) return null
        val expiry = Instant.parse(JSONObject(bytes.decodeToString()).getString("expiresAt"))
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val data = JSONObject().put("origin", origin).put("app", app).put("account", account)
            .put("display", display).put("username", username).put("boot", boot())
            .put("expiry", expiry.toString()).put("elapsed", elapsed).put("wall", now.toEpochMilli())
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("hash", Base64.getEncoder().encodeToString(verifier(password, salt)))
            .put("attempts", 0)
        vault.write(record, data.toString().toByteArray())
        return expiry
    }

    @Synchronized fun unlock(origin: String, app: String, username: String, password: String): OfflineIdentity? {
        val data = JSONObject(vault.read(record)?.decodeToString() ?: return null)
        val elapsed = SystemClock.elapsedRealtime() - data.getLong("elapsed")
        if (data.getString("origin") != origin || data.getString("app") != app ||
            data.getInt("boot") != boot() || elapsed < 0) return null
        val now = Instant.now()
        val trustedNow = Instant.ofEpochMilli(data.getLong("wall") + elapsed)
        val account = data.getString("account")
        val scope = AuthorizationScope(app, installation.installationId(), account)
        val modules = grants.capabilities(trustedKey() ?: return null, scope, maxOf(now, trustedNow))
        val expiry = Instant.parse(data.getString("expiry"))
        if (modules.isEmpty() || now < trustedNow.minusSeconds(5) || now >= expiry) return null
        val attempts = data.getInt("attempts")
        if (attempts >= 5) return null
        fun save(count: Int) = vault.write(record, data.put("attempts", count).toString().toByteArray())
        save(attempts + 1)
        val decoder = Base64.getDecoder()
        val match = MessageDigest.isEqual(decoder.decode(data.getString("hash")),
            verifier(password, decoder.decode(data.getString("salt"))))
        if (!match || username != data.getString("username")) return null
        save(0)
        return OfflineIdentity(account, data.getString("display"), modules,
            minOf(expiry, now.plusMillis(expiry.toEpochMilli() - trustedNow.toEpochMilli())))
    }
}
