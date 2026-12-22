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
import org.ffp.mobile.database.CountAddition
import retrofit2.HttpException
import org.ffp.mobile.sync.*
import org.ffp.mobile.database.*
import kotlinx.coroutines.flow.*
import java.io.IOException
import java.util.UUID
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

data class DraftView(val headers: List<CountHeader>, val sheet: BlindSheet?, val quantities: Map<Long,String>,
    val cached: Boolean,val progress: Map<Long,Pair<Int,Int>> = emptyMap())

interface DraftSource {
    fun status(account: AccountSession,sheet: BlindSheet): Flow<String?> = flowOf(null)
    suspend fun submit(account: AccountSession,sheet: BlindSheet): Unit = error("Processing unavailable")
    suspend fun read(account: AccountSession, online: Boolean, selected: CountHeader?): DraftView
    suspend fun add(account: AccountSession,sheet: BlindSheet,line: BlindLine,quantity: String): Unit =
        error("Draft additions unavailable")
    suspend fun record(account: AccountSession, sheet: BlindSheet, line: Long, value: String)
}

internal fun validPhysical(value: String) = value.isEmpty() ||
    (value.length <= 40 && Regex("[0-9]+([.][0-9]+)?").matches(value) && value.toBigDecimalOrNull()?.let { it.scale() <= 4 && it <= java.math.BigDecimal("922337203685477.5807") } == true)

// Keep edits sparse so progress still distinguishes untouched rows from explicit zeros.
internal fun physicalSnapshot(lines: List<Long>, edits: Map<Long,String>): Map<Long,String> {
    val result = lines.associateWith { edits[it] ?: "0" }
    require(result.isNotEmpty() && result.size == lines.size && result.keys.containsAll(edits.keys))
    require(result.values.all { it.isNotBlank() && validPhysical(it) })
    return result
}

@Singleton
class CountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DeviceSettings, private val api: MobileApiFactory,
    private val credentials: CredentialStore, private val installation: InstallationKey,
    vault: KeystoreVault,
    private val sessions: WarehouseSessions,private val scheduler: OutboxScheduler,
    private val outbox: OutboxRepository,private val mobile: dagger.Lazy<MobileDatabase>,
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

    fun bind(account: AccountSession?) {
        sessions.session = null
        val origin = privateEndpoint(settings.endpoint()) ?: return
        if (account == null || account.mock || account.accountId.isBlank() ||
            "stock-counts" !in account.authorizedModules || account.expiresAt <= Instant.now()) return
        val key = owner(account,origin)
        val transport = object: OutboxTransport {
            override suspend fun reconcile(entry: OutboxEntry) = submit(entry,entry.id)
            override suspend fun submit(entry: OutboxEntry,idempotencyKey: String): ServerReceipt {
                if (account.offline || account.expiresAt <= Instant.now() || entry.accountId != key ||
                    privateEndpoint(settings.endpoint()) != origin) throw IOException("Sign in online")
                val token = credentials.accessToken()?.takeIf { it.first == origin } ?: throw IOException("Session unavailable")
                val client = api.create(origin,MockSignIn.localTrust(context,origin),installation::headers)
                val bearer = "Bearer " + token.second
                val body = gson.fromJson(entry.payload,CountSubmission::class.java)
                if (body.submissionId != idempotencyKey) throw IOException("Submission identity mismatch")
                try {
                    val identity = client.validate(bearer)
                    if (identity.accountId != account.accountId || "stock-counts" !in identity.authorizedModules.orEmpty())
                        throw IOException("Account changed")
                    val receipt = try {
                        client.countReceipt(bearer,body.warehouseId,body.sheetId,body.submissionId)
                    } catch (e: HttpException) {
                        if (e.code() != 404) throw e
                        client.submitCount(bearer,body.warehouseId,body.sheetId,body)
                    }
                    if (receipt.submissionId != entry.id || receipt.sheetId != body.sheetId ||
                        receipt.warehouseId != body.warehouseId || receipt.stageId != body.stageId ||
                        receipt.revision != body.revision || receipt.processedAt.isNullOrBlank() ||
                        receipt.addedIds?.keys != body.additions.map { it.clientId }.toSet())
                        throw IOException("Receipt mismatch")
                    return ServerReceipt(entry.id,entry.serverRevision+1,TransactionStage.ACCEPTED)
                } catch (e: HttpException) {
                    val state = when(e.code()) {
                        409 -> TransactionStage.CONFLICT
                        400,403,413,422 -> TransactionStage.REJECTED
                        else -> throw IOException("Processing unavailable")
                    }
                    return ServerReceipt(entry.id,entry.serverRevision+1,state,"HTTP " + e.code())
                }
            }
        }
        sessions.session = SyncSession(SyncScope("warehouse-operations",key),transport)
        if (!account.offline) scheduler.requestSync()
    }

    private fun partitionKey(key: String,sheet: BlindSheet) = key + "\n" + sheet.header.demoData +
        (sheet.stageId?.let { "\n" + submissionKey(key,sheet) } ?: "")

    private fun submissionKey(key: String,sheet: BlindSheet) = UUID.nameUUIDFromBytes(
        gson.toJson(listOf(key,sheet.header.demoData,sheet.header.warehouseId,sheet.header.id,
            sheet.stageId,sheet.revision)).toByteArray()).toString()

    override fun status(account: AccountSession,sheet: BlindSheet): Flow<String?> = flow {
        val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
        emitAll(mobile.get().outbox().watchCount(submissionKey(key,sheet),key).map { entry ->
            when(entry?.stage) {
                null -> null
                TransactionStage.ACCEPTED -> "Processed by FFP Manager"
                TransactionStage.CONFLICT -> "Conflict · draft retained for review"
                TransactionStage.REJECTED -> "Rejected · draft retained for review"
                else -> "Pending synchronization"
            }
        })
    }.flowOn(Dispatchers.IO)

    override suspend fun submit(account: AccountSession,sheet: BlindSheet) = withContext(Dispatchers.IO) {
        lock.withLock {
            val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h = sheet.header
            require(h in headers(key) && sheet.canSubmit && sheet.requireComplete != null)
            val partition = partitionKey(key,sheet)
            val counts = physicalSnapshot(sheet.items.map { it.id },
                db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity })
            val id = submissionKey(key,sheet)
            val existing = sheet.items.filter { it.clientId == null }.mapNotNull { item ->
                counts[item.id]?.let { CountValue(item.id,it) }
            }
            val added = sheet.items.filter { it.clientId != null }.map { item ->
                require(sheet.canAdd)
                NewCountValue(requireNotNull(item.clientId),requireNotNull(item.referenceId),item.code,item.name,
                    item.description,requireNotNull(item.unitId),requireNotNull(item.conditionId),item.expiry,
                    counts.getValue(item.id))
            }
            val body = CountSubmission(id,h.warehouseId,h.id,requireNotNull(sheet.stageId),
                requireNotNull(sheet.revision),h.demoData,Instant.now().toString(),existing,added)
            outbox.enqueue(OutboxEntry.warehouse(key,TransactionKind.INVENTORY_COUNT,gson.toJson(body)).copy(id=id))
        }
    }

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
                if (selected == null) {
                    val progress = db.progress(key + "\n" + (list.firstOrNull()?.demoData ?: false))
                        .associate { it.sheet to (it.counted to it.added) }
                    return@withLock DraftView(list,null,emptyMap(),cached,progress)
                }
                val h = list.singleOrNull { it.id == selected.id && it.warehouseId == selected.warehouseId }
                    ?: error("Sheet no longer available")
                if (h.demoData != selected.demoData) throw SheetChanged()
                // Keep the original v1 download with its quantities when a stage opens.
                val latestKey = key + "\nlatest\n" + h.demoData
                val partition = fresh?.let { partitionKey(key,it) }
                    ?: db.load(latestKey,h.warehouseId,h.id)?.decodeToString()
                    ?: (key + "\n" + h.demoData)
                val old = db.load(partition,h.warehouseId,h.id)?.let {
                    gson.fromJson(it.decodeToString(),BlindSheet::class.java)
                }
                val sheet = fresh ?: old ?: error("Sheet not downloaded")
                val values = db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity }
                val added = db.additions(partition,h.warehouseId,h.id).map {
                    gson.fromJson(it.decodeToString(),BlindLine::class.java)
                }
                if (sheet.header != h) throw SheetChanged()
                if (values.isNotEmpty() || added.isNotEmpty()) {
                    if (old == null || old.stageId != sheet.stageId ||
                        (old.revision != null && old.revision != sheet.revision)) throw SheetChanged()
                    // Preserve version 1 drafts only against identical prepared lines.
                    if (old.revision == null && old.items != sheet.items.map {
                        it.copy(unitId=null,conditionId=null,code=null,codes=null)
                    }) throw SheetChanged()
                    if (added.any { draft -> sheet.items.any { it.sameStock(draft) } }) throw SheetChanged()
                }
                require(sheet.items.size == h.lines && sheet.items.distinctBy { it.id }.size == h.lines)
                if (fresh != null) {
                    val payload = gson.toJson(sheet).toByteArray()
                    db.store(Download(partition,h.warehouseId,h.id,payload))
                    db.store(Download(latestKey,h.warehouseId,h.id,partition.toByteArray()))
                }
                DraftView(list,sheet.copy(items=sheet.items+added),values,cached)
            }
        }

    override suspend fun add(account: AccountSession,sheet: BlindSheet,line: BlindLine,quantity: String) {
        lock.withLock {
            val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h = sheet.header
            require(sheet.canAdd && h in headers(key) && line.id < 0 && line.clientId != null && quantity.isNotBlank() && validPhysical(quantity))
            require(sheet.units.orEmpty().any { it.id == line.unitId } && sheet.conditions.orEmpty().any { it.id == line.conditionId })
            require(sheet.catalogue.orEmpty().any { it.id == line.referenceId && it.name == line.name && it.description == line.description && it.code == line.code })
            require(sheet.items.none { it.sameStock(line) })
            val partition = partitionKey(key,sheet)
            require(db.additions(partition,h.warehouseId,h.id).none {
                gson.fromJson(it.decodeToString(),BlindLine::class.java).sameStock(line)
            })
            db.add(CountAddition(partition,h.warehouseId,h.id,line.id,gson.toJson(line).toByteArray()),
                PhysicalCount(partition,h.warehouseId,h.id,line.id,quantity))
        }
    }

    override suspend fun record(account: AccountSession, sheet: BlindSheet, line: Long, value: String) {
        lock.withLock {
            val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h = sheet.header
            require(validPhysical(value) && h in headers(key) && sheet.items.any { it.id == line })
            val partition = partitionKey(key,sheet)
            if (value.isEmpty()) db.clear(partition,h.warehouseId,h.id,line)
            else db.save(PhysicalCount(partition,h.warehouseId,h.id,line,value))
        }
    }
}
class SheetChanged : Exception()
