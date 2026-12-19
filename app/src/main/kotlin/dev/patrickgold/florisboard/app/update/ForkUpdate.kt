/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing:
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.patrickgold.florisboard.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Fork-local self-update: the fork publishes signed release APKs as GitHub Releases and this
 * code offers them in-app. Upstream cannot take this (Google Play forbids the install
 * permission for an app whose core job is not installing packages), so it lives only here.
 *
 * The gate is a stored timestamp, not a counter: a successful check stamps the time, automatic
 * checks are due only once that stamp is at least [ForkUpdatePolicy.CHECK_INTERVAL_MS] old, and
 * a long absence therefore triggers exactly one check, never a catch-up burst. A version the
 * user declined is stored by build number and never offered automatically again; the next
 * higher build has a different number and is offered normally.
 */
object ForkUpdatePolicy {

    const val CHECK_INTERVAL_MS: Long = 172_800_000L // 48 hours

    data class LatestForkRelease(
        val versionName: String,
        val versionCode: Int,
        val apkUrl: String,
        val releaseName: String,
        val publishedAtMs: Long = 0L,
    )

    data class UpstreamRelease(
        val versionName: String,
        val publishedAtMs: Long,
    )

    sealed interface Decision {
        data object NotDue : Decision
        data object UpToDate : Decision
        data class Offer(val release: LatestForkRelease, val skippedByUser: Boolean) : Decision
    }

    private val FORK_TAG_REGEX = Regex("""fork-v(.+)-(\d+)""")

    /** Parses a fork release tag (`fork-v6.5.1-1440010850`) into display name and build number. */
    fun parseForkTag(tag: String): Pair<String, Int>? {
        val match = FORK_TAG_REGEX.matchEntire(tag) ?: return null
        val versionCode = match.groupValues[2].toIntOrNull() ?: return null
        return match.groupValues[1] to versionCode
    }

    fun decide(
        nowMs: Long,
        installedVersionCode: Int,
        lastCheckMs: Long,
        skippedVersionCode: Int,
        latest: LatestForkRelease?,
        force: Boolean,
    ): Decision {
        if (latest == null || latest.versionCode <= installedVersionCode) {
            return Decision.UpToDate
        }
        val due = force || lastCheckMs <= 0L || nowMs - lastCheckMs >= CHECK_INTERVAL_MS
        if (!due) {
            return Decision.NotDue
        }
        return Decision.Offer(
            release = latest,
            skippedByUser = skippedVersionCode == latest.versionCode,
        )
    }

    /** Numeric dotted comparison, so 6.10.0 sorts after 6.9.0; leading `v` is ignored. */
    fun compareVersionNames(a: String, b: String): Int {
        fun parts(version: String): List<Int> = version.trim().removePrefix("v")
            .substringBefore("-").substringBefore("+")
            .split(".")
            .map { segment -> segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val left = parts(a)
        val right = parts(b)
        for (index in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrElse(index) { 0 } - right.getOrElse(index) { 0 })
            if (diff != 0) {
                return diff
            }
        }
        return 0
    }

    /**
     * A stuck build: upstream has published a newer version, at least one full gate interval
     * ago, and the newest fork Release still predates that upstream release — the automatic
     * merge/build therefore almost certainly failed, instead of merely not having run yet.
     */
    fun isUpstreamStuck(
        nowMs: Long,
        upstream: UpstreamRelease?,
        forkLatestVersionName: String?,
        forkLatestPublishedAtMs: Long,
    ): Boolean {
        if (upstream == null || upstream.publishedAtMs <= 0L) {
            return false
        }
        if (nowMs - upstream.publishedAtMs < CHECK_INTERVAL_MS) {
            return false
        }
        if (forkLatestVersionName != null &&
            compareVersionNames(upstream.versionName, forkLatestVersionName) <= 0
        ) {
            return false
        }
        return forkLatestPublishedAtMs < upstream.publishedAtMs
    }

    /** True only for the exact upstream version the user chose not to be reminded about. */
    fun isStuckVersionSkipped(upstreamVersionName: String?, skippedVersionName: String?): Boolean =
        upstreamVersionName != null && upstreamVersionName == skippedVersionName
}

@Serializable
private data class GhRelease(
    val tag_name: String,
    val name: String? = null,
    val published_at: String? = null,
    val assets: List<GhAsset> = emptyList(),
)

@Serializable
private data class GhAsset(
    val name: String,
    val browser_download_url: String,
)

object ForkUpdateChecker {

    private const val PREFS_NAME = "fork_update"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_SKIPPED_VERSION_CODE = "skipped_version_code"
    private const val KEY_DOWNLOADED_VERSION_CODE = "downloaded_version_code"
    private const val KEY_STUCK_SKIPPED_VERSION = "stuck_skipped_version"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/piknockyou/DictateKeyboard/releases/latest"
    private const val UPSTREAM_LATEST_RELEASE_URL =
        "https://api.github.com/repos/DevEmperor/DictateKeyboard/releases/latest"
    private const val USER_AGENT = "DictateKeyboard-ForkUpdater"

    private val json = Json { ignoreUnknownKeys = true }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    sealed interface CheckResult {
        data object NotDue : CheckResult
        data object UpToDate : CheckResult
        data class Offer(
            val release: ForkUpdatePolicy.LatestForkRelease,
            val skippedByUser: Boolean,
        ) : CheckResult
        data class Stuck(val upstreamVersionName: String, val skippedByUser: Boolean) : CheckResult
        data class Failed(val message: String?) : CheckResult
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun markSkipped(context: Context, versionCode: Int) {
        prefs(context).edit()
            .putInt(KEY_SKIPPED_VERSION_CODE, versionCode)
            .apply()
    }

    fun markStuckSkipped(context: Context, upstreamVersionName: String) {
        prefs(context).edit()
            .putString(KEY_STUCK_SKIPPED_VERSION, upstreamVersionName)
            .apply()
    }

    private fun parsePublishedAtMs(value: String?): Long =
        value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrDefault(0L) } ?: 0L

    private suspend fun fetchLatest(): ForkUpdatePolicy.LatestForkRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) {
                return@withContext null
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw IOException("Empty response")
            val release = json.decodeFromString<GhRelease>(body)
            val (versionName, versionCode) = ForkUpdatePolicy.parseForkTag(release.tag_name)
                ?: throw IOException("Unrecognized release tag: ${release.tag_name}")
            val asset = release.assets.firstOrNull { it.name.endsWith(".apk") }
                ?: throw IOException("Release has no APK asset")
            ForkUpdatePolicy.LatestForkRelease(
                versionName = versionName,
                versionCode = versionCode,
                apkUrl = asset.browser_download_url,
                releaseName = release.name ?: release.tag_name,
                publishedAtMs = parsePublishedAtMs(release.published_at),
            )
        }
    }

    suspend fun check(context: Context, force: Boolean): CheckResult {
        val nowMs = System.currentTimeMillis()
        val stored = prefs(context)
        val lastCheckMs = stored.getLong(KEY_LAST_CHECK_MS, 0L)
        val skippedVersionCode = stored.getInt(KEY_SKIPPED_VERSION_CODE, 0)
        // The throttle applies before any network traffic: inside the interval an automatic
        // check is free, and only a due (or forced) check touches the network at all.
        if (!force && lastCheckMs > 0L && nowMs - lastCheckMs < ForkUpdatePolicy.CHECK_INTERVAL_MS) {
            return CheckResult.NotDue
        }
        val latest = try {
            fetchLatest()
        } catch (e: Exception) {
            return CheckResult.Failed(e.message)
        }
        val decision = ForkUpdatePolicy.decide(
            nowMs = nowMs,
            installedVersionCode = BuildConfig.VERSION_CODE,
            lastCheckMs = lastCheckMs,
            skippedVersionCode = skippedVersionCode,
            latest = latest,
            force = force,
        )
        if (decision is ForkUpdatePolicy.Decision.Offer) {
            stored.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()
            return CheckResult.Offer(
                release = decision.release,
                skippedByUser = decision.skippedByUser,
            )
        }
        if (decision is ForkUpdatePolicy.Decision.NotDue) {
            return CheckResult.NotDue
        }
        // Nothing to offer: before calling it "up to date", ask whether upstream has already
        // moved on without a fork build following — the stuck-build alarm.
        val upstream = try {
            fetchUpstreamLatest()
        } catch (e: Exception) {
            return CheckResult.Failed(e.message)
        }
        // Only a completed check stamps the time; a failure leaves the next open free to retry.
        stored.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()
        return if (
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = nowMs,
                upstream = upstream,
                forkLatestVersionName = latest?.versionName,
                forkLatestPublishedAtMs = latest?.publishedAtMs ?: 0L,
            )
        ) {
            // isUpstreamStuck returned true only for a non-null upstream release.
            CheckResult.Stuck(
                upstreamVersionName = upstream?.versionName.orEmpty(),
                skippedByUser = ForkUpdatePolicy.isStuckVersionSkipped(
                    upstream?.versionName,
                    stored.getString(KEY_STUCK_SKIPPED_VERSION, null),
                ),
            )
        } else {
            CheckResult.UpToDate
        }
    }

    private suspend fun fetchUpstreamLatest(): ForkUpdatePolicy.UpstreamRelease? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(UPSTREAM_LATEST_RELEASE_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", USER_AGENT)
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext null
                }
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val body = response.body?.string() ?: throw IOException("Empty response")
                val release = json.decodeFromString<GhRelease>(body)
                ForkUpdatePolicy.UpstreamRelease(
                    versionName = release.tag_name.removePrefix("v"),
                    publishedAtMs = parsePublishedAtMs(release.published_at),
                )
            }
        }

    fun hasInstallPermission(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /**
     * Downloads the release APK, reporting progress as a 0..1 fraction (null while the total
     * size is unknown). A completed download for exactly this build is reused as-is, so
     * returning from the system install-permission setting never costs a second download.
     * A failed download deletes the partial file and records nothing.
     */
    suspend fun downloadApk(
        context: Context,
        release: ForkUpdatePolicy.LatestForkRelease,
        onProgress: (Float?) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "dictate-update.apk")
        val stored = prefs(context)
        if (apkFile.isFile && apkFile.length() > 0L &&
            stored.getInt(KEY_DOWNLOADED_VERSION_CODE, 0) == release.versionCode
        ) {
            onProgress(1f)
            return@withContext apkFile
        }
        val request = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", USER_AGENT)
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Download failed: HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty download")
                val total = body.contentLength()
                var downloaded = 0L
                var lastReportNs = 0L
                body.byteStream().use { input ->
                    apkFile.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val nowNs = System.nanoTime()
                            if (nowNs - lastReportNs >= 100_000_000L) {
                                lastReportNs = nowNs
                                onProgress(if (total > 0) downloaded.toFloat() / total else null)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            apkFile.delete()
            throw e
        }
        stored.edit().putInt(KEY_DOWNLOADED_VERSION_CODE, release.versionCode).apply()
        onProgress(1f)
        apkFile
    }

    fun installDownloadedApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider.file",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
