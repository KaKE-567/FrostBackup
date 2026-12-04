package io.github.project.vault.core.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@Serializable
data class GitHubAsset(
    val name: String,
    @SerialName("browser_download_url") val downloadUrl: String,
    val size: Long = 0L
)

@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String,
    val assets: List<GitHubAsset> = emptyList()
)

data class UpdateInfo(
    val hasUpdate: Boolean,
    val latestVersion: String,
    val currentVersion: String,
    val releaseTitle: String,
    val changelog: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?
)

object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val GITHUB_REPO = "KaKE-567/FrostBackup"
    private const val RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val PREF_FILE = "vault_updater_prefs"
    private const val PREF_KEY_ETAG = "releases_etag"
    private const val PREF_KEY_CACHED = "releases_cached_json"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkForUpdate(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val currentVersionName = packageInfo.versionName ?: "1.0.0"

            val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val cachedEtag = prefs.getString(PREF_KEY_ETAG, null)
            val cachedJson = prefs.getString(PREF_KEY_CACHED, null)

            val requestBuilder = Request.Builder()
                .url(RELEASES_API_URL)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "FrostBackup-App")
            // Conditional request: with an ETag the API returns 304 and does not count
            // against the unauthenticated 60-requests-per-hour budget.
            if (!cachedEtag.isNullOrBlank()) {
                requestBuilder.header("If-None-Match", cachedEtag)
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                val body = when {
                    response.code == 304 && !cachedJson.isNullOrBlank() -> cachedJson
                    response.isSuccessful -> {
                        val fresh = response.body?.string() ?: return@withContext null
                        prefs.edit()
                            .putString(PREF_KEY_ETAG, response.header("ETag"))
                            .putString(PREF_KEY_CACHED, fresh)
                            .apply()
                        fresh
                    }
                    response.code == 403 -> {
                        Log.w(TAG, "GitHub API rate limit hit; falling back to cached release if present")
                        cachedJson ?: return@withContext null
                    }
                    else -> {
                        Log.e(TAG, "Release lookup failed: HTTP ${response.code}")
                        return@withContext null
                    }
                }

                val release = json.decodeFromString<GitHubRelease>(body)
                val cleanLatestTag = release.tagName.removePrefix("v").trim()
                val cleanCurrentVersion = currentVersionName.removePrefix("v").trim()

                val isNewer = isVersionNewer(cleanLatestTag, cleanCurrentVersion)
                val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }

                UpdateInfo(
                    hasUpdate = isNewer,
                    latestVersion = release.tagName,
                    currentVersion = currentVersionName,
                    releaseTitle = release.name ?: "FrostBackup ${release.tagName}",
                    changelog = release.body.orEmpty(),
                    releaseUrl = release.htmlUrl,
                    apkDownloadUrl = apkAsset?.downloadUrl ?: release.htmlUrl
                )
            }
        } catch (e: Exception) {
            // Callers treat null as "no update available". That is a silent failure, so
            // the reason is at least recorded for logcat.
            Log.e(TAG, "Update check failed", e)
            null
        }
    }

    /**
     * Verifies a downloaded update before it is handed to the installer.
     *
     * Compares the archive's signing certificates against the ones on the currently
     * installed app. An APK signed by any other key -- including one signed with the
     * publicly committed debug keystore -- fails this check, so a forged release cannot
     * be installed over the real app. Fails closed on any error.
     */
    suspend fun verifyUpdateSignature(context: Context, apkFile: File): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!apkFile.exists() || !apkFile.canRead()) {
                Log.e(TAG, "Cannot verify update: file missing or unreadable")
                return@withContext false
            }

            val flags = signatureFlags()
            val archiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
            if (archiveInfo == null) {
                Log.e(TAG, "Cannot verify update: archive is not a valid APK")
                return@withContext false
            }
            if (archiveInfo.packageName != context.packageName) {
                Log.e(TAG, "Cannot verify update: package '${archiveInfo.packageName}' does not match '${context.packageName}'")
                return@withContext false
            }

            val archiveCerts = certificateDigests(archiveInfo)
            val installedCerts = certificateDigests(context.packageManager.getPackageInfo(context.packageName, flags))

            if (archiveCerts.isEmpty() || installedCerts.isEmpty()) {
                Log.e(TAG, "Cannot verify update: no signing certificates available")
                return@withContext false
            }

            val matches = archiveCerts == installedCerts
            if (!matches) {
                Log.e(TAG, "Refusing update: signing certificate does not match the installed app")
            }
            matches
        } catch (e: Exception) {
            Log.e(TAG, "Signature verification error", e)
            false
        }
    }

    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun certificateDigests(info: PackageInfo): Set<String> = try {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            when {
                signingInfo == null -> emptyArray()
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
                else -> signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: emptyArray()
        }
        signatures.filterNotNull()
            .map { sig ->
                MessageDigest.getInstance("SHA-256")
                    .digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }
            .toSet()
    } catch (e: Exception) {
        Log.e(TAG, "Could not read signing certificates", e)
        emptySet()
    }

    private fun isVersionNewer(latest: String, current: String): Boolean {
        val latestParts = latest.split(".").map { it.filter { char -> char.isDigit() }.toIntOrNull() ?: 0 }
        val currentParts = current.split(".").map { it.filter { char -> char.isDigit() }.toIntOrNull() ?: 0 }

        val maxLen = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }
}
