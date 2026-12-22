package org.ffp.mobile.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.ffp.mobile.auth.InventoryRequest
import org.ffp.mobile.network.InventoryRow
import java.time.LocalDate

internal enum class StockColumn(val label: String, val width: Int, val numeric: Boolean = false,
    val record: Boolean = false) {
    Warehouse("Warehouse",160), Category("Category",185), SubCategory("SubCategory",200),
    Name("Name",235), Description("Description",300,record = true),
    Unit("Unit Of Measure",155), Purpose("Purpose",165,record = true),
    Condition("Condition",145), Location("Location",155), Bin("Bin",130), Lot("Lot No",150,record = true),
    Received("Date Received",165,record = true), Expiry("Date Expired",145),
    OnHand("On Hand",125,true), OnOrder("Pending",125,true), Available("Available",125,true),
    Code("Item code",150,record = true), Container("Container No",175,record = true);

    fun value(row: InventoryRow, warehouse: String): String = when (this) {
        Warehouse -> warehouse
        Name -> row.name
        Code -> row.code
        Description -> row.description
        Category -> row.category
        SubCategory -> row.subCategory
        Unit -> row.unit
        Purpose -> row.purpose
        OnHand -> row.onHand.quantity()
        OnOrder -> row.onOrder.quantity()
        Available -> row.available.quantity()
        Expiry -> row.expiry?.take(10)
        Condition -> row.condition
        Location -> if (row.multipleLocations) "Multiple" else row.location
        Bin -> row.bin
        Lot -> row.lotNumber
        Container -> row.container
        Received -> row.dateReceived?.take(10)
    }?.takeIf { it.isNotBlank() } ?: "—"

    companion object {
        val defaults = listOf(Name,Unit,OnHand,OnOrder,Available)
    }
}

@Composable
internal fun StockGridRow(columns: List<StockColumn>, scroll: ScrollState, row: InventoryRow? = null,
    warehouse: String = "", odd: Boolean = false, open: (() -> Unit)? = null) {
    val background = if (row == null) Color(0xFFE5EEFF) else if (odd) Color(0xFFF6F8FC) else Color.White
    BoxWithConstraints(Modifier.fillMaxWidth().background(background)) {
        val viewport = maxWidth
        val compact = viewport < 600.dp
        val extra = (maxWidth - columns.sumOf { it.width }.dp).coerceAtLeast(0.dp)
        Row(Modifier.horizontalScroll(scroll).then(if (open == null) Modifier else
            Modifier.clickable(role = Role.Button, onClick = open)).heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically) {
            columns.forEach { col ->
                val width = when {
                    compact && col == StockColumn.Name -> viewport * .42f
                    compact && col == StockColumn.Unit -> viewport * .30f
                    compact && col.numeric -> (viewport * .28f).coerceAtLeast(84.dp)
                    col == StockColumn.Name -> col.width.dp + extra
                    else -> col.width.dp
                }
                Text(if (row == null) col.label else col.value(row, warehouse),
                    modifier = Modifier.width(width).padding(horizontal = if (compact) 5.dp else 10.dp, vertical = 12.dp),
                    fontSize = 15.sp, lineHeight = 20.sp,
                    fontWeight = if (row == null || col == StockColumn.Name) FontWeight.Bold else FontWeight.Normal,
                    color = if (row != null && col == StockColumn.Name) Color(0xFF0649C5) else Color(0xFF102347),
                    textAlign = if (col.numeric) TextAlign.End else TextAlign.Start)
            }
        }
    }
    HorizontalDivider(color = Color(0xFFDCE3EF))
}

@Composable
internal fun StockColumns(selected: List<StockColumn>, change: (List<StockColumn>) -> Unit, close: () -> Unit) {
    var chosen by remember { mutableStateOf(selected) }
    AlertDialog(onDismissRequest = close, title = { Text("Report columns") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                StockColumn.entries.forEach { column ->
                    val checked = column in chosen
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(checked,enabled = column != StockColumn.Name,role = Role.Checkbox) {
                            chosen = if (it) chosen + column else chosen - column
                        },verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked,null,enabled = column != StockColumn.Name)
                        Text(column.label,Modifier.padding(start = 12.dp))
                    }
                }
                TextButton(onClick = { chosen = StockColumn.defaults }) { Text("Reset to defaults") }
            }
        }, confirmButton = { TextButton(onClick = { change(StockColumn.entries.filter { it in chosen }) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun StockFilters(request: InventoryRequest, apply: (Map<String,String>) -> Unit, close: () -> Unit) {
    var values by remember { mutableStateOf(request.filters) }
    fun valid(key: String) = values[key].isNullOrBlank() || runCatching { LocalDate.parse(values[key]) }.isSuccess
    fun ordered(start: String, end: String) = values[start].isNullOrBlank() || values[end].isNullOrBlank() ||
        values.getValue(start) <= values.getValue(end)
    val dates = listOf("from","through","receivedFrom","receivedThrough")
    val expiry = ordered("from","through")
    val received = ordered("receivedFrom","receivedThrough")
    AlertDialog(onDismissRequest = close, title = { Text("Filter inventory") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for ((key,label) in listOf("category" to "Category", "subCategory" to "SubCategory",
                "location" to "Location", "bin" to "Bin",
                "unit" to "Unit Of Measure", "condition" to "Condition",
                "containerNo" to "Container No",
                "receivedFrom" to "Date Received from (YYYY-MM-DD)",
                "receivedThrough" to "Date Received through (YYYY-MM-DD)",
                "from" to "Expiry from (YYYY-MM-DD)", "through" to "Expiry through (YYYY-MM-DD)")) {
                OutlinedTextField(values[key].orEmpty(), { values = values + (key to it.take(80)) },
                    label = { Text(label) }, singleLine = true,
                    isError = key in dates && !valid(key))
            }
            if (!received) Text("Check the Date Received range.")
            if (!expiry) Text("Check the expiry date range.")
            TextButton(onClick = { values = emptyMap() }) { Text("Clear filters") }
        }
    }, confirmButton = {
        TextButton(onClick = { apply(values.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }) },
            enabled = dates.all(::valid) && expiry && received) { Text("Apply") }
    }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
