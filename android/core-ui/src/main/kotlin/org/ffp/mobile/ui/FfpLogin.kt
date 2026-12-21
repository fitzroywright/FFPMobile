package org.ffp.mobile.ui

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val Ink = Color(0xFF07143E)
private val Muted = Color(0xFF536078)
private val FieldShape = RoundedCornerShape(12.dp)

internal data class LoginBrand(
    val title: String,
    val illustration: Int,
    val illustrationDescription: String,
    val organization: String,
    val accent: Color,
    val version: String,
)

internal enum class LoginConnection(val label: String, val dot: Color) {
    Checking("Checking connection…", Muted),
    Online("Online", Color(0xFF19BA49)),
    Offline("Offline", Color(0xFFD26410)),
    Local("Local network", Muted),
}

// This dot reports device connectivity only. It does not imply a valid AD session.
@Composable
private fun deviceConnection(connected: Boolean): LoginConnection {
    val context = LocalContext.current
    val status by produceState(LoginConnection.Checking, connected, context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        while (true) {
            val network = manager.activeNetwork
            val capabilities = manager.getNetworkCapabilities(network)
            value = when {
                network == null -> LoginConnection.Offline
                capabilities == null -> LoginConnection.Checking
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> LoginConnection.Online
                else -> LoginConnection.Local
            }
            delay(5_000)
        }
    }
    return status
}

@Composable
internal fun FfpLoginScaffold(
    profile: MobileProfile,
    online: Boolean,
    configured: Boolean,
    auth: LoginState,
    onSignIn: (String, String) -> Unit,
    openSettings: () -> Unit,
    openPreview: () -> Unit,
    onForgotPassword: () -> Unit,
    modeToggle: (() -> Unit)?,
    mockHint: String?,
    enrollTablet: (() -> Unit)?,
    directoryDemo: Boolean = false,
    switchDirectoryDemo: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }
    val brand = LoginBrand(
        stringResource(R.string.login_title).ifBlank { profile.subtitle },
        R.drawable.login_art, stringResource(R.string.login_art_description),
        stringResource(R.string.login_organization), colorResource(R.color.login_accent), version,
    )
    var expanded by remember { mutableStateOf(false) }
    val serviceInfo = auth.deviceStatus?.takeIf { it.endsWith(" · Sign in required") }
    key(directoryDemo, mockHint, configured) {
        LoginScreen(brand, deviceConnection(online), configured,
            if (serviceInfo == null) auth else auth.copy(deviceStatus = null),
            onSignIn, mockHint) {
            Box {
                IconButton({ expanded = true }, enabled = !auth.loading) {
                    Icon(painterResource(R.drawable.login_more), "Sign-in options", tint = Muted)
                }
                DropdownMenu(expanded, { expanded = false }, containerColor = Color.White) {
                    @Composable
                    fun option(label: String, action: () -> Unit) {
                        DropdownMenuItem(text = { Text(label, color = Ink) }, onClick = {
                            expanded = false
                            action()
                        })
                    }
                    if (directoryDemo) Text("Read-only demo. Sign in online first to enable offline access.",
                        Modifier.widthIn(max = 260.dp).padding(16.dp), color = Muted)
                    serviceInfo?.let { Text(it, Modifier.padding(16.dp), color = Muted) }
                    option("Forgot password?", onForgotPassword)
                    if (modeToggle != null) option(if (mockHint != null) "Use Active Directory" else "Use Mock sign-in", modeToggle)
                    if (switchDirectoryDemo != null) option(if (directoryDemo) "Other sign-in options" else "Use AD read-only demo", switchDirectoryDemo)
                    if (enrollTablet != null && configured) option("Register or Check Tablet", enrollTablet)
                    if (!directoryDemo) option("Device Settings", openSettings)
                    if (modeToggle != null) option("Open UI Preview", openPreview)
                }
            }
        }
    }
}

@Composable
internal fun LoginScreen(
    brand: LoginBrand,
    connection: LoginConnection,
    configured: Boolean,
    auth: LoginState,
    onSignIn: (String, String) -> Unit,
    mockHint: String? = null,
    options: @Composable () -> Unit = {},
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var visible by remember(auth.loading) { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var showError by remember { mutableStateOf(true) }
    val enabled = configured && !auth.loading
    val focus = LocalFocusManager.current
    fun submit() {
        if (!enabled) return
        attempted = true
        if (username.isBlank() || password.isBlank()) return
        focus.clearFocus()
        attempted = false
        visible = false
        showError = true
        onSignIn(username.trim(), password)
        password = ""
    }

    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.White).imePadding()) {
        val small = maxHeight < 640.dp
        val titleSize = when {
            maxWidth < 350.dp || small -> 30
            maxWidth >= 600.dp -> 42
            else -> 36
        }
        // Reserve room for the form and footer before fitting the 3:2 artwork.
        val artworkWidth = minOf(480.dp, maxWidth - 8.dp)
        val formHeight = when {
            small -> 378.dp
            maxWidth >= 600.dp -> 464.dp
            else -> 442.dp
        } + if (mockHint == null) 0.dp else 34.dp
        val artworkHeight = (maxHeight - formHeight).coerceAtLeast(96.dp)
            .coerceAtMost(artworkWidth * (2f / 3f))
        val gap = if (small) 10.dp else 16.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = if (maxWidth < 360.dp) 20.dp else 26.dp, vertical = gap),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (!keyboard) {
                    Text(brand.title, Modifier.semantics { heading() }, color = Ink,
                        fontSize = titleSize.sp, lineHeight = (titleSize + 1).sp,
                        fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.9).sp,
                        textAlign = TextAlign.Center)
                    Spacer(Modifier.height(gap))
                    Image(painterResource(brand.illustration), brand.illustrationDescription,
                        Modifier.requiredWidth(artworkWidth).height(artworkHeight).testTag("login-art"))
                    Spacer(Modifier.height(gap))
                }
                mockHint?.let {
                    Text(it, Modifier.padding(bottom = 8.dp), color = Muted, fontSize = 14.sp)
                }
                val colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = Color(0xFF858C9D), focusedBorderColor = brand.accent,
                    cursorColor = brand.accent, focusedTextColor = Ink, unfocusedTextColor = Ink,
                )
                OutlinedTextField(username, { username = it.take(256); showError = false },
                    Modifier.fillMaxWidth().testTag("username").semantics { contentDescription = "Username" },
                    enabled = enabled, singleLine = true, colors = colors, shape = FieldShape,
                    placeholder = { Text("Username", color = Ink) },
                    leadingIcon = { Icon(painterResource(R.drawable.login_user), null, tint = Ink) },
                    isError = attempted && username.isBlank(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(password, { password = it.take(1024); showError = false },
                    Modifier.fillMaxWidth().testTag("password").semantics { contentDescription = "Password" },
                    enabled = enabled, singleLine = true, colors = colors, shape = FieldShape,
                    placeholder = { Text("Password", color = Ink) },
                    leadingIcon = { Icon(painterResource(R.drawable.login_lock), null, tint = Ink) },
                    trailingIcon = {
                        IconButton({ visible = !visible }, enabled = enabled) {
                            Icon(painterResource(if (visible) R.drawable.login_hidden else R.drawable.login_eye),
                                if (visible) "Hide password" else "Show password", tint = Ink)
                        }
                    },
                    isError = attempted && password.isBlank(),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }))
                Spacer(Modifier.height(if (small) 14.dp else 22.dp))
                Button(::submit, Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("sign-in"),
                    shape = FieldShape, enabled = enabled,
                    colors = ButtonDefaults.buttonColors(containerColor = brand.accent, contentColor = Color.White)) {
                    if (auth.loading) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Ink)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(if (auth.loading) "Signing in…" else "Sign In",
                        fontWeight = FontWeight.Bold, fontSize = 20.sp)
                }
                val error = when {
                    !configured -> "Configure the private API in Device Settings."
                    attempted && username.isBlank() -> "Enter your username."
                    attempted && password.isBlank() -> "Enter your password."
                    showError -> auth.error
                    else -> null
                }
                error?.let {
                    Text(it, Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = Color(0xFFAA2317), textAlign = TextAlign.Center)
                }
                auth.deviceStatus?.let { status ->
                    SelectionContainer { Text(status, Modifier.padding(top = 10.dp), color = Ink) }
                }
                Spacer(Modifier.height(gap))
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(12.dp).background(connection.dot, CircleShape))
                    Text(connection.label, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
                Spacer(Modifier.height(gap))
                Text(brand.organization, color = Ink, fontSize = 17.sp, textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp)
                if (brand.version.isNotBlank()) Text("v${brand.version}", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
            }
        }
        if (!keyboard) Box(Modifier.align(Alignment.TopEnd)) { options() }
    }
}
