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

data class RetainedCount(val item: BlindLine,val quantity: String)

data class DraftView(val headers: List<CountHeader>, val sheet: BlindSheet?, val quantities: Map<Long,String>,
    val cached: Boolean,val progress: Map<Long,Pair<Int,Int>> = emptyMap(),
    val states: Map<Long,CountState> = emptyMap(),val localStatus: Map<Long,String> = emptyMap(),
    val retained: List<RetainedCount> = emptyList())

interface DraftSource {
    fun status(account: AccountSession,sheet: BlindSheet): Flow<String?>
    suspend fun submit(account: AccountSession,sheet: BlindSheet)
    suspend fun read(account: AccountSession, online: Boolean, selected: CountHeader?): DraftView
    suspend fun add(account: AccountSession,sheet: BlindSheet,line: BlindLine,quantity: String)
    suspend fun record(account: AccountSession, sheet: BlindSheet, line: Long, value: String)
    suspend fun returnSheet(account: AccountSession,state: CountState,reason: String)
    suspend fun revise(account: AccountSession,sheet: BlindSheet)
}

internal fun countIssue(code: Int) = when(code) {
    409 -> "Sheet changed. Refresh and review retained counts."
    403 -> "Count permission denied. Check warehouse access."
    413 -> "Sheet exceeds the submission limit."
    422 -> "Check quantities, units, conditions and added items."
    else -> "Submission rejected. Review the saved draft."
}

private fun OutboxEntry.label() = when(stage) {
    TransactionStage.ACCEPTED,TransactionStage.APPROVED -> "Submitted · accepted by FFP Manager"
    TransactionStage.POSTED -> "Posted"
    TransactionStage.CONFLICT -> "Conflict · "+(issue ?: countIssue(409))
    TransactionStage.REJECTED -> "Rejected · "+(issue ?: countIssue(400))
    else -> "Pending synchronization"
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
                    db.store(Download(key+"\nreceipt\n"+entry.id,body.warehouseId,body.sheetId,gson.toJson(receipt).toByteArray()))
                    return ServerReceipt(entry.id,entry.serverRevision+1,TransactionStage.ACCEPTED)
                } catch (e: HttpException) {
                    val state = when(e.code()) {
                        409 -> TransactionStage.CONFLICT
                        400,403,413,422 -> TransactionStage.REJECTED
                        else -> throw IOException("Processing unavailable")
                    }
                    return ServerReceipt(entry.id,entry.serverRevision+1,state,countIssue(e.code()))
                }
            }
        }
        sessions.session = SyncSession(SyncScope("warehouse-operations",key),transport)
        if (!account.offline) scheduler.requestSync()
    }

    private fun partitionKey(key: String,sheet: BlindSheet) =
        key+"\n"+sheet.header.demoData+"\n"+submissionKey(key,sheet)

    private fun submissionKey(key: String,sheet: BlindSheet) = UUID.nameUUIDFromBytes(
        gson.toJson(listOf(key,sheet.header.demoData,sheet.header.warehouseId,sheet.header.id,
            sheet.snapshotId,sheet.revision)).toByteArray()).toString()

    private fun transactionSlot(key: String,s: BlindSheet) = key+"\nattempt\n"+submissionKey(key,s)

    private suspend fun transactionId(key: String,s: BlindSheet): String {
        val h=s.header
        val slot=transactionSlot(key,s)
        db.load(slot,h.warehouseId,h.id)?.let { return it.decodeToString() }
        // Earlier releases used a deterministic submission ID. Keep it for pending retries.
        val legacy=submissionKey(key,s)
        val id=if (mobile.get().outbox().watchCount(legacy,key).first()!=null) legacy else UUID.randomUUID().toString()
        db.store(Download(slot,h.warehouseId,h.id,id.toByteArray()))
        return id
    }

    private suspend fun editable(key: String,s: BlindSheet) {
        val h=s.header
        check(h.team == null || s.canSubmit)
        val id=transactionId(key,s)
        check(mobile.get().outbox().watchCount(id,key).first()==null)
        val latest=db.load(key+"\nlatest\n"+h.demoData,h.warehouseId,h.id)?.decodeToString()
        check(latest==null || latest==partitionKey(key,s))
    }

    override suspend fun revise(account: AccountSession,sheet: BlindSheet) = withContext(Dispatchers.IO) {
        lock.withLock {
            val key=owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h=sheet.header
            require(h in headers(key))
            val old=mobile.get().outbox().watchCount(transactionId(key,sheet),key).first()
            require(old?.stage==TransactionStage.REJECTED || old?.stage==TransactionStage.CONFLICT)
            db.store(Download(transactionSlot(key,sheet),h.warehouseId,h.id,UUID.randomUUID().toString().toByteArray()))
        }
    }

    override suspend fun returnSheet(account: AccountSession,state: CountState,reason: String) {
        require(!account.offline && state.canReturn && !state.closed && reason.isNotBlank() && reason.length<=400)
        val origin=requireNotNull(privateEndpoint(settings.endpoint()))
        owner(account,origin)
        val token=credentials.accessToken()?.takeIf { it.first==origin } ?: throw InventoryDenied()
        val client=api.create(origin,MockSignIn.localTrust(context,origin),installation::headers)
        val auth="Bearer "+token.second
        if (client.validate(auth).accountId!=account.accountId) throw InventoryDenied()
        val response=client.returnCount(auth,state.warehouseId,state.sheetId,requireNotNull(state.submissionId),CountReturn(reason.trim()))
        if (!response.isSuccessful) throw HttpException(response)
    }

    private suspend fun locallySaved(key: String,h: CountHeader): OutboxEntry? {
        val id=db.load(key+"\nlastSubmission\n"+h.demoData,h.warehouseId,h.id)?.decodeToString() ?: return null
        return mobile.get().outbox().watchCount(id,key).first()
    }

    private suspend fun retained(key: String,h: CountHeader,partition: String): List<RetainedCount> {
        val previous=db.load(partition,h.warehouseId,h.id)?.let {
            gson.fromJson(it.decodeToString(),BlindSheet::class.java)
        } ?: return emptyList()
        if (previous.header.demoData!=h.demoData || previous.header.warehouseId!=h.warehouseId ||
            previous.header.id!=h.id) return emptyList()
        val entry=mobile.get().outbox().watchCount(transactionId(key,previous),key).first()
        if (entry?.stage==TransactionStage.ACCEPTED || entry?.stage==TransactionStage.POSTED) return emptyList()
        val counts=db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity }
        val additions=db.additions(partition,h.warehouseId,h.id).map {
            gson.fromJson(it.decodeToString(),BlindLine::class.java)
        }
        return (previous.items+additions).mapNotNull { line ->
            counts[line.id]?.let { RetainedCount(line,it) }
        }
    }

    override fun status(account: AccountSession,sheet: BlindSheet): Flow<String?> = flow {
        val key=owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
        val id=lock.withLock { transactionId(key,sheet) }
        emitAll(mobile.get().outbox().watchCount(id,key).map { it?.label() })
    }.flowOn(Dispatchers.IO)

    override suspend fun submit(account: AccountSession,sheet: BlindSheet) = withContext(Dispatchers.IO) {
        lock.withLock {
            val key = owner(account,requireNotNull(privateEndpoint(settings.endpoint())))
            val h = sheet.header
            require(h in headers(key) && !sheet.revision.isNullOrBlank())
            editable(key,sheet)
            val partition = partitionKey(key,sheet)
            val counts = physicalSnapshot(sheet.items.map { it.id },
                db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity })
            if (h.team != null) require(db.counts(partition,h.warehouseId,h.id).size == sheet.items.size)
            val id = transactionId(key,sheet)
            val existing = sheet.items.filter { it.clientId == null }.mapNotNull { item ->
                counts[item.id]?.let { CountValue(item.id,it) }
            }
            val added = sheet.items.filter { it.clientId != null }.map { item ->
                require(sheet.canAdd)
                NewCountValue(requireNotNull(item.clientId),requireNotNull(item.referenceId),item.code,item.name,
                    item.description,requireNotNull(item.unitId),requireNotNull(item.conditionId),item.expiry,
                    counts.getValue(item.id))
            }
            val body = CountSubmission(id,h.warehouseId,h.id,requireNotNull(sheet.snapshotId),
                requireNotNull(sheet.revision),h.demoData,Instant.now().toString(),existing,added)
            db.store(Download(key+"\nlastSubmission\n"+h.demoData,h.warehouseId,h.id,id.toByteArray()))
            outbox.enqueue(OutboxEntry.warehouse(key,TransactionKind.INVENTORY_COUNT,gson.toJson(body)).copy(id=id))
        }
    }

    override suspend fun read(account: AccountSession, online: Boolean, selected: CountHeader?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val origin = requireNotNull(privateEndpoint(settings.endpoint()))
                val key = owner(account,origin)
                var list = headers(key)
                val stateKey = key+"\ncount-status"
                var states = db.load(stateKey,0,0)?.let {
                    gson.fromJson(it.decodeToString(),Array<CountState>::class.java).associateBy { s -> s.sheetId }
                }.orEmpty()
                var fresh: BlindSheet? = null
                var cached = true
                if (!account.offline && canReachInventory(origin,online)) {
                    try {
                        val token = credentials.accessToken()?.takeIf { it.first == origin } ?: throw InventoryDenied()
                        val client = api.create(origin,MockSignIn.localTrust(context,origin),installation::headers)
                        val auth = "Bearer " + token.second
                        if (client.validate(auth).accountId!=account.accountId) throw InventoryDenied()
                        val available = client.countSheets(auth)
                        require(available.all { it.id > 0 && it.warehouseId > 0 })
                        val updated=try { client.countStates(auth) }
                        catch (e: HttpException) {
                            if (e.code()!=404 && e.code()!=503) throw e
                            // A reader-only Bridge still supplies authorized, unposted sheets.
                            available.map { CountState(it.warehouseId,it.id,it.number,"Status unavailable",null,0,null,false,false) }
                        }
                        val workStates=updated + available.filter { it.team != null }.map {
                            CountState(it.warehouseId,it.id,it.number,"Assigned",null,0,null,false,false)
                        }
                        states=workStates.associateBy { it.sheetId }
                        list=available.filter { h -> states[h.id]?.let { it.warehouseId==h.warehouseId && !it.closed }==true }
                        db.storeList(Download(key,0,0,gson.toJson(list).toByteArray()),
                            Download(stateKey,0,0,gson.toJson(workStates).toByteArray()))
                        cached=false
                        if (selected!=null && list.any { it.id==selected.id && it.warehouseId==selected.warehouseId })
                            fresh=client.countSheet(auth,selected.warehouseId,selected.id)
                    } catch (e: HttpException) {
                        if (e.code() in listOf(401,403)) {
                            db.storeList(Download(key,0,0,"[]".toByteArray()),Download(stateKey,0,0,"[]".toByteArray()))
                            throw InventoryDenied()
                        }
                        if (e.code()==404 || e.code()==409) throw SheetChanged()
                        if (e.code()<500) throw e
                        cached=true
                    } catch (_: IOException) { cached = true }
                }
                if (selected==null || states[selected.id]?.closed==true) {
                    val mode=list.firstOrNull()?.demoData ?: false
                    val progress=(db.progress(key+"\n"+mode)+db.currentProgress(key+"\nlatest\n"+mode))
                        .associate { it.sheet to (it.counted to it.added) }
                    val local=list.filter { it.id in progress }.mapNotNull { h ->
                        locallySaved(key,h)?.let { e ->
                            if (e.stage==TransactionStage.ACCEPTED && states[h.id]?.status=="Returned") null
                            else h.id to e.label()
                        }
                    }.toMap()
                    return@withLock DraftView(list,null,emptyMap(),cached,progress,states,local)
                }
                val h=list.singleOrNull { it.id==selected.id && it.warehouseId==selected.warehouseId }
                    ?: throw SheetChanged()
                if (h.demoData!=selected.demoData) throw SheetChanged()
                val latestKey=key+"\nlatest\n"+h.demoData
                val legacy=key+"\n"+h.demoData
                val last=db.load(latestKey,h.warehouseId,h.id)?.decodeToString() ?: legacy
                val raw=fresh ?: db.load(last,h.warehouseId,h.id)?.let { gson.fromJson(it.decodeToString(),BlindSheet::class.java) } ?: error("Sheet not downloaded")
                val partition=partitionKey(key,raw)
                val firstDownload=db.load(partition,h.warehouseId,h.id)==null
                val sheet=raw
                if (sheet.header!=h) throw SheetChanged()
                require(sheet.items.size==h.lines && sheet.items.distinctBy { it.id }.size==h.lines)
                val archiveKey=key+"\nretained\n"+h.demoData
                val prior=if (last!=partition) last else db.load(archiveKey,h.warehouseId,h.id)?.decodeToString()
                val retained=if (prior!=null && prior!=partition) retained(key,h,prior) else emptyList()
                if (last!=partition && retained.isNotEmpty())
                    db.store(Download(archiveKey,h.warehouseId,h.id,last.toByteArray()))
                if (fresh!=null || last!=partition) {
                    val seed=mutableListOf<PhysicalCount>()
                    val state=states[h.id]
                    if (firstDownload && h.team != null) {
                        val ids=sheet.items.map { it.id }.toSet()
                        for ((id,quantity) in sheet.previous.orEmpty()) {
                            require(id in ids && quantity.isNotBlank() && validPhysical(quantity))
                            seed.add(PhysicalCount(partition,h.warehouseId,h.id,id,quantity))
                        }
                    }
                    if (firstDownload && state?.status=="Returned" && state.submissionId!=null) {
                        // Only the original employee on this device can recover their own returned quantities.
                        val entry=mobile.get().outbox().watchCount(requireNotNull(state.submissionId),key).first()
                        if (entry!=null && entry.stage==TransactionStage.ACCEPTED) {
                            val body=gson.fromJson(entry.payload,CountSubmission::class.java)
                            if (body.demoData==h.demoData && body.sheetId==h.id && body.warehouseId==h.warehouseId) {
                                val byId=body.values.associate { it.lineId to it.quantity }
                                val returned=body.additions.associateBy { it.clientId }
                                val mappings=db.load(key+"\nreceipt\n"+entry.id,h.warehouseId,h.id)?.let {
                                    gson.fromJson(it.decodeToString(),CountReceipt::class.java).addedIds
                                }.orEmpty().entries.associate { it.value to it.key }
                                for (line in sheet.items) {
                                    val qty=byId[line.id] ?: returned[mappings[line.id]]?.quantity ?: continue
                                    seed.add(PhysicalCount(partition,h.warehouseId,h.id,line.id,qty))
                                }
                            }
                        }
                    }
                    val legacySource=if (firstDownload && last==legacy) db.load(last,h.warehouseId,h.id)?.let {
                        gson.fromJson(it.decodeToString(),BlindSheet::class.java)
                    } else null
                    val migrate=legacySource!=null && legacySource.header==h && legacySource.stageId==sheet.stageId &&
                        (legacySource.revision==sheet.revision || (legacySource.revision==null &&
                            legacySource.items==sheet.items.map { it.copy(unitId=null,conditionId=null,code=null,codes=null) }))
                    db.storeSnapshot(Download(partition,h.warehouseId,h.id,gson.toJson(sheet).toByteArray()),
                        Download(latestKey,h.warehouseId,h.id,partition.toByteArray()),seed,if (migrate) legacy else null)
                }
                val values=db.counts(partition,h.warehouseId,h.id).associate { it.line to it.quantity }
                val added=db.additions(partition,h.warehouseId,h.id).map {
                    gson.fromJson(it.decodeToString(),BlindLine::class.java)
                }
                val label=if (retained.isNotEmpty() && retained.all { values[it.item.id]==it.quantity })
                    emptyList() else retained
                DraftView(list,sheet.copy(items=sheet.items+added),values,cached,states=states,retained=label)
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
            editable(key,sheet)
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
            require(sheet.editableLine(line) && validPhysical(value) && h in headers(key) && sheet.items.any { it.id == line })
            editable(key,sheet)
            val partition = partitionKey(key,sheet)
            if (value.isEmpty()) db.clear(partition,h.warehouseId,h.id,line)
            else db.save(PhysicalCount(partition,h.warehouseId,h.id,line,value))
        }
    }
}
class SheetChanged : Exception()
