package org.ffp.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun MobileApp(profile: MobileProfile, model: MobileViewModel) {
    val intent = (androidx.compose.ui.platform.LocalContext.current as? android.app.Activity)?.intent
    val debugPreview = model.mockAvailable && intent?.getBooleanExtra("dashboardPreview", false) == true
    var preview by rememberSaveable { mutableStateOf(debugPreview) }
    var section by rememberSaveable { mutableIntStateOf(-1) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var passwordHelpOpen by rememberSaveable { mutableStateOf(false) }
    val online by model.online.collectAsStateWithLifecycle()
    val endpoint by model.endpoint.collectAsStateWithLifecycle()
    val login by model.login.collectAsStateWithLifecycle()
    val account = login.account
    if (profile.application == org.ffp.mobile.network.MobileApplication.WAREHOUSE) {
        androidx.compose.runtime.LaunchedEffect(account,online,endpoint) { model.counts.bind(account) }
    }
    var countsOpen by remember(account?.accountId) { mutableStateOf(false) }
    val countsAllowed = profile.application == org.ffp.mobile.network.MobileApplication.WAREHOUSE &&
        account != null && !account.mock && account.accountId.isNotBlank() &&
        "stock-counts" in account.authorizedModules
    var inventoryOpen by remember(account?.accountId) { mutableStateOf(false) }
    val inventoryAllowed = profile.application == org.ffp.mobile.network.MobileApplication.WAREHOUSE &&
        account != null && !account.mock && account.accountId.isNotBlank() &&
        "inventory-reports" in account.authorizedModules
    BackHandler(inventoryOpen && inventoryAllowed) { inventoryOpen = false }
    // Only an explicit debug launch can request mock credentials.
    val mock = model.mockAvailable && intent?.getBooleanExtra("mockDemo", false) == true &&
        !intent.getBooleanExtra("previewOnly", false) && !debugPreview

    fun back() {
        if (section >= 0) section = -1 else preview = false
    }

    BackHandler(preview) { back() }
    FfpAppTheme {
        org.ffp.mobile.updates.UpdatePrompt()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                when {
                    account != null && countsAllowed && countsOpen ->
                        CountScreen(model.counts, account, online, { countsOpen = false }, model::signOut)
                    account != null && inventoryAllowed && inventoryOpen ->
                        InventoryScreen(model.inventory, account, online, { inventoryOpen = false }, model::signOut)
                    account != null -> DashboardHome(
                        profile, online, account.displayName, if (account.mock) "Mock session" else "Signed in",
                        model::signOut, grants = account.authorizedModules,
                        routes = buildMap {
                            if (inventoryAllowed) put("inventory-reports") { inventoryOpen = true }
                            if (countsAllowed) put("stock-counts") { countsOpen = true }
                        },
                        sync = accountSync(account, profile.application),

                    )
                    preview -> PreviewScreen(profile, online, section, { section = it }, ::back)
                    else -> FfpLoginScaffold(
                        profile = profile,
                        online = online,
                        configured = mock || endpoint.isNotBlank(),
                        auth = login,
                        onSignIn = { username, password -> model.signIn(profile.application, username, password, mock) },
                        openSettings = { settingsOpen = true },
                        onForgotPassword = { passwordHelpOpen = true },
                        mockHint = if (mock) model.mockCredentialsHint(profile.application) else null,
                        enrollTablet = if (!mock) ({ model.enrollTablet(profile.application) }) else null,
                    )
                }
            }
            if (settingsOpen) {
                EndpointDialog(endpoint, { settingsOpen = false }, model::saveEndpoint)
            }
            if (passwordHelpOpen) {
                FfpConfirmationDialog(
                    title = "Password help",
                    message = "Contact your administrator for help with your account.",
                    confirmLabel = "Close",
                    onConfirm = { passwordHelpOpen = false },
                    onDismiss = { passwordHelpOpen = false },
                    dismissLabel = null,
                )
            }
        }
    }
}

@Composable
private fun EndpointDialog(endpoint: String, close: () -> Unit, save: (String, (Boolean) -> Unit) -> Unit) {
    var input by rememberSaveable(endpoint) { mutableStateOf(endpoint) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Device Settings") },
        text = {
            Column {
            org.ffp.mobile.updates.CheckForUpdates(close)
            FfpTextField(
                input, { input = it; invalid = false }, "Private HTTPS API URL",
                error = if (invalid) "Enter an HTTPS URL without credentials, a query or a fragment." else null,
                hint = "Leave empty to clear the configured address.",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            }
        },
        confirmButton = { TextButton({ save(input) { if (it) close() else invalid = true } }) { Text("Save") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

@Composable
private fun PreviewScreen(profile: MobileProfile, online: Boolean, selected: Int, select: (Int) -> Unit, back: () -> Unit, verifiedName: String? = null, offline: Boolean = false) {
    val destinations = profile.sections + profile.primaryActions
    val section = destinations.getOrNull(selected)
    if (section == null) {
        DashboardHome(profile, online && !offline, verifiedName.orEmpty(),
            when {
                offline -> "Offline mode · Read-only demo"
                verifiedName != null -> "AD verified · Read-only demo"
                else -> "UI Preview"
            }, back, preview = select)
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(FfpSpace.xLarge),
        verticalArrangement = Arrangement.spacedBy(FfpSpace.large)) {
        FfpTopAppBar(profile.subtitle, "Back to Dashboard", back)
        FfpStatusIndicator(if (offline) "OFFLINE MODE · READ-ONLY DEMO" else "READ-ONLY PREVIEW", FfpPrimary)
        FfpDocumentCard(section.title) {
            Text(section.description)
            FfpDataGrid(emptyList(), emptyList(), "No records are loaded in preview.")
        }
    }
}
