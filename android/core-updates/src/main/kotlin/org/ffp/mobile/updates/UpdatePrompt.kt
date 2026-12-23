package org.ffp.mobile.updates

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModelProvider
import androidx.activity.compose.LocalActivity
import androidx.activity.ComponentActivity
import kotlinx.coroutines.*

private enum class Step { Hidden, Checking, Offer, Download, Ready, Installing, Message }

internal class UpdateModel(app: Application) : AndroidViewModel(app) {
    private val distribution = Distribution(app)
    private val prefs=app.updatePrefs()
    private val installed=UpdatePolicy.installed(app)
    private var busy by mutableStateOf(false)
    private var dismissed=0L
    private var lastCheck=0L
    private var lastAttempt=0L
    private var waitingPermission=false
    private var release by mutableStateOf<Release?>(null)
    private var step by mutableStateOf(Step.Hidden)
    private var note by mutableStateOf("")
    private var percent by mutableIntStateOf(0)
    private val mandatory get() = UpdatePolicy.required(getApplication())
    private val appName=app.applicationInfo.loadLabel(app.packageManager).toString()
    private val current=app.packageManager.getPackageInfo(app.packageName,0).versionName.orEmpty()

    private fun message(text:String) { note=text; step=Step.Message }

    fun foreground(force:Boolean=false) {
        if (busy) return
        val now=System.currentTimeMillis()
        if (!force && !mandatory && now-lastCheck in 0 until CHECK_INTERVAL) return
        lastCheck=now
        val target=prefs.getLong("target",0)
        if (target>0 && installed>=target) {
            prefs.edit().remove("session").remove("target").remove("failure").apply()
            message("$appName $current is installed. You can continue working.")
            return
        }
        if(prefs.contains("failure")) {
            val status=prefs.getInt("failure",-1)
            prefs.edit().remove("failure").apply()
            message(when(status) {
                PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation cancelled. Your current version is unchanged."
                PackageInstaller.STATUS_FAILURE_STORAGE -> "Free some device storage and try again."
                PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked installation. Contact your device administrator."
                else -> "Android could not install this package. Check for updates to retry."
            })
            return
        }
        if (target>installed) {
            val id=prefs.getInt("session",-1)
            val installer=getApplication<Application>().packageManager.packageInstaller
            val active=installer.getSessionInfo(id)!=null
            if (active && now-prefs.getLong("started",0) in 0..300000) {
                step=Step.Installing
                return
            }
            if(active) runCatching { installer.abandonSession(id) }
            prefs.edit().remove("session").remove("target").apply()
            message("Installation was interrupted. Check for updates to retry.")
            return
        }
        if (waitingPermission) {
            waitingPermission=false
            if(distribution.canInstall()) install() else message("Installation permission was declined. You can retry from Settings.")
            return
        }
        if(!force && step!=Step.Hidden) return
        if(!force && !mandatory && now-lastAttempt in 0..59999) return
        lastAttempt=now
        busy=true
        if(force) step=Step.Checking
        viewModelScope.launch {
            try {
                val candidate=withContext(Dispatchers.IO) {
                    val cached=runCatching { distribution.cached() }.getOrNull()
                    if(!force && cached!=null && now-prefs.getLong("checked",0) in 0 until CHECK_INTERVAL) cached
                    else try { distribution.check() } catch(e:Exception) {
                        Log.w("AppUpdates","Feed check failed: "+e.javaClass.simpleName)
                        if(cached!=null && cached.version>installed) cached else throw e
                    }
                }
                release=candidate
                if(!candidate.eligible(installed,Build.VERSION.SDK_INT)) {
                    if (force || mandatory) message(if(candidate.version<=installed) "$appName $current is up to date."
                        else "This release needs a newer Android version. Contact your administrator.")
                    return@launch
                }
                if(!force && !mandatory && dismissed==candidate.version) return@launch
                step=if(withContext(Dispatchers.IO){distribution.ready(candidate)}) Step.Ready else Step.Offer
            } catch(e:Exception) {
                if(force || mandatory) message("Could not verify the release feed. Check your connection and retry.")
            } finally { busy=false }
        }
    }

    private fun download() {
        val r=release ?: return
        if(busy) return
        busy=true
        step=Step.Download
        percent=0
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { distribution.download(r) { percent=it } }
                step=Step.Ready
            } catch(e:Exception) {
                Log.w("AppUpdates","Download or verification failed: "+e.javaClass.simpleName)
                message("The download could not be verified. No changes were made. Check your connection and free space.")
            } finally { busy=false }
        }
    }

    private fun install() {
        val r=release ?: return
        if(busy) return
        busy=true
        step=Step.Installing
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { distribution.install(r) } }
            catch(e:Exception) {
                Log.w("AppUpdates","Installation failed: "+e.javaClass.simpleName)
                message("The installer could not start. Check for updates to retry.")
            } finally {
                busy=false
                if(prefs.contains("failure")) foreground()
            }
        }
    }

    @Composable
    fun Render() {
        val context=LocalContext.current
        val owner=LocalLifecycleOwner.current
        LaunchedEffect(owner) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch { foreground(); awaitCancellation() }
                launch { InstallResult.result.collect { foreground(force=true) } }
                launch { InstallResult.confirmation.collect { approval ->
                    if(approval!=null && InstallResult.confirmation.compareAndSet(approval,null)) {
                        try { context.startActivity(approval) }
                        catch(_:Exception) { message("Android could not show installation confirmation.") }
                    }
                } }
            }
        }
        if(step==Step.Hidden) return
        val r=release
        val blue=Color(0xff154ce0)
        val navy=Color(0xff10264d)
        fun close() {
            if (busy && step!=Step.Download) return
            dismissed=r?.version ?: 0
            step=Step.Hidden
        }
        AlertDialog(
            onDismissRequest={ close() },containerColor=Color.White,shape=RoundedCornerShape(24.dp),
            title={ Text(when(step) {
                Step.Checking -> "Checking for updates"
                Step.Download -> "Downloading update"
                Step.Installing -> "Installing update"
                Step.Message -> "Application update"
                else -> if (mandatory) "Update required" else "Update available"
            },color=navy,fontWeight=FontWeight.Bold) },
            text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(step==Step.Message) Text(note,color=navy)
                    else if(step==Step.Checking) LinearProgressIndicator(Modifier.fillMaxWidth(),color=blue)
                    else {
                        Text("$appName  ·  $current → "+(r?.name ?: "new version"),color=blue,fontWeight=FontWeight.SemiBold)
                        if(r!=null) Text(r.notes,color=navy)
                        when(step) {
                            Step.Download -> {
                                LinearProgressIndicator(progress={percent/100f},modifier=Modifier.fillMaxWidth(),color=blue)
                                Text(if(percent==100) "Verifying package…" else "$percent% downloaded",color=navy)
                            }
                            Step.Ready -> Text("Verified. Save any open edits before installing. Reopen the app after installation.",color=navy)
                            Step.Installing -> Text("Follow any Android prompts. Reopen the app to confirm installation.",color=navy)
                            else -> Unit
                        }
                    }
                    if (mandatory) Text("Submissions are paused. Local drafts and queued work are preserved.",color=navy)
                }
            },
            confirmButton={
                if(!busy && step in listOf(Step.Offer,Step.Ready,Step.Message)) {
                    Button(colors=ButtonDefaults.buttonColors(containerColor=blue),onClick={
                        when(step) {
                            Step.Offer -> download()
                            Step.Ready -> if(distribution.canInstall()) install() else {
                                try {
                                    waitingPermission=true
                                    context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:"+context.packageName)))
                                } catch(_:Exception) {
                                    waitingPermission=false
                                    message("Your device administrator must enable app installation.")
                                }
                            }
                            else -> foreground(true)
                        }
                    }) { Text(when(step) {
                        Step.Offer -> "Download"
                        Step.Ready -> "Install"
                        else -> "Check again"
                    }) }
                }
            },
            dismissButton={ if(!busy || step==Step.Download) TextButton(onClick={close()}) {
                Text(if(step==Step.Download) "Continue working" else if (mandatory) "Continue locally" else if(step==Step.Message) "Close" else "Later")
            } }
        )
    }
}

@Composable
private fun updates(): UpdateModel {
    val activity = LocalActivity.current as ComponentActivity
    return remember(activity) {
        ViewModelProvider(activity,ViewModelProvider.AndroidViewModelFactory.getInstance(activity.application))[UpdateModel::class.java]
    }
}

@Composable
fun UpdatePrompt() { updates().Render() }

@Composable
fun CheckForUpdates(closeSettings:()->Unit) {
    val model=updates()
    TextButton(onClick={closeSettings();model.foreground(true)}) { Text("Check for updates") }
}
