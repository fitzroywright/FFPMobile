package org.ffp.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import org.ffp.mobile.auth.*
import org.ffp.mobile.network.InventoryRow
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val navy = Color(0xFF091A40)
private val blue = Color(0xFF0749EC)
internal fun BigDecimal?.quantity() = this?.let { value ->
    java.text.NumberFormat.getNumberInstance(java.util.Locale.US).apply {
        isGroupingUsed = true
        maximumFractionDigits = value.scale().coerceAtLeast(0)
    }.format(value)
} ?: "Unavailable"

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun InventoryScreen(source: InventorySource, account: AccountSession, online: Boolean,
    back: () -> Unit, denied: () -> Unit) {
    var columnNames by rememberSaveable { mutableStateOf(StockColumn.defaults.map { it.name }) }
    val columns = StockColumn.entries.filter { it.name in columnNames }
    val scroll = rememberScrollState()
    var request by remember { mutableStateOf(InventoryRequest(records = columns.any { it.record })) }
    var chooseColumns by remember { mutableStateOf(false) }
    var filtering by remember { mutableStateOf(false) }
    var parent by remember { mutableStateOf(InventoryRequest()) }
    var input by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var result by remember(request,online,account) { mutableStateOf<InventoryResult?>(null) }
    var busy by remember(request,online,account) { mutableStateOf(true) }
    var failed by remember(request,online,account) { mutableStateOf(false) }
    val detail = request.item != null
    val keyboard = LocalSoftwareKeyboardController.current
    fun leave() { if (detail) request = parent else back() }
    fun search() {
        keyboard?.hide()
        request = request.copy(warehouse = result?.page?.warehouseId ?: request.warehouse,
            search = input.trim(), page = 1)
        refresh++
    }
    BackHandler { leave() }
    LaunchedEffect(request,refresh,online,account) {
        busy = true
        failed = false
        try {
            result = source.read(account,request,online)
        } catch (e: CancellationException) {
            throw e
        } catch (_: InventoryDenied) {
            result = null
            denied()
        } catch (_: Exception) {
            result = null
            failed = true
        } finally { busy = false }
    }
    val current = result
    val page = current?.page
    val warehouse = page?.warehouseId ?: request.warehouse
    val selected = current?.warehouses?.find { it.id == warehouse }
    val changed = request.copy(warehouse = warehouse)
    val cached = current?.cached == true || account.offline
    if (chooseColumns) StockColumns(columns, { selectedColumns ->
        columnNames = selectedColumns.map { it.name }
        chooseColumns = false
        request = changed.copy(page = 1,records = selectedColumns.any { it.record })
    }, { chooseColumns = false })
    if (filtering) StockFilters(request, {
        request = changed.copy(page = 1,filters = it)
        filtering = false
    }, { filtering = false })
    PullToRefreshBox(isRefreshing = busy && current != null, onRefresh = { refresh++ },
        modifier = Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
        key(request) {
            LazyColumn(Modifier.widthIn(max = if (detail) 780.dp else 1250.dp).fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = ::leave) { Text(if (detail) "‹ Inventory" else "‹ Dashboard", color = blue) }
                        Text(if (detail) "Container details" else "Inventory", Modifier.semantics { heading() },
                            color = navy, fontWeight = FontWeight.Bold, fontSize = 23.sp)
                        var expanded by remember { mutableStateOf(false) }
                        Box {
                            TextButton(onClick = { expanded = true }, enabled = !detail && !current?.warehouses.isNullOrEmpty()) {
                                Text(selected?.let { it.code + " · " + it.name + if (detail) "" else "  ▾" }
                                    ?: "Warehouse", color = navy, fontSize = 18.sp)
                            }
                            DropdownMenu(expanded, { expanded = false }) {
                                current?.warehouses?.forEach { w ->
                                    DropdownMenuItem(text = { Text(w.code + " · " + w.name) }, onClick = {
                                        expanded = false
                                        input = ""
                                        request = InventoryRequest(w.id,records = request.records)
                                    })
                                }
                            }
                        }
                        TextButton(onClick = { refresh++ }, enabled = !busy) { Text("Refresh", color = blue) }
                    }
                    val status = when {
                        busy -> "Loading…"
                        failed -> "Inventory unavailable. Try again."
                        cached -> current?.message.orEmpty() + if (page != null) " · Cached, may be outdated" else ""
                        else -> current?.message ?: "Online"
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        Text((if (page?.demoData == true || selected?.demoData == true) "Demo data · " else "") + status, color = if (cached || failed) Color(0xFF904304) else navy)
                        if (page != null) {
                            val age = java.time.Duration.between(Instant.parse(page.retrievedAt),Instant.now()).toMinutes().coerceAtLeast(0)
                            val timestamp = DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm")
                                .withZone(ZoneId.systemDefault()).format(Instant.parse(page.retrievedAt))
                            Text("Last retrieved $timestamp" + if (cached) " · $age min ago" else "", color = Color(0xFF475672), fontSize = 14.sp)
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = blue)
                }
                if (!detail) item {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val wide = maxWidth >= 850.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale
                        FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(value = input, onValueChange = { input = it.take(120) },
                                modifier = if (wide) Modifier.weight(1f) else Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(12.dp),
                                label = { Text(if (request.records) "Name, code, lot, purpose, container or serial" else "Item name, description or code") },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { search() }),
                                trailingIcon = { TextButton(onClick = ::search) { Text("Search", color = blue) } })
                            var sorts by remember { mutableStateOf(false) }
                            Row(if (wide) Modifier else Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { filtering = true }) { Text(if (request.filters.isEmpty()) "Filters" else "Filters (${request.filters.size})",color = blue) }
                                TextButton(onClick = { chooseColumns = true }) { Text("Columns",color = blue) }
                                if (!wide) Spacer(Modifier.weight(1f))
                                Box {
                                    TextButton(onClick = { sorts = true }) { Text("Sort: " + request.sort, color = blue) }
                                    DropdownMenu(sorts, { sorts = false }) {
                                        listOf("name","quantity","expiry","location","bin").forEach { sort ->
                                            DropdownMenuItem(text = { Text(sort) }, onClick = {
                                                sorts = false
                                                request = changed.copy(sort = sort,page = 1)
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (page != null) {
                    if (page.rows.isEmpty()) item { Text("No matching inventory",color = navy) }
                    if (detail) items(page.rows,key = { it.id }) { row -> InventoryCard(row) }
                    else {
                        stickyHeader { StockGridRow(columns,scroll) }
                        itemsIndexed(page.rows,key = { _,row -> row.id }) { i,row ->
                            StockGridRow(columns,scroll,row,selected?.name.orEmpty(),i % 2 == 1) {
                                parent = changed
                                request = InventoryRequest(warehouse,row.batchId ?: row.id,
                                    filters = request.filters.filterKeys { it in setOf("location","bin","containerNo","receivedFrom","receivedThrough") })
                            }
                        }
                    }
                } else if (!busy && !failed && current?.warehouses?.isEmpty() == true && !cached)
                    item { Text("No authorized warehouses",color = navy) }
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = request.page > 1, onClick = { request = changed.copy(page = request.page-1) }) {
                            Text("Previous")
                        }
                        Text("Page " + request.page.toBigDecimal().quantity(),color = navy)
                        TextButton(enabled = page != null && page.page*page.size < (page.total ?: 0),
                            onClick = { request = changed.copy(page = request.page+1) }) { Text("Next") }
                    }
                }
            }
        }
    }
}

@Composable
private fun InventoryCard(row: InventoryRow) {
    Surface(color = Color.White, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp,Color(0xFFD4DBEA))) {
        Column(Modifier.fillMaxWidth()
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(row.name, color = navy,fontWeight = FontWeight.Bold,fontSize = 19.sp)
            row.code?.let { Text(it,color = Color(0xFF465574)) }
            row.category?.takeIf { it.isNotBlank() }?.let { Text("Category: $it",color = navy) }
            row.subCategory?.takeIf { it.isNotBlank() }?.let { Text("SubCategory: $it",color = navy) }
            Text("Bin: " + StockColumn.Bin.value(row,""), color = navy)
            Text("Location: " + StockColumn.Location.value(row,""), color = navy)
            Text(row.onHand.quantity() + " " + row.unit + " on hand",color = blue,
                fontWeight = FontWeight.Bold,fontSize = 18.sp)
            Text("Pending " + row.onOrder.quantity() + " · Available " + row.available.quantity(),color = navy)
            Text((row.condition ?: "Condition unavailable") + " · Expiry " +
                (row.expiry?.take(10) ?: "not recorded"),color = navy)
            Column {
                Text("Container " + (row.container?.takeIf { it.isNotBlank() } ?: row.containerId ?: "Unavailable"),color = navy)
                Text("Serial " + (row.serial?.takeIf { it.isNotBlank() } ?: "Unavailable"),color = navy)
                row.description?.takeIf { it.isNotBlank() && it != row.name }?.let { Text(it,color = navy) }
                row.lotNumber?.let { Text("Lot $it",color = navy) }
                row.purpose?.let { Text(it,color = navy) }
                row.dateReceived?.let { Text("Received " + it.take(10),color = navy) }
            }
        }
    }
}
