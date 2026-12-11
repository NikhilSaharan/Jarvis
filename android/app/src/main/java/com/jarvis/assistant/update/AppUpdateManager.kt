package com.jarvis.assistant.update

import android.app.Activity
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.jarvis.assistant.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object AppUpdateManager {

    private const val TAG = "AppUpdateManager"
    private const val VERSION_CHECK_URL = "https://raw.githubusercontent.com/NikhilSaharan/Jarvis/main/version.json"
    private const val ALLOWED_APK_URL_PREFIX = "https://github.com/NikhilSaharan/Jarvis/releases/download/"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val updateScope = CoroutineScope(Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Checks for updates from GitHub repository.
     * Can be invoked automatically on app launch, or manually via "Check for Updates" button.
     */
    fun checkForUpdates(activity: Activity, isManual: Boolean = false) {
        updateScope.launch {
            try {
                val request = Request.Builder()
                    .url(VERSION_CHECK_URL)
                    .header("Cache-Control", "no-cache")
                    .build()

                val response = httpClient.newCall(request).execute()
                val body = response.body?.string()

                if (!response.isSuccessful || body.isNullOrBlank()) {
                    if (isManual) {
                        mainHandler.post {
                            Toast.makeText(activity, "Server se update info nahi mil saki.", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@launch
                }

                val json = JSONObject(body)
                val remoteVersionCode = json.optInt("versionCode", 0)
                val remoteVersionName = json.optString("versionName", "")
                val apkUrl = json.optString("apkUrl", "").trim()
                val expectedSha256 = json.optString("sha256", "").trim().lowercase()
                val changelog = json.optString("changelog", "Bug fixes and performance improvements.")

                val currentVersionCode = BuildConfig.VERSION_CODE

                if (remoteVersionCode > currentVersionCode && isAllowedApkUrl(apkUrl)) {
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            showUpdatePromptDialog(activity, remoteVersionName, changelog, apkUrl, expectedSha256)
                        }
                    }
                } else if (isManual) {
                    mainHandler.post {
                        Toast.makeText(
                            activity,
                            "Sir, J.A.R.V.I.S. pehle se latest version (v${BuildConfig.VERSION_NAME}) par hai!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed: ${e.message}")
                if (isManual) {
                    mainHandler.post {
                        Toast.makeText(activity, "Update check me error: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun isAllowedApkUrl(url: String): Boolean {
        return url.startsWith(ALLOWED_APK_URL_PREFIX) && url.endsWith(".apk")
    }

    private fun showUpdatePromptDialog(
        activity: Activity,
        versionName: String,
        changelog: String,
        apkUrl: String,
        expectedSha256: String
    ) {
        AlertDialog.Builder(activity)
            .setTitle("⚡ Naya Update Available (v$versionName)")
            .setMessage("Sir, J.A.R.V.I.S. ka naya version release ho chuka hai!\n\nNaye Features:\n$changelog\n\nKya aap abhi update karna chahte hain?")
            .setPositiveButton("Update Now") { _, _ ->
                checkPermissionAndDownload(activity, apkUrl, expectedSha256)
            }
            .setNegativeButton("Baad Me", null)
            .show()
    }

    private fun checkPermissionAndDownload(activity: Activity, apkUrl: String, expectedSha256: String) {
        if (!isAllowedApkUrl(apkUrl)) {
            Toast.makeText(activity, "Untrusted update URL blocked.", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(
                    activity,
                    "Pehle 'Install Unknown Apps' permission allow karein, phir dobara Update tap karein.",
                    Toast.LENGTH_LONG
                ).show()
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(settingsIntent)
                return
            }
        }

        downloadAndInstallApk(activity, apkUrl, expectedSha256)
    }

    private fun downloadAndInstallApk(activity: Activity, apkUrl: String, expectedSha256: String) {
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("Downloading Update...")
            .setMessage("Downloading J.A.R.V.I.S. update file...\n0%")
            .setCancelable(false)
            .create()

        progressDialog.show()

        updateScope.launch {
            var downloadSuccess = false
            val destDir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: activity.cacheDir
            val apkFile = File(destDir, "jarvis_update.apk")

            try {
                if (apkFile.exists()) {
                    apkFile.delete()
                }

                val request = Request.Builder().url(apkUrl).build()
                val response = httpClient.newCall(request).execute()

                if (!response.isSuccessful) {
                    throw Exception("HTTP ${response.code}")
                }

                val responseBody = response.body ?: throw Exception("Empty response body")
                val totalBytes = responseBody.contentLength()
                var downloadedBytes = 0L

                responseBody.byteStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        var lastProgress = 0

                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead

                            if (totalBytes > 0) {
                                val progress = ((downloadedBytes * 100) / totalBytes).toInt()
                                if (progress != lastProgress) {
                                    lastProgress = progress
                                    mainHandler.post {
                                        if (progressDialog.isShowing) {
                                            progressDialog.setMessage("Downloading J.A.R.V.I.S. update file...\n$progress%")
                                        }
                                    }
                                }
                            }
                        }
                        output.flush()
                    }
                }

                downloadSuccess = apkFile.exists() && apkFile.length() > 0
            } catch (e: Exception) {
                Log.e(TAG, "Download error: ${e.message}", e)
                mainHandler.post {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    Toast.makeText(activity, "Download fail ho gaya: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            }

            mainHandler.post {
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (downloadSuccess) {
                    val verifyErr = verifyDownloadedApk(activity, apkFile, expectedSha256)
                    if (verifyErr != null) {
                        try { apkFile.delete() } catch (_: Exception) {}
                        Toast.makeText(activity, verifyErr, Toast.LENGTH_LONG).show()
                    } else {
                        launchPackageInstaller(activity, apkFile)
                    }
                }
            }
        }
    }

    private fun verifyDownloadedApk(context: Context, apkFile: File, expectedSha256: String): String? {
        if (expectedSha256.isNotBlank()) {
            val actualHash = computeSha256(apkFile)
            if (!actualHash.equals(expectedSha256, ignoreCase = true)) {
                Log.e(TAG, "APK SHA-256 mismatch: expected=$expectedSha256 actual=$actualHash")
                return "Update verify fail (SHA-256 mismatch)."
            }
        }
        if (!verifyApkSignatureMatchesInstalled(context, apkFile)) {
            Log.e(TAG, "APK signing certificate does not match installed app.")
            return "Update verify fail (signing certificate mismatch)."
        }
        return null
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkSignatureMatchesInstalled(context: Context, apkFile: File): Boolean {
        return try {
            val pm = context.packageManager
            val installedCerts = getCertDigests(pm, context.packageName, null)
            val archiveCerts = getCertDigests(pm, null, apkFile.absolutePath)
            installedCerts.isNotEmpty() && archiveCerts.isNotEmpty() && installedCerts == archiveCerts
        } catch (e: Exception) {
            Log.w(TAG, "Signature check error: ${e.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun getCertDigests(pm: PackageManager, pkgName: String?, apkPath: String?): Set<String> {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val pkgInfo: PackageInfo? = when {
            pkgName != null -> pm.getPackageInfo(pkgName, flags)
            apkPath != null -> pm.getPackageArchiveInfo(apkPath, flags)
            else -> null
        }
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo?.signingInfo?.apkContentsSigners
        } else {
            pkgInfo?.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun launchPackageInstaller(activity: Activity, apkFile: File) {
        try {
            val contentUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch installer: ${e.message}", e)
            Toast.makeText(activity, "Installer open karne me error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
