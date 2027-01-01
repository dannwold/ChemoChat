package com.dannwold.chemochat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * In-app self-update via the public releases-only repo
 * dannwold/app-releases (source stays private). Manifest
 * chemochat.json, SHA-256 verified before the installer launches,
 * same-signer update-in-place. No token in the app. Quiet on
 * failure; manual check reports honestly.
 */
const val UPDATE_MANIFEST_URL =
    "https://raw.githubusercontent.com/dannwold/app-releases/main/chemochat.json"

data class UpdateManifest(
    val versionCode: Long, val versionName: String,
    val apkUrl: String, val sha256: String, val notes: String
)

object UpdateLogic {
    fun isNewer(m: UpdateManifest, installed: Long): Boolean = m.versionCode > installed

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        val expected = expectedHex.trim().lowercase()
        if (expected.length != 64 || !file.isFile) return false
        return MessageDigest.isEqual(
            sha256Hex(file).toByteArray(Charsets.US_ASCII),
            expected.toByteArray(Charsets.US_ASCII)
        )
    }

    fun parseManifest(json: String): UpdateManifest? = runCatching {
        val o = JSONObject(json)
        if (o.optString("app") != "chemochat") return null
        val vc = o.optLong("versionCode", -1)
        if (vc <= 0) return null
        val vn = o.optString("versionName").trim().ifEmpty { return null }
        val url = o.optString("apkUrl").trim()
        if (!url.startsWith("https://")) return null
        val sha = o.optString("sha256").trim().lowercase()
        if (sha.length != 64 || sha.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        UpdateManifest(vc, vn, url, sha, o.optString("notes").trim())
    }.getOrNull()
}

object Updater {
    fun installedVersionCode(context: Context): Long = runCatching {
        PackageInfoCompat.getLongVersionCode(
            context.packageManager.getPackageInfo(context.packageName, 0))
    }.getOrDefault(0L)

    /** Blocking; call off the main thread. */
    fun fetchManifest(): UpdateManifest? = runCatching {
        val conn = URL(UPDATE_MANIFEST_URL).openConnection() as HttpsURLConnection
        conn.connectTimeout = 10000; conn.readTimeout = 10000
        conn.setRequestProperty("User-Agent", "ChemoChat")
        if (conn.responseCode != 200) return null
        val text = conn.inputStream.use { it.readBytes().decodeToString() }
        UpdateLogic.parseManifest(text)
    }.onFailure { DebugLog.log("update check failed: ${it.message}") }.getOrNull()

    /** Blocking download + verify. Returns verified file or null. */
    fun downloadVerified(context: Context, m: UpdateManifest): File? = runCatching {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "ChemoChat-${m.versionName}.apk")
        val conn = URL(m.apkUrl).openConnection() as HttpsURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 60000
        conn.setRequestProperty("User-Agent", "ChemoChat")
        if (conn.responseCode != 200) return null
        conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
        if (!UpdateLogic.verifySha256(out, m.sha256)) {
            DebugLog.log("update SHA-256 mismatch — refusing install")
            out.delete(); return null
        }
        out
    }.onFailure { DebugLog.log("update download failed: ${it.message}") }.getOrNull()

    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        runCatching {
            context.startActivity(Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun launchInstaller(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
