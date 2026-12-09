package com.music.bitchord.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File

/**
 * BitChord ships as a sideloaded APK off GitHub Releases rather than through
 * a store, so there's nothing to push an update notice on its own — this
 * polls the repo's "latest release" once per launch and compares its tag
 * against the running build.
 *
 * The update itself is also handled here: the release's `.apk` asset is
 * downloaded into the app's cache and handed to the system package installer,
 * so the whole round trip stays inside the app instead of bouncing out to a
 * browser.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
        /** What GitHub says the APK weighs and hashes to, checked after download. */
        val apkBytes: Long? = null,
        val apkSha256: String? = null,
    )

    private class Asset(val url: String, val bytes: Long?, val sha256: String?)

    private const val CACHE_SUBDIR = "updates"
    private const val MAX_RESUMES = 8
    private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L

    /**
     * The newest few releases, not just "latest": the phone app and the TV app
     * are released separately, so the newest release often carries only the
     * other one's APK. Reading "latest" alone offered a TV an update it could
     * not install, and could hide one it could.
     */
    private const val RELEASES_URL =
        "https://api.github.com/repos/Geven2442/BitChordPlus/releases?per_page=10"

    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    /** When the release list was last asked, so coming back to the app does not hammer GitHub. */
    @Volatile
    private var lastCheckMs = 0L

    /**
     * Asks GitHub for the newest release. Cheap enough to call on every return
     * to the app: unless [force] is set, a check made in the last ten minutes
     * stands. A newer release than the one already offered replaces it, and
     * drops an APK downloaded for the older one so the dialog never installs
     * a stale file.
     */
    suspend fun check(force: Boolean = false) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckMs < CHECK_INTERVAL_MS) return@withContext
        lastCheckMs = now
        runCatching {
            val request = Request.Builder().url(RELEASES_URL).build()
            val body = Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            } ?: return@runCatching
            val releases = (json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?: return@runCatching
            // The newest published release that carries this app's own APK.
            val release = releases.firstOrNull { r ->
                r["draft"]?.jsonPrimitive?.contentOrNull != "true" &&
                    r["prerelease"]?.jsonPrimitive?.contentOrNull != "true" &&
                    apkAsset(r) != null
            } ?: return@runCatching
            val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching
            val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching
            // BitChord+ updates come from the fork's own releases (same signing key).
            val asset = apkAsset(release)
            val notes = release["body"]?.jsonPrimitive?.contentOrNull
            val latest = tag.removePrefix("v")
            if (isNewer(latest, BuildConfig.VERSION_NAME)) {
                val previous = _available.value
                if (previous != null && previous.version != latest) _download.value = DownloadState.Idle
                _available.value = UpdateInfo(latest, url, asset?.url, notes, asset?.bytes, asset?.sha256)
            }
        }
    }

    /**
     * Wipes any APK left over from a previous run. Called once at cold start
     * so a downloaded update is only ever "Install Now" for the session that
     * downloaded it — the next launch starts clean rather than trying to work
     * out whether a leftover file is still good.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        File(context.cacheDir, CACHE_SUBDIR).listFiles()?.forEach { it.delete() }
    }

    /**
     * One release carries the phone app and the TV app, each as a universal
     * APK plus per-ABI splits:
     *
     *     BitChord-v1.8.apk     BitChord-v1.8_arm64-v8a.apk     ...
     *     BitChordTV-v1.8.apk   BitChordTV-v1.8_arm64-v8a.apk   ...
     *
     * so this app's APKs are the ones named with its own
     * [BuildConfig.UPDATE_APK_PREFIX] — "BitChord-" never matches a TV file,
     * since the prefix ends at the hyphen. The universal build (no `_ABI`
     * suffix) is taken first, as it installs anywhere; failing that, the split
     * for this device's ABI. A release with neither leaves
     * [UpdateInfo.apkUrl] null and the UI falls back to opening the releases
     * page.
     */
    private fun apkAsset(release: JsonObject): Asset? = runCatching {
        val apks = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val ours = name.startsWith(BuildConfig.UPDATE_APK_PREFIX, ignoreCase = true) &&
                    name.endsWith(".apk", ignoreCase = true) &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
                val bytes = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                val sha = asset["digest"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
                if (ours) name.removeSuffix(".apk").removeSuffix(".APK") to Asset(url, bytes, sha) else null
            }
            .orEmpty()
        apks.firstOrNull { (name, _) -> '_' !in name }?.second
            ?: Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
                apks.firstOrNull { (name, _) -> name.endsWith("_$abi") }?.second
            }
    }.getOrNull()

    /**
     * Streams the current update's APK into the app cache, reporting progress
     * through [download]. A finished file survives a cancelled dialog: until
     * the state is reset, "Install Now" comes straight back without a second
     * download.
     */
    suspend fun downloadApk(context: Context): Unit = withContext(Dispatchers.IO) {
        // Whatever is newest right now, not what the app saw when it started: a
        // release published since then is the one to install.
        check(force = true)
        val info = _available.value ?: return@withContext
        val url = info.apkUrl ?: return@withContext
        downloadCancelled = false
        _download.value = DownloadState.Downloading(0f)

        runCatching {
            val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
            val target = File(dir, "bitchord-${info.version}.apk")
            val part = File(dir, "bitchord-${info.version}.apk.part")
            // Anything left from another version goes; this version's partial
            // file stays so a dropped connection resumes instead of restarting.
            dir.listFiles()?.forEach { if (it != part) it.delete() }

            // The system drops a background app's sockets ("Software caused
            // connection abort"), and a 60 MB APK over mobile data meets that
            // often, so a failure resumes from the bytes already on disk.
            var attempts = 0
            while (true) {
                try {
                    val have = part.length()
                    val request = Request.Builder().url(url)
                        .apply { if (have > 0) header("Range", "bytes=$have-") }
                        .build()
                    Http.client.newCall(request).execute().use { response ->
                        // 416: the file on disk is already the whole APK.
                        if (response.code == 416) return@use
                        check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
                        val body = response.body ?: error("Empty download body")
                        val resumed = response.code == 206
                        val offset = if (resumed) have else 0L
                        val total = body.contentLength().takeIf { it > 0 }?.plus(offset)
                        body.byteStream().use { input ->
                            java.io.FileOutputStream(part, resumed).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var readTotal = offset
                                while (true) {
                                    if (downloadCancelled) {
                                        _download.value = DownloadState.Idle
                                        return@withContext
                                    }
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    readTotal += read
                                    total?.let {
                                        _download.value =
                                            DownloadState.Downloading((readTotal.toFloat() / it).coerceIn(0f, 1f))
                                    }
                                }
                            }
                        }
                    }
                    break
                } catch (e: java.io.IOException) {
                    if (downloadCancelled || ++attempts > MAX_RESUMES) throw e
                    kotlinx.coroutines.delay(2_000L * attempts)
                }
            }
            // A resumed download that went wrong somewhere only showed up as a
            // failed install; upstream checked size and hash here, and so do we.
            info.apkBytes?.let { want ->
                check(part.length() == want) { "Downloaded file is ${part.length()} bytes, expected $want" }
            }
            info.apkSha256?.let { want ->
                val got = java.security.MessageDigest.getInstance("SHA-256").let { md ->
                    part.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            md.update(buffer, 0, read)
                        }
                    }
                    md.digest().joinToString("") { "%02x".format(it) }
                }
                if (!got.equals(want, ignoreCase = true)) {
                    part.delete()
                    error("Downloaded file is damaged; please try again")
                }
            }
            check(part.renameTo(target)) { "Could not finish the downloaded file" }
            _download.value = DownloadState.Ready(target)
        }.onFailure { error ->
            _download.value = if (downloadCancelled) {
                DownloadState.Idle
            } else {
                DownloadState.Failed(error.message ?: "Download failed")
            }
        }
    }

    /** Stops an in-flight download; the next read loop sees this and bails. */
    fun cancelDownload() {
        downloadCancelled = true
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Hands a downloaded APK to the system installer.
     *
     * Sideloaded apps need the user's blessing per app ("install unknown apps");
     * without it the installer intent silently does nothing on most ROMs, so
     * the user is sent to that one switch first and taps Install again after.
     * Some TV builds have no such settings screen; there the installer is
     * launched anyway and shows its own "not allowed" prompt with a way in.
     */
    fun installApk(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(
            Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                ),
        )
    }

    /** A version split into its numeric dotted parts and whether it carries a "-suffix" (e.g. "-beta2"). */
    private data class ParsedVersion(val parts: List<Int>, val isPreRelease: Boolean)

    private fun parseVersion(raw: String): ParsedVersion {
        val dash = raw.indexOf('-')
        val base = if (dash >= 0) raw.substring(0, dash) else raw
        return ParsedVersion(base.split(".").map { it.toIntOrNull() ?: 0 }, dash >= 0)
    }

    /**
     * Numeric, dot-separated comparison — "1.10" outranks "1.9" — with one
     * extra rule: a "-betaN" build (see the debug build type's
     * `versionNameSuffix` in app/build.gradle.kts) is treated as older than a
     * plain release of the same numbers, since the beta by definition predates
     * the tag it was testing toward. Without this, a beta and the release it
     * matches compare equal and testers never get nudged onto the real build.
     */
    internal fun isNewer(latest: String, current: String): Boolean {
        // BitChord+ is "<upstream version>-plusN": it already contains that
        // upstream release, so it is not a pre-release of it, and N orders
        // our own releases against each other.
        val plusRe = Regex("-plus(\\d*)$")
        val lPlus = plusRe.find(latest)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val cPlus = plusRe.find(current)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val l = parseVersion(latest.replace(plusRe, ""))
        val c = parseVersion(current.replace(plusRe, ""))
        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        if (lPlus != cPlus) return lPlus > cPlus
        return c.isPreRelease && !l.isPreRelease
    }
}
