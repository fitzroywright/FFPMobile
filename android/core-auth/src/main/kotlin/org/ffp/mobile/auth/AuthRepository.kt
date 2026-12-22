package org.ffp.mobile.auth

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ffp.mobile.network.LoginRequest
import org.ffp.mobile.network.DeviceRegistration
import org.ffp.mobile.network.DeviceStatus
import org.ffp.mobile.network.MobileApi
import org.ffp.mobile.network.MobileApiFactory
import org.ffp.mobile.network.MobileApplication
import org.ffp.mobile.network.privateEndpoint
import org.ffp.mobile.security.CredentialStore
import org.ffp.mobile.security.InstallationKey
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

internal const val KRATOS_ENDPOINT = "https://mobile-api.ffpja.org/"

@Singleton
class DeviceSettings @Inject constructor(@ApplicationContext context: Context) {
    private val preferences = context.getSharedPreferences("ffp_device", Context.MODE_PRIVATE)

    fun endpoint(): String = preferences.getString("api-endpoint", null)?.takeIf { it.isNotBlank() } ?: KRATOS_ENDPOINT

    fun saveEndpoint(value: String): Boolean {
        val endpoint = if (value.isBlank()) "" else privateEndpoint(value) ?: return false
        return preferences.edit().putString("api-endpoint", endpoint).commit()
    }
}

data class AccountSession(
    val displayName: String,
    val expiresAt: Instant,
    val authorizedModules: Set<String>,
    val mock: Boolean = false,
    val accountId: String = "",
    val offline: Boolean = false,
    val offlineUntil: Instant? = null,
)

class AuthenticationFeedback(message: String) : Exception(message)

class AuthRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DeviceSettings,
    private val api: MobileApiFactory,
    private val credentials: CredentialStore,
    private val installation: InstallationKey,
    private val offlineLogin: org.ffp.mobile.security.OfflineLogin,
) {
    val mockAvailable: Boolean get() = MockSignIn.available

    fun mockCredentialsHint(application: MobileApplication): String? = MockSignIn.credentialsHint(application)

    suspend fun clearSession() = withContext(Dispatchers.IO) {
        val saved = credentials.accessToken()
        credentials.clear()
        if (saved != null) {
            val (endpoint, token) = saved
            try { signedClient(endpoint).logout("Bearer $token") }
            catch (_: IOException) { }
            catch (_: HttpException) { }
        }
    }

    suspend fun signIn(
        application: MobileApplication, username: String, password: String, mock: Boolean,
    ): AccountSession = withContext(Dispatchers.IO) {
        require(username.isNotBlank() && username.length <= 256)
        require(password.isNotBlank() && password.length <= 1024)
        if (mock) {
            check(mockAvailable)
            return@withContext MockSignIn.authenticate(context, api, application, username.trim(), password)
        }
        val endpoint = configuredOrigin()
        val client = signedClient(endpoint)
        try {
            val device = register(client, application)
            if (device.status != 1) {
                invalidate()
                throw AuthenticationFeedback(approvalMessage(device))
            }
            val response = client.login(LoginRequest(username.trim(), password, application.apiId))
            val expiry = Instant.parse(requireNotNull(response.expiresAtUtc))
            val modules = response.authorizedModules.orEmpty().filterNot { it.isBlank() }.toSet()
            val token = requireNotNull(response.accessToken)
            check(token.isNotBlank() && modules.isNotEmpty() && expiry.isAfter(Instant.now()))
            val display = requireNotNull(response.displayName)
            val id = requireNotNull(response.accountId).also { require(it.isNotBlank()) }
            offlineLogin.clear()
            val until = response.grant?.let {
                offlineLogin.provision(endpoint, application.apiId, id, display, username.trim(), password,
                    it.document, it.signature)
            }
            val session = AccountSession(display, expiry, modules, accountId = id, offlineUntil = until)
            credentials.saveAccessToken(endpoint, token)
            session
        } catch (failure: HttpException) {
            if (failure.code() in listOf(401, 403)) invalidate()
            throw failure
        } catch (failure: IOException) {
            if (failure is javax.net.ssl.SSLException) throw failure
            val identity = offlineLogin.unlock(endpoint, application.apiId, username.trim(), password)
                ?: throw AuthenticationFeedback("Mobile API unreachable. Check credentials or reconnect to renew offline access.")
            AccountSession(identity.display, identity.expiry, identity.modules, accountId = identity.account,
                offline = true, offlineUntil = identity.expiry)
        }
    }

    private fun invalidate() {
        offlineLogin.clear()
        credentials.clear()
    }

    suspend fun health(warehouse: Boolean): String = withContext(Dispatchers.IO) {
        val client = api.create(configuredOrigin(), MockSignIn.localTrust(context, configuredOrigin()))
        check(client.health().status == "alive")
        if (!warehouse) return@withContext "Mobile API available"
        try {
            if (client.bridge().available) "Mobile API and Bridge available"
            else "Mobile API available · Bridge unavailable"
        } catch (_: IOException) { "Mobile API available · Bridge unavailable" }
          catch (_: HttpException) { "Mobile API available · Bridge unavailable" }
    }

    suspend fun revalidate(current: AccountSession): AccountSession = withContext(Dispatchers.IO) {
        val endpoint = configuredOrigin()
        val saved = credentials.accessToken()
        if (saved == null || saved.first != endpoint) {
            offlineLogin.clear()
            throw AuthenticationFeedback("Reconnect with your employee credentials.")
        }
        val client = signedClient(endpoint)
        val bearer = "Bearer " + saved.second
        try {
            val result = if (!current.offline && current.expiresAt < Instant.now().plusSeconds(300))
                client.refresh(bearer) else client.validate(bearer)
            val modules = result.authorizedModules.orEmpty().toSet()
            if (result.accountId != current.accountId || modules.isEmpty()) {
                invalidate()
                throw AuthenticationFeedback("Access changed. Sign in again.")
            }
            val changed = modules != current.authorizedModules
            if (changed) offlineLogin.clear()
            credentials.saveAccessToken(endpoint, requireNotNull(result.accessToken))
            current.copy(expiresAt = Instant.parse(result.expiresAtUtc), authorizedModules = modules,
                offline = false, offlineUntil = if (changed) null else current.offlineUntil)
        } catch (failure: HttpException) {
            if (failure.code() == 401 || failure.code() == 403) {
                invalidate()
                throw AuthenticationFeedback(if (failure.code() == 401) "Session expired. Sign in again."
                    else "Permission denied. Verify account and tablet approval.")
            }
            throw failure
        }
    }

    suspend fun enrollTablet(application: MobileApplication): String = withContext(Dispatchers.IO) {
        val device = register(signedClient(configuredOrigin()), application)
        if (device.status != 1) invalidate()
        approvalMessage(device)
    }

    private fun configuredOrigin(): String = requireNotNull(privateEndpoint(settings.endpoint())).also {
        require(java.net.URI(it).path == "/")
    }

    private fun signedClient(endpoint: String): MobileApi =
        api.create(endpoint, MockSignIn.localTrust(context, endpoint), installation::headers)

    private suspend fun register(client: MobileApi, application: MobileApplication): DeviceStatus {
        val device = try { client.deviceStatus() } catch (failure: HttpException) {
            if (failure.code() != 401) throw failure
            client.register(DeviceRegistration(android.os.Build.MODEL.take(80), application.apiId, installation.publicKey()))
        }
        if (device.application != application.apiId)
            throw AuthenticationFeedback("This installation is registered to another application.")
        return device
    }

    private fun approvalMessage(device: DeviceStatus): String = when (device.status) {
        0 -> "Tablet pending approval. Installation ID: ${device.id}"
        1 -> "Tablet approved."
        2 -> "This tablet is suspended."
        3 -> "This tablet registration has been revoked."
        else -> "Tablet approval status is unknown."
    }
}
