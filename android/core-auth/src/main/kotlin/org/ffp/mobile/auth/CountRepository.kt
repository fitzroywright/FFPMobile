package org.ffp.mobile.auth

import android.content.Context
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ffp.mobile.network.*
import org.ffp.mobile.security.*
import org.ffp.mobile.database.CountDatabase
import org.ffp.mobile.database.PhysicalCount
import org.ffp.mobile.database.Download
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

data class DraftView(val headers: List<CountHeader>, val sheet: BlindSheet?, val quantities: Map<Long,String>,
    val cached: Boolean)

interface DraftSource {
    suspend fun read(account: AccountSession, online: Boolean, selected: CountHeader?): DraftView
    suspend fun record(account: AccountSession, sheet: BlindSheet, line: Long, value: String)
}

internal fun validPhysical(value: String) = value.isEmpty() ||
    (value.length <= 40 && Regex("[0-9]+([.][0-9]+)?").matches(value) && value.toBigDecimalOrNull()?.let { it.scale() <= 4 && it <= java.math.BigDecimal("922337203685477.5807") } == true)

@Singleton
class CountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DeviceSettings, private val api: MobileApiFactory,
    private val credentials: CredentialStore, private val installation: InstallationKey,
    vault: KeystoreVault,
) : DraftSource {
    private val db by lazy { CountDatabase.open(context, vault).counts() }
    private val gson = Gson()
    private val lock = Mutex()
    private fun owner(account: AccountSession, origin: String): String {
        if (account.mock || account.accountId.isBlank() || "stock-counts" !in account.authorizedModules ||
            !account.expiresAt.isAfter(Instant.now())) throw InventoryDenied()
        return origin + "\n" + account.accountId
    }
    private suspend fun headers(key: String) = db.load(key,0,0)?.let {
        gson.fromJson(it.decodeToString(),Array<CountHeader>::class.java).toList()
    }.orEmpty()

    override suspend fun read(account: AccountSession, online: Boolean, selected: CountHeader?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val origin = requireNotNull(privateEndpoint(settings.endpoint()))
                val key = owner(account,origin)
                var list = headers(key)
                var fresh: BlindSheet? = null
                var cached = true
                if (!account.offline && canReachInventory(origin,online)) {
                    try {
                        val token = credentials.accessToken()?.takeIf { it.first == origin } ?: throw InventoryDenied()
                        val client = api.create(origin,MockSignIn.localTrust(context,origin),installation::headers)
                        val auth = "Bearer " + token.second
                        list = client.countSheets(auth)
                        require(list.all { it.id > 0 && it.warehouseId > 0 })
                        db.store(Download(key,0,0,gson.toJson(list).toByteArray()))
                        if (selected != null && list.any { it.id == selected.id && it.warehouseId == selected.warehouseId })
                            fresh = client.countSheet(auth,selected.warehouseId,selected.id)
                        cached = false
                    } catch (e: HttpException) {
                        if (e.code() in listOf(401,403,404)) {
                            db.store(Download(key,0,0,"[]".toByteArray()))
                            throw InventoryDenied()
                        }
                        throw e
                    } catch (_: IOException) { cached = true }
                }
                if (selected == null) return@withLock DraftView(list,null,emptyMap(),cached)
                val h = list.singleOrNull { it.id == selected.id && it.warehouseId == selected.warehouseId }
                    ?: error("Sheet no longer available")
                if (h.demoData != selected.demoData) throw SheetChanged()
                val partition = key + "\n" + h.demoData
                val old = db.load(partition,h.warehouseId,h.id)?.let {
                    gson.fromJson(it.decodeToString(),BlindSheet::class.java)
                }
                val sheet = fresh ?: old ?: error("Sheet not downloaded")
                val values = db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity }
                if (sheet.header != h || (values.isNotEmpty() && old != sheet)) throw SheetChanged()
                require(sheet.items.size == h.lines && sheet.items.distinctBy { it.id }.size == h.lines)
                if (fresh != null) db.store(Download(partition,h.warehouseId,h.id,gson.toJson(sheet).toByteArray()))
                DraftView(list,sheet,values,cached)
            }
        }

    override suspend fun record(account: AccountSession, sheet: BlindSheet, line: Long, value: String) {
        lock.withLock {
            val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h = sheet.header
            require(validPhysical(value) && h in headers(key) && sheet.items.any { it.id == line })
            val partition = key + "\n" + h.demoData
            if (value.isEmpty()) db.clear(partition,h.warehouseId,h.id,line)
            else db.save(PhysicalCount(partition,h.warehouseId,h.id,line,value))
        }
    }
}
class SheetChanged : Exception()
