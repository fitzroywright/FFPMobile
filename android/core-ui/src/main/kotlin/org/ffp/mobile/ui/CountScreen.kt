package org.ffp.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.ffp.mobile.auth.*
import org.ffp.mobile.network.*

private val ink = Color(0xFF102448)
private val royal = Color(0xFF064DE2)

@Composable
internal fun CountScreen(source: DraftSource, account: AccountSession, online: Boolean,
    close: () -> Unit, denied: () -> Unit) {
    var selected by remember { mutableStateOf<CountHeader?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember(selected,refresh) { mutableStateOf<DraftView?>(null) }
    var error by remember(selected,refresh) { mutableStateOf<String?>(null) }
    var input by remember(selected) { mutableStateOf("") }
    var search by remember(selected) { mutableStateOf("") }
    var filter by remember(selected) { mutableStateOf("All") }
    var warehouse by remember { mutableStateOf<Long?>(null) }
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val searchFocus = remember { FocusRequester() }
    val edits = remember(selected,refresh) { mutableStateMapOf<Long,String>() }
    var saving by remember { mutableIntStateOf(0) }
    var active by remember(selected) { mutableStateOf<Long?>(null) }
    var saved by remember(selected,refresh) { mutableStateOf(false) }
    val failures = remember(selected,refresh) { mutableStateMapOf<Long,Boolean>() }
    val safe = saving == 0 && failures.isEmpty()
    fun back() {
        if (!safe) return
        if (selected == null) close() else selected = null
    }
    BackHandler { back() }
    LaunchedEffect(online) { if (online && view?.cached == true && safe && selected == null) refresh++ }
    LaunchedEffect(input) { delay(160); search = input.trim() }
    LaunchedEffect(account,selected,refresh) {
        try {
            val result = source.read(account,online,selected)
            edits.putAll(result.quantities)
            view = result
        } catch (e: CancellationException) { throw e }
        catch (_: InventoryDenied) { denied() }
        catch (_: SheetChanged) { error = "Sheet changed. Local counts retained. Check with your supervisor." }
        catch (_: Exception) { error = "Sheet unavailable. Check your connection and refresh." }
    }
    val sheet = view?.sheet
    fun save(id: Long, text: String) {
        if (sheet == null) return
        if (text.isBlank()) edits.remove(id) else edits[id] = text
        saved = false
        saving++
        scope.launch {
            try {
                source.record(account,sheet,id,text)
                failures.remove(id)
                saved = true
            } catch (e: CancellationException) { throw e }
            catch (_: InventoryDenied) { denied() }
            catch (_: Exception) { failures[id] = true }
            finally { saving-- }
        }
    }
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = ::back, enabled = safe) { Text("Back",color = royal) }
            Text(selected?.let { "Sheet " + it.number } ?: "Stock Count",Modifier.weight(1f),
                fontSize = 19.sp,fontWeight = FontWeight.Bold,color = ink)
            TextButton(onClick = { refresh++ },enabled = safe) { Text("Refresh",color = royal) }
        }
        if (view == null) {
            error?.let { Text(it,color = Color(0xFF922500)) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        val data = requireNotNull(view)
        val headers = data.headers
        if (headers.firstOrNull()?.demoData == true) Text("Demo data",color = ink)
        val h = sheet?.header
        if (h != null) {
            Text(listOfNotNull(h.warehouse,h.name,h.date).joinToString(" · "),color = ink,fontSize = 14.sp)
            h.description?.takeIf { it.isNotBlank() }?.let { Text(it,fontSize = 13.sp) }
        }
        if (!online || data.cached) Text("Offline copy · may be outdated",color = Color(0xFF884000))
        OutlinedTextField(input,{ input = it },Modifier.fillMaxWidth().focusRequester(searchFocus),
            label = { Text(if (sheet == null) "Sheet, warehouse or date" else "Name, description or product number") },
            singleLine = true,keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search = input.trim() }),
            trailingIcon = { if (input.isNotEmpty()) TextButton(onClick = { input = "" }) { Text("Clear") } })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { menu = true }) {
                    Text(if (sheet != null) filter else headers.find { it.warehouseId == warehouse }?.warehouse
                        ?: "All warehouses",color = royal)
                }
                DropdownMenu(menu,{ menu = false }) {
                    if (sheet == null) {
                        DropdownMenuItem(text = { Text("All warehouses") },onClick = { warehouse = null; menu = false })
                        headers.distinctBy { it.warehouseId }.forEach {
                            DropdownMenuItem(text = { Text(it.warehouse) },onClick = { warehouse = it.warehouseId; menu = false })
                        }
                    } else listOf("All","Uncounted","Counted").forEach {
                        DropdownMenuItem(text = { Text(it) },onClick = { filter = it; menu = false })
                    }
                }
            }
            if (sheet != null) Text(edits.size.toString() + " / " + sheet.items.size + " counted",color = ink)
        }
        if (sheet == null) {
            val shown = headers.filter { row ->
                (warehouse == null || row.warehouseId == warehouse) &&
                    listOfNotNull(row.name,row.description,row.number,row.warehouse,row.date).any { it.contains(search,true) }
            }
            if (shown.isEmpty()) Text(if (data.cached && headers.isEmpty()) "No downloaded sheets" else "No matching sheets")
            LazyColumn {
                items(shown,key = { it.id }) { row ->
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { selected = row }.padding(vertical = 6.dp)) {
                        Text(row.number + " · " + row.name,color = ink,fontWeight = FontWeight.Bold)
                        Text(listOfNotNull(row.warehouse,row.date,row.lines.toString() + " lines").joinToString(" · "),fontSize = 14.sp)
                    }
                }
            }
        } else {
            val matches = remember(sheet,search) { sheet.items.filter { row ->
                listOfNotNull(row.name,row.description,row.productNo).any { it.contains(search,true) }
            } }
            val rows = if (filter == "All") matches else matches.filter { it.id == active || it.id in failures || (it.id in edits) == (filter == "Counted") }
            if (rows.isEmpty()) Text("No matching lines")
            LazyColumn(Modifier.weight(1f)) {
                items(rows,key = { it.id }) { line ->
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                        var expanded by remember { mutableStateOf(false) }
                        Column(Modifier.weight(1f).clickable { expanded = !expanded }.padding(end = 6.dp)) {
                            Text(line.name,color = ink,fontWeight = FontWeight.SemiBold,fontSize = 15.sp)
                            Text(listOfNotNull(line.productNo,line.unit,line.condition,line.expiry).joinToString(" · "),
                                fontSize = 13.sp,lineHeight = 16.sp)
                            if (expanded) Text(line.description ?: "No description",fontSize = 13.sp)
                        }
                        val value = edits[line.id].orEmpty()
                        OutlinedTextField(value,{ next ->
                            if (next.length <= 40 && next.matches(Regex("[0-9]+([.][0-9]*)?|"))) save(line.id,next)
                        },Modifier.width(110.dp).onFocusChanged {
                            if (it.isFocused) active = line.id else if (active == line.id) active = null
                        }.semantics { contentDescription = "Count for " + line.name },
                            label = { Text("Count") },singleLine = true,isError = line.id in failures,
                            textStyle = LocalTextStyle.current.copy(textAlign = TextAlign.End),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal,imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { input = ""; searchFocus.requestFocus() }))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    saving > 0 -> "Saving…"
                    failures.isNotEmpty() -> "Not saved. Check quantity or retry."
                    saved -> "Saved on device"
                    else -> "Local draft"
                },Modifier.weight(1f),fontSize = 13.sp)
                Button(onClick = {
                    if (failures.isEmpty()) back() else failures.keys.toList().forEach { save(it,edits[it].orEmpty()) }
                },enabled = saving == 0,colors = ButtonDefaults.buttonColors(containerColor = royal)) { Text("Save Progress") }
            }
        }
    }
}
