package org.ffp.mobile.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.ffp.mobile.network.MobileApplication
import org.ffp.mobile.sync.DashboardSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class Operation(val label: String, val icon: Int, val permission: String)

private val delivery = Operation("Delivery Orders", R.drawable.dash_delivery, "delivery-orders")
internal fun menu(app: MobileApplication) = when (app) {
    MobileApplication.WAREHOUSE -> listOf(
        Operation("Inventory", R.drawable.dash_inventory, "inventory-reports"),
        delivery,
        Operation("Goods Receival", R.drawable.dash_receive, "goods-receival"),
        Operation("Return to Stock", R.drawable.dash_return, "return-to-stock"),
        Operation("Stock Transfers", R.drawable.dash_transfer, "stock-transfers"),
        Operation("Stock Count", R.drawable.dash_count, "stock-counts"),
    )
    MobileApplication.SECURITY -> listOf(
        Operation("Gate Records", R.drawable.dash_gate, "gate-records"),
        Operation("Employee Attendance", R.drawable.dash_badge, "employee-attendance"),
        Operation("Vehicle Movements", R.drawable.dash_vehicle, "vehicle-movements"),
        delivery,
    )
    MobileApplication.FIELD -> listOf(
        Operation("Tasks", R.drawable.dash_count, "tasks"),
        Operation("Itinerary", R.drawable.dash_itinerary, "itinerary"),
        Operation("Purchase Requisitions", R.drawable.dash_request, "purchase-requisitions"),
        Operation("Payment Requests", R.drawable.dash_wallet, "payment-requests"),
    )
}

// Warehouse shows granted operations even when a workflow has no destination yet.
internal fun warehouseMenu(grants: Set<String>) =
    menu(MobileApplication.WAREHOUSE).filter { it.permission in grants }

internal fun List<Operation>.available(grants: Set<String>, routes: Map<String, () -> Unit>) =
    filter { it.permission in grants && it.permission in routes }

internal data class SyncSummary(
    val details: String = "No synchronization service is connected to this session.",
    val pending: Int? = null,
    val error: Boolean = false,
    val running: Boolean = false,
    val confirmed: Boolean = false,
    val retry: (() -> Unit)? = null,
) {
    fun label(online: Boolean): String {
        val count = pending?.takeIf { it > 0 }?.let { " · $it pending" }.orEmpty()
        return when {
            !online -> "Offline$count"
            error -> "Sync error$count"
            running -> "Synchronizing$count"
            count.isNotEmpty() -> "$pending pending"
            confirmed && pending == 0 -> "All changes synchronized"
            else -> "Sync unavailable"
        }
    }
}

@Composable
internal fun accountSync(account: Any, application: MobileApplication): SyncSummary {
    val context = LocalContext.current.applicationContext
    val summary by produceState(SyncSummary(), account, application) {
        while (true) {
            value = try {
                val report = DashboardSync.read(context, application.apiId)
                if (report == null) SyncSummary() else SyncSummary(
                    report.details, report.pending, report.error, report.running, report.confirmed, report.retry)
            } catch (_: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                SyncSummary("Could not check synchronization status.", error = true)
            }
            delay(5000)
        }
    }
    return summary
}

private val ink = Color(0xFF071641)
private val line = Color(0xFFCED5E3)
private val gap = 12.dp
private val corner = RoundedCornerShape(15.dp)
private enum class Panel { Profile, Settings, Sync }

@Composable
internal fun DashboardHome(
    profile: MobileProfile, online: Boolean, name: String, mode: String, exit: () -> Unit,
    preview: ((Int) -> Unit)? = null, grants: Set<String> = emptySet(),
    routes: Map<String, () -> Unit> = emptyMap(), location: String? = null,
    sync: SyncSummary = SyncSummary(), diagnostics: String = "", retry: (() -> Unit)? = sync.retry,
    queueTest: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val title = stringResource(R.string.login_title).replace('\n', ' ')
    val organization = stringResource(R.string.dashboard_organization)
    val items = menu(profile.application)
    val sections = profile.sections + profile.primaryActions
    val sample = preview != null && name.isBlank()
    val subtitle = location ?: when (profile.application) {
        MobileApplication.FIELD -> "Field Operations"
        MobileApplication.SECURITY -> if (sample) "Main Entrance" else "Checkpoint Operations"
        MobileApplication.WAREHOUSE -> if (sample) "Central Warehouse" else "Warehouse"
    }
    var panel by remember { mutableStateOf<Panel?>(null) }
    val visible = when {
        preview != null -> items
        profile.application == MobileApplication.WAREHOUSE -> warehouseMenu(grants)
        else -> items.available(grants, routes)
    }
    Dashboard(title, subtitle, organization, visible, sync.label(online),
        profile = { panel = Panel.Profile }, settings = { panel = Panel.Settings },
        status = { panel = Panel.Sync },
        destination = { item ->
            val index = sections.indexOfFirst { it.permissionId == item.permission }
            if (preview == null) routes[item.permission]?.takeIf { item.permission in grants }
            else if (index >= 0) ({ preview(index) }) else null
        })
    val current = panel ?: return
    AlertDialog(onDismissRequest = { panel = null },
        title = { Text(if (current == Panel.Sync) "Synchronization" else current.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (current) {
                    Panel.Profile -> {
                        if (name.isNotBlank()) Text(name)
                        Text(mode)
                        if (grants.isNotEmpty()) Text(grants.sorted().joinToString(", "))
                        TextButton(onClick = exit) { Text(if (sample) "Exit Preview" else "Sign Out") }
                    }
                    Panel.Settings -> {
                        Text(organization)
                        Text("$title v" + context.packageManager.getPackageInfo(context.packageName, 0).versionName)
                        Text(mode)
                        if (diagnostics.isNotBlank()) Text(diagnostics)
                        if (preview != null) sections.forEachIndexed { i, section ->
                            if (!section.title.startsWith("Synchronization") && section.permissionId != "repackaging" && items.none { it.permission == section.permissionId })
                                TextButton(onClick = { preview(i) }) { Text(section.title) }
                        }
                    }
                    Panel.Sync -> {
                        Text(sync.label(online))
                        Text(sync.details)
                        if (retry != null) TextButton(onClick = retry, enabled = !sync.running) { Text("Retry") }
                        if (queueTest != null) TextButton(onClick = queueTest) { Text("Queue demo receipt test") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { panel = null }) { Text("Close") } })
}

@Composable
internal fun Dashboard(
    title: String, subtitle: String, organization: String, items: List<Operation>, sync: String,
    profile: () -> Unit, settings: () -> Unit, status: () -> Unit,
    destination: (Operation) -> (() -> Unit)?,
) {
    Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = gap)) {
            val scale = LocalDensity.current.fontScale
            val columns = if (maxWidth < 280.dp * scale) 1 else 2
            val compact = maxWidth < 340.dp || maxHeight < 735.dp
            val height = if (compact) 126.dp else if (maxWidth >= 520.dp) 166.dp else 142.dp
            val icon = if (compact) 70.dp else if (maxWidth >= 520.dp) 100.dp else 84.dp
            val font = if (compact) 17 else 20
            Column(Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight)) {
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 14.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, Modifier.semantics { heading() }, color = ink, fontWeight = FontWeight.Bold,
                            fontSize = if (compact) 22.sp else 27.sp, lineHeight = 30.sp)
                        Text(subtitle, color = ink, fontSize = 19.sp)
                    }
                    IconButton(onClick = profile) {
                        Icon(painterResource(R.drawable.login_user), "Profile", Modifier.size(35.dp), tint = ink)
                    }
                }
                HorizontalDivider(thickness = 2.dp, color = Color(0xFF0753E9))
                Column(Modifier.padding(vertical = gap), verticalArrangement = Arrangement.spacedBy(gap)) {
                    if (items.isEmpty()) Text("No operational workflows available", color = ink)
                    items.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                            row.forEach { item ->
                                val action = destination(item)
                                Surface(
                                    modifier = Modifier.weight(1f).heightIn(min = height).fillMaxHeight(),
                                    color = Color.White, shape = corner, border = BorderStroke(1.dp, line),
                                ) {
                                    Column(Modifier.then(if (action != null) Modifier.clickable(role = Role.Button, onClick = action)
                                        else Modifier.semantics(mergeDescendants = true) { disabled() })
                                        .padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center) {
                                        Image(painterResource(item.icon), null, Modifier.size(icon, icon * .84f),
                                            alpha = if (action == null) 0.52f else 1f)
                                        Spacer(Modifier.height(4.dp))
                                        Text(item.label, Modifier.widthIn(max = if (scale > 1.1f) androidx.compose.ui.unit.Dp.Infinity else if (compact) 115.dp else 136.dp), color = if (action == null) Color(0xFF58667C) else ink, fontSize = font.sp, lineHeight = (font + 2).sp,
                                            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                                    }
                                }
                            }
                            if (row.size < columns) Spacer(Modifier.weight(1f))
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = status)
                    .heightIn(min = 52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.dash_sync), null, Modifier.size(29.dp))
                    Text(sync, Modifier.weight(1f).padding(horizontal = 10.dp), color = Color(0xFF343943), fontSize = 17.sp)
                    Image(painterResource(R.drawable.dash_next), null, Modifier.size(21.dp))
                }
                HorizontalDivider(color = line)
                Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(organization, Modifier.weight(1f), color = ink, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                    IconButton(onClick = settings) {
                        Image(painterResource(R.drawable.dash_gear), "Settings", Modifier.size(35.dp))
                    }
                }
            }
        }
    }
}
