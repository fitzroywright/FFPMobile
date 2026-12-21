package org.ffp.mobile.auth

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ffp.mobile.network.*
import org.ffp.mobile.security.CredentialStore
import org.ffp.mobile.security.InstallationKey
import org.ffp.mobile.security.KeystoreVault
import org.ffp.mobile.database.InventoryDatabase
import org.ffp.mobile.database.InventorySnapshotEntity
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

data class InventoryRequest(val warehouse: Long? = null, val item: Long? = null,
    val page: Int = 1, val search: String = "", val sort: String = "name",
    val records: Boolean = false, val filters: Map<String,String> = emptyMap())
internal fun InventoryRequest.parameters(): Map<String,String> = buildMap {
    put("page", page.toString())
    put("sort", sort)
    put("records", records.toString())
    putAll(filters)
    if (search.isNotBlank()) put("search", search.trim())
}

// ADB reverse reaches localhost even when Android has no active default network.
internal fun canReachInventory(origin: String, online: Boolean) =
    online || origin == "https://localhost:7241/"

data class InventoryResult(val warehouses: List<WarehouseOption>, val page: InventoryPage?,
    val cached: Boolean, val message: String? = null)

interface InventorySource {
    suspend fun read(account: AccountSession, request: InventoryRequest, online: Boolean): InventoryResult
}

class InventoryDenied : Exception()

internal data class SavedPage(val request: InventoryRequest, val value: InventoryPage)
internal data class InventorySnapshot(val origin: String, val user: String, val warehouses: List<WarehouseOption>,
    val pages: List<SavedPage>) {
    fun matches(server: String, id: String) = origin == server && user == id && id.isNotBlank()
    fun restrict(options: List<WarehouseOption>) = copy(warehouses = options,
        pages = pages.filter { entry -> options.any { it.id == entry.value.warehouseId && it.demoData == entry.value.demoData } })
    fun save(request: InventoryRequest, value: InventoryPage): InventorySnapshot {
        require(value.warehouseId == request.warehouse && value.page == request.page &&
            value.size in 1..100 && value.rows.size <= value.size && warehouses.any { it.id == value.warehouseId && it.demoData == value.demoData })
        Instant.parse(value.retrievedAt)
        value.rows.forEach { require(it.id > 0 && it.name.isNotBlank() && it.unit.isNotBlank())
            it.onHand.toPlainString() }
        return copy(pages = (listOf(SavedPage(request, value)) + pages.filterNot { it.request == request }).take(20))
    }
}

@Singleton
class InventoryRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DeviceSettings, private val api: MobileApiFactory,
    private val credentials: CredentialStore, private val installation: InstallationKey,
    vault: KeystoreVault,
) : InventorySource {
    private val cache by lazy { InventoryDatabase.open(context, vault).inventory() }
    private val gson = Gson()
    private val mutex = Mutex()

    override suspend fun read(account: AccountSession, request: InventoryRequest, online: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val origin = requireNotNull(privateEndpoint(settings.endpoint()))
                if (account.mock || account.accountId.isBlank() || "inventory-reports" !in account.authorizedModules ||
                    !account.expiresAt.isAfter(Instant.now())) throw InventoryDenied()
                val empty = InventorySnapshot(origin, account.accountId, emptyList(), emptyList())
                var snapshot = runCatching {
                    cache.load(origin,account.accountId)?.let { gson.fromJson(it.decodeToString(), InventorySnapshot::class.java) }
                        ?.takeIf { it.matches(origin,account.accountId) }
                }.getOrNull() ?: empty
                suspend fun persist(snapshot: InventorySnapshot) {
                    val bytes = gson.toJson(snapshot).toByteArray()
                    cache.replace(InventorySnapshotEntity(origin = origin, account = account.accountId, snapshot = bytes))
                }
                fun cached(message: String): InventoryResult {
                    val chosen = request.warehouse ?: snapshot.warehouses.firstOrNull()?.id
                    val key = request.copy(warehouse = chosen)
                    val page = snapshot.pages.firstOrNull { it.request == key &&
                        snapshot.warehouses.any { w -> w.id == it.value.warehouseId } }?.value
                    return InventoryResult(snapshot.warehouses, page, true,
                        if (page == null) "$message. No saved results for this selection." else message)
                }
                if (!canReachInventory(origin,online)) return@withLock cached("Offline")
                if (account.offline) return@withLock cached("Sign in online to renew access")
                try {
                    val saved = credentials.accessToken()?.takeIf { it.first == origin } ?: throw InventoryDenied()
                    val client = api.create(origin, MockSignIn.localTrust(context,origin), installation::headers)
                    val token = "Bearer " + saved.second
                    val options = client.warehouses(token)
                    require(options.all { it.id > 0 && it.code.isNotBlank() })
                    snapshot = snapshot.restrict(options)
                    // Persist revocations before any subsequent network failure can trigger fallback.
                    persist(snapshot)
                    val id = request.warehouse ?: options.firstOrNull()?.id
                        ?: return@withLock InventoryResult(options,null,false)
                    if (options.none { it.id == id }) throw InventoryDenied()
                    val page = if (request.item != null)
                        client.containers(token,id,request.item,request.page,request.filters["containerNo"])
                    else client.inventory(token,id,request.parameters())
                    val next = snapshot.save(request.copy(warehouse = id),page)
                    persist(next)
                    Log.i("Inventory","Page refreshed")
                    InventoryResult(options,page,false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is InventoryDenied || (e is HttpException && e.code() in listOf(401,403))) {
                        cache.clear(origin,account.accountId)
                        throw InventoryDenied()
                    }
                    Log.w("Inventory","Refresh failed: " + e.javaClass.simpleName)
                    if (e is HttpException && e.code() == 404)
                        InventoryResult(snapshot.warehouses,null,false,"Item changed. Refresh the list.")
                    else cached(if (e is IOException) "Connection failed" else "Refresh failed")
                }
            }
        }
}
