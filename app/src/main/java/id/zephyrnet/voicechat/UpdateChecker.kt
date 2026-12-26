package id.zephyrnet.voicechat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object UpdateChecker {
    private const val REPO = "XeonXID/Zephyr-VoiceChat-Client"
    private const val API_URL =
        "https://api.github.com/repos/$REPO/releases/latest"

    private const val TAG = "UpdateChecker"

    data class ReleaseInfo(
        val version: String,
        val downloadUrl: String,
        val notes: String,
        val apkName: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun currentVersion(context: Context): String {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName ?: "0.0.0"
        } catch (_: Throwable) {
            "0.0.0"
        }
    }

    suspend fun checkLatest(currentVersion: String): ReleaseInfo? {
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(API_URL)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ZephyrVoiceChat")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "HTTP ${resp.code}")
                        return@withContext null
                    }

                    val body = resp.body?.string()
                        ?: return@withContext null
                    val json = JSONObject(body)

                    val tag = json.optString("tag_name")
                        .removePrefix("v")
                        .trim()

                    if (tag.isBlank()) return@withContext null

                    if (compareVersions(tag, currentVersion) <= 0) {
                        return@withContext null
                    }

                    val assets = json.optJSONArray("assets")
                    var url: String? = null
                    var name = "zephyr-voicechat-$tag.apk"

                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val n = a.optString("name")
                            if (n.endsWith(".apk", true)) {
                                url = a.optString("browser_download_url")
                                name = n
                                break
                            }
                        }
                    }

                    val dl = url ?: return@withContext null

                    ReleaseInfo(
                        version = tag,
                        downloadUrl = dl,
                        notes = json.optString("body"),
                        apkName = name
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Check failed", t)
                null
            }
        }
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".").mapNotNull { it.toIntOrNull() }
        val pb = b.split(".").mapNotNull { it.toIntOrNull() }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    suspend fun downloadApk(
        context: Context,
        info: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.getExternalFilesDir(null), "update")
                .apply { mkdirs() }
            val outFile = File(dir, info.apkName)
            if (outFile.exists()) outFile.delete()

            val req = Request.Builder()
                .url(info.downloadUrl)
                .header("User-Agent", "ZephyrVoiceChat")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Download HTTP ${resp.code}")
                    return@withContext null
                }

                val body = resp.body ?: return@withContext null
                val total = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n

                            if (total > 0) {
                                val pct = ((downloaded * 100) / total)
                                    .toInt()
                                    .coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) {
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            outFile
        } catch (t: Throwable) {
            Log.e(TAG, "Download failed", t)
            null
        }
    }

    fun canInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun installApk(context: Context, file: File): Boolean {
        if (!canInstall(context)) {
            openInstallPermission(context)
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    uri,
                    "application/vnd.android.package-archive"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Install failed", t)
            false
        }
    }
}