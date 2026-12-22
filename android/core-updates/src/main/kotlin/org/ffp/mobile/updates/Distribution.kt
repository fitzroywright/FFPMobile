package org.ffp.mobile.updates

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request

@Suppress("DEPRECATION")
internal fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
internal fun PackageInfo.signer(): ByteArray {
    val values = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
    return requireNotNull(values?.singleOrNull()).toByteArray()
}

@Suppress("DEPRECATION")
internal val signingFlags get() = if (Build.VERSION.SDK_INT >= 28)
    PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

internal fun Context.updatePrefs() = getSharedPreferences("release-policy",Context.MODE_PRIVATE)

object UpdatePolicy {
    fun installed(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName,0).code()

    fun required(context: Context) = context.updatePrefs().getLong("floor",0) > installed(context)

    fun checkWrite(context: Context) {
        if (required(context)) throw IOException("Update required. Saved work is retained.")
    }
}

internal class Distribution(private val context: Context) {
    private val pm = context.packageManager
    private val pkg = context.packageName
    private val installed by lazy { pm.getPackageInfo(pkg,signingFlags) }
    private val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val url = BuildConfig.ORIGIN + "/" + pkg + if (debug) "/debug/" else "/stable/"
    private val prefs = context.updatePrefs()
    private val directory = File(context.cacheDir,"verified-updates")
    private val apk = File(directory,"release.apk")
    private val key by lazy {
        CertificateFactory.getInstance("X.509").generateCertificate(installed.signer().inputStream()).publicKey
    }

    private fun request(path: String) = Request.Builder().url(url+path)
        .header("Cache-Control","no-cache").header("Accept-Encoding","identity").build()

    fun cached(): Release? = prefs.getString("manifest",null)?.let {
        Policy.verify(it,key,pkg,prefs.getLong("highest",0))
    }

    fun check(): Release {
        val raw = client.newCall(request("latest.signed")).apply { timeout().timeout(15,TimeUnit.SECONDS) }
            .execute().use { response ->
                if (response.code!=200) throw IOException("Feed status " + response.code)
                val source = requireNotNull(response.body).source()
                require(!source.request(32769))
                source.readUtf8()
            }
        val release = Policy.verify(raw,key,pkg,prefs.getLong("highest",0))
        val old = cached()
        require(old == null || old.version != release.version || old == release)
        check(prefs.edit().putLong("highest",release.version).putString("manifest",raw)
            .putLong("checked",System.currentTimeMillis()).putLong("floor",release.minSupported).commit())
        if (release.version <= installed.code()) apk.delete()
        return release
    }

    fun download(release: Release, progress: (Int)->Unit) {
        check(release.eligible(installed.code(),Build.VERSION.SDK_INT))
        directory.mkdirs()
        val part = File(directory,"incoming.apk")
        try {
            client.newCall(request(release.fileName)).execute().use { response ->
                if (response.code!=200) throw IOException("Download status " + response.code)
                val body = requireNotNull(response.body)
                require(body.contentLength() == -1L || body.contentLength() == release.bytes)
                part.outputStream().use { Policy.copy(body.byteStream(),it,release,progress) }
            }
            verifyArchive(part,release)
            check(part.renameTo(apk))
        } finally { part.delete() }
    }

    fun ready(release: Release) = apk.isFile && apk.length()==release.bytes &&
        runCatching { verifyArchive(apk,release) }.isSuccess

    private fun verifyArchive(file: File, release: Release) {
        val actual = requireNotNull(pm.getPackageArchiveInfo(file.absolutePath,signingFlags))
        require(actual.packageName==pkg && actual.code()==release.version && actual.versionName==release.name)
        require(actual.signer().contentEquals(installed.signer()))
        val info = requireNotNull(actual.applicationInfo)
        require(info.minSdkVersion==release.minSdk && info.minSdkVersion<=Build.VERSION.SDK_INT)
        require((info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)==debug)
    }

    fun managed(): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isDeviceOwnerApp(pkg) || (dpm.isProfileOwnerApp(pkg) && dpm.isAffiliatedUser)
    }

    fun canInstall() = pm.canRequestPackageInstalls() || managed()

    fun install(release: Release) {
        require(canInstall() && cached()==release && release.version > UpdatePolicy.installed(context))
        verifyArchive(apk,release)
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(release.bytes)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(if (managed())
                PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED else PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk",0,release.bytes).use { out ->
                    apk.inputStream().use { Policy.copy(it,out,release) {} }
                    session.fsync(out)
                }
                val callback = Intent(context,InstallResult::class.java).setAction("$pkg.install.$id")
                val mutable = if (Build.VERSION.SDK_INT>=31) PendingIntent.FLAG_MUTABLE else 0
                val sender=PendingIntent.getBroadcast(context,id,callback,PendingIntent.FLAG_UPDATE_CURRENT or mutable)
                check(prefs.edit().putLong("target",release.version).putInt("session",id)
                    .putLong("started",System.currentTimeMillis()).remove("failure").commit())
                session.commit(sender.intentSender)
            }
        } catch(e:Exception) {
            runCatching { installer.abandonSession(id) }
            prefs.edit().remove("session").remove("target").apply()
            apk.delete()
            throw e
        }
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(10,TimeUnit.SECONDS).readTimeout(35,TimeUnit.SECONDS).callTimeout(15,TimeUnit.MINUTES).build()
    }
}

class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs=context.updatePrefs()
        val id=prefs.getInt("session",-1)
        if (id<0 || intent.action!="${context.packageName}.install.$id" ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)!=id) return
        val status=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE)
        Log.i("AppUpdates","Installation session result $status")
        if (status==PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val approval=intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (approval!=null) { confirmation.value=approval; return }
        }
        if (status!=PackageInstaller.STATUS_SUCCESS) {
            prefs.edit().remove("session").remove("target").putInt("failure",status).commit()
        }
        result.value++
    }
    companion object {
        internal val confirmation=MutableStateFlow<Intent?>(null)
        internal val result=MutableStateFlow(0)
    }
}
