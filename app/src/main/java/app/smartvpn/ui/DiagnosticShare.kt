package app.smartvpn.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.smartvpn.vpn.DiagnosticLog
import app.smartvpn.vpn.VpnState
import app.smartvpn.vpn.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builds the diagnostic text file from the persistent [DiagnosticLog] and hands it to the Android share sheet,
 * or saves it where the user chooses. The file is a copy in the cache folder (no storage permission needed) and is
 * shared through a FileProvider, so other apps get read access to that one file only. Old copies are removed.
 */
object DiagnosticShare {
    private const val FOLDER = "diagnostics"
    private const val KEEP_FILES = 2
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun fileName(now: Date = Date()): String =
        "ETERNAL_Diagnostics_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(now) + ".txt"

    /** Writes the export file. Returns null when there is nothing logged yet; throws [IOException] if it cannot be written. */
    suspend fun build(context: Context): File? = withContext(Dispatchers.IO) {
        DiagnosticLog.flush()
        if (DiagnosticLog.sizeBytes() == 0L) return@withContext null
        val dir = File(context.cacheDir, FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create the export folder")
        cleanOld(dir)
        val file = File(dir, fileName())
        file.outputStream().buffered().use { out ->
            out.write(header(context).toByteArray(Charsets.UTF_8))
            DiagnosticLog.copyTo(out)
        }
        file
    }

    /** Copies the same content to a location picked with the system file dialog. False when there is nothing to save. */
    suspend fun saveTo(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        DiagnosticLog.flush()
        if (DiagnosticLog.sizeBytes() == 0L) return@withContext false
        val stream = context.contentResolver.openOutputStream(uri, "w") ?: return@withContext false
        stream.buffered().use { out ->
            out.write(header(context).toByteArray(Charsets.UTF_8))
            DiagnosticLog.copyTo(out)
        }
        true
    }

    /** Opens the system share sheet for [file]. Does not touch the VPN. */
    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".diagnostics", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ETERNAL diagnostic log")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Share diagnostic logs").apply {
            clipData = send.clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (findActivity(context) == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        (findActivity(context) ?: context).startActivity(chooser)
    }

    private fun findActivity(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    private fun cleanOld(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { index, f ->
                if (index >= KEEP_FILES || now - f.lastModified() > MAX_AGE_MS) f.delete()
            }
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun header(context: Context): String {
        val info = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: Exception) {
            null
        }
        val code = if (info == null) 0L else versionCodeOf(info)
        val zone = TimeZone.getDefault()
        val now = Date()
        val offset = SimpleDateFormat("XXX", Locale.US).apply { timeZone = zone }.format(now)
        val exported = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        return buildString {
            append("ETERNAL diagnostic log\n")
            append("Exported: $exported (UTC$offset)\n")
            append("App version: ${info?.versionName ?: "unknown"} ($code)\n")
            append("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL}\n")
            append("ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}\n")
            append("VPN state at export: ${VpnStatus.describe(VpnStatus.state.value)}\n")
            append("\n")
            append("Each line: wall clock | mono = milliseconds since the phone started (not affected by clock changes) | ")
            append("session = milliseconds since the connection was requested (\"-\" before the first one) | event.\n")
            append("To time a reconnect, subtract the session value of the line where the network came back from the later lines.\n")
            append("Passwords, private keys, tokens and credentials inside links are removed. Server addresses and ports are kept.\n")
            append("The newest events up to about 4 MB are kept on the phone across reconnects and app restarts.\n")
            append("\n")
        }
    }
}
