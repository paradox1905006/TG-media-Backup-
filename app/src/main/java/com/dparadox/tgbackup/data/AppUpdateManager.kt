package com.dparadox.tgbackup.data

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * AppUpdateManager — checks the project's GitHub Releases for a newer
 * version and downloads the release APK for in-app updating.
 *
 * The check hits the public GitHub API endpoint for the latest
 * (non-draft, non-prerelease) release:
 *   GET https://api.github.com/repos/paradox1905006/TG-media-Backup-/releases/latest
 * (note the trailing hyphen — that is the real repository name).
 *
 * No token is used: the endpoint is public and the unauthenticated rate
 * limit (60 requests/hour per IP) is far above the app's throttled
 * once-per-12-hours auto check plus manual checks.
 *
 * Nothing is ever installed silently: the APK is downloaded to the app
 * cache and handed to the Android package installer, where the user
 * confirms. Android itself rejects an update signed with a different
 * key, so a tampered or wrongly-signed APK cannot replace the app.
 */
class AppUpdateManager {

    /** One published GitHub release, reduced to what the updater needs. */
    data class UpdateInfo(
        /** Clean version, e.g. "3.2.7" (tag prefix stripped). */
        val version: String,
        /** Release title from GitHub, may be blank. */
        val name: String,
        /** Release notes (Markdown), may be blank. */
        val notes: String,
        /** Release page on GitHub. */
        val htmlUrl: String,
        /** Direct download URL of the chosen .apk asset, or null if none. */
        val apkUrl: String?,
        /** File name of the chosen .apk asset, or null if none. */
        val apkName: String?,
        /** Size of the chosen .apk asset in bytes, or -1 if unknown. */
        val apkSize: Long
    )

    /** A check/download failure with a message safe to show the user. */
    class UpdateException(message: String) : Exception(message)

    companion object {
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/paradox1905006/TG-media-Backup-/releases/latest"
        const val RELEASES_PAGE_URL =
            "https://github.com/paradox1905006/TG-media-Backup-/releases"

        /**
         * Compares two version strings numerically part by part, so
         * "3.2.10" > "3.2.9". A leading v/V and any suffix after the
         * numeric parts ("3.2.7-beta") are ignored. Returns a negative
         * number if [a] is older, 0 if equal, positive if [a] is newer.
         */
        fun compareVersions(a: String, b: String): Int {
            val pa = numericParts(a)
            val pb = numericParts(b)
            val count = maxOf(pa.size, pb.size)
            for (i in 0 until count) {
                val x = pa.getOrElse(i) { 0 }
                val y = pb.getOrElse(i) { 0 }
                if (x != y) return x.compareTo(y)
            }
            return 0
        }

        /** "v3.2.7" -> [3, 2, 7]; stops at the first non-numeric part. */
        fun numericParts(version: String): List<Int> {
            val cleaned = version.trim().removePrefix("v").removePrefix("V")
            val parts = mutableListOf<Int>()
            for (piece in cleaned.split(".")) {
                val digits = piece.takeWhile { it.isDigit() }
                if (digits.isEmpty()) break
                parts.add(digits.toIntOrNull() ?: break)
                // A suffix like "7-beta" ends the numeric run.
                if (digits.length != piece.length) break
            }
            return parts
        }

        /** Clean display version from a release tag: "v3.2.7" -> "3.2.7". */
        fun cleanVersion(tag: String): String =
            numericParts(tag).joinToString(".").ifBlank { tag.trim() }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** The in-flight download call, so the UI can cancel it. */
    @Volatile
    private var downloadCall: Call? = null

    /**
     * Fetches the latest release. Blocking — call from an IO dispatcher.
     * Throws [UpdateException] with a user-readable message on any
     * failure (offline, rate-limited, malformed response).
     */
    fun fetchLatestRelease(): UpdateInfo {
        val request = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TG-Media-Backup-Android")
            .get()
            .build()

        val bodyText: String
        try {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 403 || response.code == 429 -> throw UpdateException(
                        "GitHub rate limit reached. Please try again later."
                    )
                    response.code == 404 -> throw UpdateException(
                        "No published release found on GitHub yet."
                    )
                    !response.isSuccessful -> throw UpdateException(
                        "Update check failed (GitHub returned ${response.code})."
                    )
                    else -> bodyText = response.body?.string()
                        ?: throw UpdateException("Empty response from GitHub.")
                }
            }
        } catch (e: UpdateException) {
            throw e
        } catch (e: IOException) {
            throw UpdateException("Could not reach GitHub. Check your internet connection.")
        }

        val json = try {
            JSONObject(bodyText)
        } catch (e: Exception) {
            throw UpdateException("Unexpected response from GitHub.")
        }

        val tag = json.optString("tag_name").trim()
        if (tag.isEmpty() || numericParts(tag).isEmpty()) {
            throw UpdateException("Latest GitHub release has no usable version tag.")
        }

        // Pick the APK asset: prefer a release APK over a debug one.
        val assets = json.optJSONArray("assets")
        var bestName: String? = null
        var bestUrl: String? = null
        var bestSize = -1L
        var bestScore = -1
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (!name.lowercase().endsWith(".apk")) continue
                val url = asset.optString("browser_download_url")
                if (url.isBlank()) continue
                val lower = name.lowercase()
                var score = 0
                if ("release" in lower) score += 2
                if ("debug" in lower) score -= 2
                if ("unsigned" in lower) score -= 1
                if (score > bestScore) {
                    bestScore = score
                    bestName = name
                    bestUrl = url
                    bestSize = asset.optLong("size", -1L)
                }
            }
        }

        return UpdateInfo(
            version = cleanVersion(tag),
            name = json.optString("name").trim(),
            notes = json.optString("body").trim(),
            htmlUrl = json.optString("html_url").trim().ifBlank { RELEASES_PAGE_URL },
            apkUrl = bestUrl,
            apkName = bestName,
            apkSize = bestSize
        )
    }

    /**
     * Downloads [info]'s APK into [target] (a file inside the app cache),
     * reporting 0f..1f progress (-1f when the size is unknown).
     * Blocking — call from an IO dispatcher. Verifies the downloaded
     * size against the asset size when GitHub reported one, and deletes
     * the partial file on any failure or cancellation.
     */
    fun downloadApk(info: UpdateInfo, target: File, onProgress: (Float) -> Unit) {
        val url = info.apkUrl ?: throw UpdateException("This release has no APK to download.")
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "TG-Media-Backup-Android")
            .get()
            .build()
        val call = client.newCall(request)
        downloadCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw UpdateException("Download failed (GitHub returned ${response.code}).")
                }
                val body = response.body
                    ?: throw UpdateException("Download failed: empty response.")
                val total = when {
                    info.apkSize > 0 -> info.apkSize
                    body.contentLength() > 0 -> body.contentLength()
                    else -> -1L
                }
                target.parentFile?.mkdirs()
                var downloaded = 0L
                var lastReported = -1f
                body.byteStream().use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val fraction = if (total > 0) {
                                (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            } else -1f
                            // Report at most ~100 steps to avoid UI churn.
                            if (fraction < 0f || fraction - lastReported >= 0.01f || fraction >= 1f) {
                                lastReported = fraction
                                onProgress(fraction)
                            }
                        }
                    }
                }
                if (downloaded <= 0L) {
                    throw UpdateException("Download failed: no data received.")
                }
                if (info.apkSize > 0 && downloaded != info.apkSize) {
                    throw UpdateException(
                        "Download was incomplete (${downloaded / 1024} KB of ${info.apkSize / 1024} KB). Please try again."
                    )
                }
            }
        } catch (e: UpdateException) {
            target.delete()
            throw e
        } catch (e: IOException) {
            target.delete()
            if (call.isCanceled()) throw UpdateException("Download cancelled.")
            throw UpdateException("Download failed. Check your internet connection and try again.")
        } finally {
            if (downloadCall === call) downloadCall = null
        }
    }

    /** Cancels an in-flight [downloadApk], if any. */
    fun cancelDownload() {
        downloadCall?.cancel()
    }
}
