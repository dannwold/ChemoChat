package com.dannwold.chemochat

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * Inviting someone who does not have ChemoChat yet.
 *
 * Two routes, both honest about their needs:
 * 1. Download QR / share link: points at the current signed APK
 *    in the public app-releases repo (URL taken from the live
 *    update manifest, never guessed). Needs internet once on the
 *    receiving phone; they may have to allow "install unknown
 *    apps" for their browser.
 * 2. Send the APK file itself through the Android share sheet
 *    (Nearby Share / Quick Share, Bluetooth, …): copies this
 *    phone's own installed APK — the exact version running here,
 *    same signer — into cache and shares it. Works fully
 *    offline; receiver allows installs from the receiving app.
 *
 * A ChemoDPC-style hotspot server was considered and rejected
 * for now: share-sheet transfer already moves the APK phone to
 * phone with zero infrastructure, and hotspot hosting on
 * Samsung proved flaky in the field (ChemoDPC 0.3.x). After
 * install, pairing is the normal Host QR scan, which pins the
 * inviter's identity key.
 */
object Invite {

    fun shareInviteText(context: Context, apkUrl: String?, displayName: String) {
        val text = buildString {
            append("$displayName invited you to ChemoChat — ")
            append("offline, encrypted Bluetooth chat, no account, no server.\n\n")
            if (apkUrl != null) {
                append("1. Install ChemoChat: $apkUrl\n")
            } else {
                append("1. Install the ChemoChat APK they send you.\n")
            }
            append("2. Allow installs from your browser/files app if Android asks.\n")
            append("3. Open ChemoChat, tap Join, and scan their QR code in person.")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "ChemoChat invite")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Send ChemoChat invite"))
        }
    }

    /**
     * Share this phone's installed APK via the system share
     * sheet. Returns false (with log) if the APK cannot be
     * copied/shared; caller shows the download-QR route instead.
     * Blocking file copy (~13 MB) — call off the main thread,
     * then launch the returned intent on the main thread.
     */
    fun apkShareIntent(context: Context): Intent? = runCatching {
        val source = File(context.applicationInfo.sourceDir)
        if (!source.isFile) return null
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val copy = File(dir, "ChemoChat.apk")
        source.inputStream().use { input ->
            copy.outputStream().use { input.copyTo(it) }
        }
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", copy
        )
        Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(
                Intent.EXTRA_TEXT,
                "ChemoChat APK — install it, allow installs from " +
                    "the receiving app if asked, then open " +
                    "ChemoChat and scan my QR code to pair."
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }.onFailure {
        DebugLog.log("APK share failed: ${it.message}")
    }.getOrNull()
}
