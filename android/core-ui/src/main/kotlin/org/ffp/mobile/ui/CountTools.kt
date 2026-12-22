package org.ffp.mobile.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.ffp.mobile.network.*
import java.time.LocalDate
import java.util.UUID

internal fun codeLines(lines: List<BlindLine>,value: String) =
    lines.filter { it.matchesCode(value.trimEnd('\r','\n','\t')) }

internal fun BlindLine.identification() =
    listOfNotNull(code ?: codes?.takeIf { it.isNotEmpty() }?.let { it.singleOrNull() ?: "${it.size} codes" },name,description,unit,condition,expiry,storageLabel)
        .filter(String::isNotBlank).joinToString(" · ")

@Composable
internal fun CountTools(sheet: BlindSheet, input: String, offline: Boolean, quantities: Map<Long,String>,
    wedge: Pair<Long,String>?, locate: (BlindLine)->Unit, add: (BlindLine,String)->Unit) {
    val context = LocalContext.current
    var matches by remember { mutableStateOf<List<BlindLine>?>(null) }
    var catalogue by remember { mutableStateOf<List<BlindLine>?>(null) }
    var selection by remember { mutableStateOf<BlindLine?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var duplicate by remember { mutableStateOf<BlindLine?>(null) }
    fun scan(raw: String) {
        val code = raw.trimEnd('\r','\n','\t')
        if (code.isBlank()) { message = "Enter a Code or scan an item."; return }
        val found = codeLines(sheet.items,code)
        when (found.size) {
            1 -> locate(found.single())
            0 -> {
                if (!sheet.canAdd) { message = "No matching count line. Additions are not authorized."; return }
                val refs = codeLines(sheet.catalogue.orEmpty(),code)
                when (refs.size) {
                    0 -> message = if (offline || sheet.catalogue == null)
                        "Code could not be verified. Refresh online or search downloaded items."
                        else "Code not recognized in this warehouse and cycle. Search the catalogue or scan again."
                    1 -> selection = refs.single()
                    else -> catalogue = refs
                }
            }
            else -> matches = found
        }
    }
    LaunchedEffect(wedge) { wedge?.let { scan(it.second) } }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let(::scan) ?: run { message = "No barcode captured. Retry or enter the Code." }
    }
    fun camera() {
        try {
            scanner.launch(ScanOptions().setPrompt("Scan inventory Code").setBeepEnabled(false)
                .setOrientationLocked(false).setBarcodeImageEnabled(false))
        } catch (_: Exception) { message = "Camera unavailable. Enter the Code or use a keyboard scanner." }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) camera() else message = "Camera permission denied. Enter the Code or use a keyboard scanner."
    }
    TextButton(onClick = { scan(input) }) { Text("Find Code") }
    TextButton(onClick = {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) camera()
        else permission.launch(Manifest.permission.CAMERA)
    }) { Text("Scan") }
    if (sheet.canAdd) TextButton(onClick = { catalogue = sheet.catalogue.orEmpty() }) { Text("Add Item") }

    if (message != null) AlertDialog(onDismissRequest = { message = null },text = { Text(message.orEmpty()) },
        confirmButton = { TextButton(onClick = { message = null }) { Text("Close") } },
        dismissButton = { if (sheet.canAdd) TextButton(onClick = { message = null; catalogue = sheet.catalogue.orEmpty() }) { Text("Search items") } })
    matches?.let { rows ->
        AlertDialog(onDismissRequest = { matches = null },title = { Text("Select count line") },text = {
            LazyColumn(Modifier.heightIn(max = 350.dp)) {
                items(rows) { row ->
                    Text(row.identification() + " · Line " + row.id + " · Count " + (quantities[row.id] ?: "Uncounted"),
                        Modifier.fillMaxWidth().clickable { matches = null; locate(row) }.padding(vertical = 14.dp))
                    HorizontalDivider()
                }
            }
        },confirmButton = { TextButton(onClick = { matches = null }) { Text("Cancel") } },
            dismissButton = { if (sheet.canAdd) TextButton(onClick = { matches = null; catalogue = sheet.catalogue.orEmpty() }) { Text("Add Item") } })
    }
    catalogue?.let { options ->
        var query by remember { mutableStateOf("") }
        val rows = remember(options,query) { options.filter { query.isBlank() || it.matchesCode(query) ||
            it.name.contains(query,true) || it.description?.contains(query,true) == true } }
        AlertDialog(onDismissRequest = { catalogue = null },title = { Text("Find inventory item") },text = {
            Column {
                OutlinedTextField(query,{ query = it },label = { Text("Code, name or description") },singleLine = true)
                if (rows.isEmpty()) Text(if (offline) "No downloaded match. Refresh online." else "No matching inventory.")
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(rows) { row ->
                        Text(row.identification()+" · Ref "+row.id,Modifier.fillMaxWidth().clickable {
                            catalogue = null; selection = row
                        }.padding(vertical = 14.dp))
                        HorizontalDivider()
                    }
                }
            }
        },confirmButton = { TextButton(onClick = { catalogue = null }) { Text("Cancel") } })
    }
    selection?.let { product ->
        var unit by remember { mutableStateOf(product.unitId) }
        var condition by remember { mutableStateOf(product.conditionId) }
        var expiry by remember { mutableStateOf(product.expiry.orEmpty()) }
        var quantity by remember { mutableStateOf("") }
        val u = sheet.units.orEmpty().find { it.id == unit }
        val c = sheet.conditions.orEmpty().find { it.id == condition }
        val dateOk = expiry.isEmpty() || runCatching { LocalDate.parse(expiry).year in 1753..9999 }.getOrDefault(false)
        val effectiveQuantity = quantity.ifEmpty { "0" }
        val valid = effectiveQuantity.matches(Regex("[0-9]+([.][0-9]{1,4})?")) &&
            effectiveQuantity.toBigDecimalOrNull()?.let { it <= java.math.BigDecimal("922337203685477.5807") } == true
        AlertDialog(onDismissRequest = { selection = null },title = { Text("Add count item") },text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Code " + (product.code ?: "—"))
                Text(product.name)
                product.description?.let { Text(it) }
                ReferenceSelector("Unit",sheet.units.orEmpty(),u) { unit = it }
                ReferenceSelector("Condition",sheet.conditions.orEmpty(),c) { condition = it }
                OutlinedTextField(expiry,{ expiry = it },label = { Text("Expiry (YYYY-MM-DD)") },isError = !dateOk)
                OutlinedTextField(quantity,{ if (it.length<=40) quantity = it },placeholder = { Text("0") },label = { Text("Count") },singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    isError = quantity.isNotBlank() && !valid)
            }
        },confirmButton = {
            TextButton(enabled = u != null && c != null && dateOk && valid,onClick = {
                val id = UUID.randomUUID()
                val line = product.copy(referenceId = product.id,id = id.leastSignificantBits, clientId = id.toString(),
                    unitId = unit,unit = u?.name,conditionId = condition,condition = c?.name,
                    expiry = expiry.ifEmpty { null })
                val existing = sheet.items.filter { it.sameStock(line) }
                when (existing.size) {
                    0 -> { selection=null; add(line,effectiveQuantity) }
                    1 -> duplicate=existing.single()
                    else -> { selection=null; matches=existing }
                }
            }) { Text("Add") }
        },dismissButton = { TextButton(onClick = { selection = null }) { Text("Cancel") } })
    }
    duplicate?.let { line ->
        AlertDialog(onDismissRequest = { duplicate = null },text = {
            Text("An item with these details already exists on this count sheet.")
        },confirmButton = { TextButton(onClick = { duplicate = null; selection = null; locate(line) }) {
            Text("Open Existing Item")
        } },dismissButton = { TextButton(onClick = { duplicate = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ReferenceSelector(label: String,options: List<CountReference>,current: CountReference?,pick: (Long)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text(label + " · " + (current?.name ?: "Select")) }
        DropdownMenu(expanded,{ expanded = false }) {
            options.forEach { value ->
                DropdownMenuItem(text = { Text(value.name) },onClick = { pick(value.id); expanded = false })
            }
        }
    }
}
