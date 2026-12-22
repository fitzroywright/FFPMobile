package org.ffp.mobile.network

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import javax.inject.Inject
import javax.inject.Singleton

enum class MobileApplication(val apiId: String) {
    FIELD("field-officers"),
    WAREHOUSE("warehouse-operations"),
    SECURITY("security-post"),
}

class LoginRequest(val userName: String, val password: String, val application: String)

class OfflineProof(val document: String, val signature: String)
class BridgeHealth(val available: Boolean)
class ApiHealth(val status: String)
class LoginResponse(
    val accountId: String?,
    val grant: OfflineProof?,
    val accessToken: String?,
    val displayName: String?,
    val expiresAtUtc: String?,
    val authorizedModules: List<String>?,
)

class DeviceRegistration(val name: String, val application: String, val publicKey: String)
class DeviceStatus(val id: String, val application: String, val status: Int)

interface MobileApi {
    @GET("api/warehouses/stock-counts/status")
    suspend fun countStates(@Header("Authorization") bearer: String): List<CountState>

    @POST("api/warehouses/{warehouse}/stock-counts/{sheet}/submissions/{id}/return")
    suspend fun returnCount(@Header("Authorization") bearer: String,
        @retrofit2.http.Path("warehouse") warehouse: Long,@retrofit2.http.Path("sheet") sheet: Long,
        @retrofit2.http.Path("id") id: String,@Body request: CountReturn): retrofit2.Response<Unit>

    @POST("api/warehouses/{warehouse}/stock-counts/{sheet}/submissions")
    suspend fun submitCount(@Header("Authorization") bearer: String,
        @retrofit2.http.Path("warehouse") warehouse: Long,@retrofit2.http.Path("sheet") sheet: Long,
        @Body submission: CountSubmission): CountReceipt

    @GET("api/warehouses/{warehouse}/stock-counts/{sheet}/submissions/{id}")
    suspend fun countReceipt(@Header("Authorization") bearer: String,
        @retrofit2.http.Path("warehouse") warehouse: Long,@retrofit2.http.Path("sheet") sheet: Long,
        @retrofit2.http.Path("id") id: String): CountReceipt

    @GET("api/warehouses/stock-counts")
    suspend fun countSheets(@Header("Authorization") bearer: String): List<CountHeader>

    @GET("api/warehouses/{warehouse}/stock-counts/{sheet}")
    suspend fun countSheet(@Header("Authorization") bearer: String,
        @retrofit2.http.Path("warehouse") warehouse: Long,
        @retrofit2.http.Path("sheet") sheet: Long): BlindSheet

    @GET("api/warehouses")
    suspend fun warehouses(@Header("Authorization") bearer: String): List<WarehouseOption>

    @GET("api/warehouses/{warehouse}/inventory")
    suspend fun inventory(@Header("Authorization") bearer: String, @retrofit2.http.Path("warehouse") warehouse: Long,
        @retrofit2.http.QueryMap filters: Map<String, String>): InventoryPage

    @GET("api/warehouses/{warehouse}/inventory/{item}/containers")
    suspend fun containers(@Header("Authorization") bearer: String, @retrofit2.http.Path("warehouse") warehouse: Long,
        @retrofit2.http.Path("item") item: Long, @retrofit2.http.Query("page") page: Int,
        @retrofit2.http.QueryMap filters: Map<String,String>): InventoryPage

    @GET("health")
    suspend fun health(): ApiHealth

    @GET("health/bridge")
    suspend fun bridge(): BridgeHealth

    @GET("api/auth/me")
    suspend fun validate(@Header("Authorization") authorization: String): LoginResponse

    @POST("api/auth/refresh")
    suspend fun refresh(@Header("Authorization") authorization: String): LoginResponse

    @GET("api/devices/status")
    suspend fun deviceStatus(): DeviceStatus

    @POST("api/devices/register")
    suspend fun register(@Body request: DeviceRegistration): DeviceStatus

    @POST("api/auth/login")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @POST("api/auth/mock/login")
    suspend fun mockLogin(@Body request: LoginRequest): LoginResponse

    @POST("api/auth/logout")
    suspend fun logout(@Header("Authorization") authorization: String)
}

fun privateEndpoint(input: String): String? {
    val value = input.trim()
    if (!value.startsWith("https://", ignoreCase = true) || '\\' in value) return null
    val authority = value.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isBlank() || '@' in authority) return null
    val url = value.toHttpUrlOrNull() ?: return null
    if (url.query != null || url.fragment != null) return null
    return if (url.encodedPath.endsWith('/')) url.toString() else "$url/"
}

@Singleton
class MobileApiFactory @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context
) {
    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            if (request.method !in setOf("GET","HEAD","OPTIONS") &&
                !path.contains("/api/auth/") && !path.endsWith("/api/devices/register")) {
                org.ffp.mobile.updates.UpdatePolicy.checkWrite(context)
            }
            chain.proceed(request.newBuilder().header("X-Mobile-Version-Code",
                org.ffp.mobile.updates.UpdatePolicy.installed(context).toString()).build())
        }
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    fun create(
        endpoint: String,
        trust: X509TrustManager? = null,
        proof: ((String, String, String) -> Map<String, String>)? = null,
    ): MobileApi {
        val transport = client.newBuilder()
        if (trust != null) {
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            transport.sslSocketFactory(tls.socketFactory, trust)
        }
        if (proof != null) transport.addInterceptor { chain ->
            val request = chain.request()
            val token = request.header("Authorization").orEmpty().removePrefix("Bearer ")
            val signed = request.newBuilder()
            proof(request.method, request.url.encodedPath, token).forEach { (name, value) -> signed.header(name, value) }
            chain.proceed(signed.build())
        }
        return Retrofit.Builder().baseUrl(requireNotNull(privateEndpoint(endpoint)))
            .client(transport.build())
            .addConverterFactory(GsonConverterFactory.create())
            .build().create(MobileApi::class.java)
    }
}
