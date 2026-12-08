// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object AppUpdater {
    private const val Repository = "doubyoungle/AsteriskNG"
    private const val CheckInterval = 6 * 60 * 60 * 1000L
    private const val MaxMetadataBytes = 1024 * 1024
    private val nativeLibrary = Regex("""lib/([^/]+)/[^/]+[.]so""")
    private const val ApkMimeType = "application/vnd.android.package-archive"

    sealed interface Check {
        data object Idle : Check
        data object Checking : Check
        data object Current : Check
        data object Failed : Check
        data class Available(val asset: UpdateAsset) : Check
    }

    private val checkMutex = Mutex()
    private val checkState = MutableStateFlow<Check>(Check.Idle)
    val state = checkState.asStateFlow()

    // NG has one distribution variant. Debug uses a separate package and signer.
    fun enabled(context: Context): Boolean = context.packageName == "org.asterisk.zcc.ang"

    suspend fun check(context: Context, manual: Boolean = false) {
        if (!enabled(context)) return
        checkMutex.withLock {
            val previous = checkState.value
            withContext(Dispatchers.IO) {
                val preferences = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                if (!manual && now - preferences.getLong("last_check", 0) in 0 until CheckInterval) {
                    return@withContext
                }
                preferences.edit().putLong("last_check", now).apply()
                checkState.value = Check.Checking
                try {
                    val installed = context.packageManager.getPackageInfo(context.packageName, 0)
                    val metadata = loadUpdateMetadata(Repository) { url -> readMetadata(context, url) }
                    coroutineContext.ensureActive()
                    val asset = metadata?.let {
                        selectUpdate(
                            it, Repository, PackageInfoCompat.getLongVersionCode(installed),
                            Build.SUPPORTED_ABIS.toList(),
                        )
                    }
                    checkState.value = if (asset == null) Check.Current else Check.Available(asset)
                } catch (cancelled: CancellationException) {
                    checkState.value = previous
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.w("AppUpdater", "Update check failed", error)
                    checkState.value = if (manual) Check.Failed else previous
                }
            }
        }
    }

    suspend fun download(context: Context, asset: UpdateAsset): File = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "updates")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create update cache")
        val candidates = UpdateMirror.downloadCandidates(context, asset.url)
        val winner = if (candidates.size > 1) firstReachable(candidates) else null
        val ordered = if (winner == null) candidates else listOf(winner) + candidates.filter { it != winner }
        var lastError: Exception? = null
        for (url in ordered) {
            try {
                return@withContext downloadFrom(context, asset, url, directory)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("AppUpdater", "Update download failed from $url", error)
                lastError = error
            }
        }
        throw lastError ?: IOException("APK download failed")
    }

    private suspend fun downloadFrom(
        context: Context,
        asset: UpdateAsset,
        url: String,
        directory: File,
    ): File {
        val temporary = File.createTempFile("partial-", ".apk", directory)
        val apk = File(directory, asset.name)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            open(url, "application/octet-stream") { connection ->
                if (connection.responseCode != 200) throw IOException("APK download failed (HTTP ${connection.responseCode})")
                var received = 0L
                connection.inputStream.use { input ->
                    temporary.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val length = input.read(buffer)
                            if (length == -1) break
                            received += length
                            if (received > asset.size) throw IOException("Unexpected APK size")
                            digest.update(buffer, 0, length)
                            output.write(buffer, 0, length)
                        }
                    }
                }
                if (received != asset.size) throw IOException("Incomplete APK download")
            }
            if (digest.digest().toHexString() != asset.sha256) {
                throw IOException("APK checksum mismatch")
            }
            verifyApk(context, temporary, asset)
            coroutineContext.ensureActive()
            if (!temporary.renameTo(apk)) throw IOException("Cannot save downloaded APK")
            directory.listFiles()?.filter { it != apk && it.name.startsWith("AsteriskNG_") }
                ?.forEach { it.delete() }
            return apk
        } finally {
            temporary.delete()
        }
    }

    /** Picks the first mirror that answers a one-byte range request, so dead entries cost no download. */
    private suspend fun firstReachable(urls: List<String>): String? = coroutineScope {
        val reachable = Channel<String>(Channel.UNLIMITED)
        val probes = urls.map { url ->
            async(Dispatchers.IO) {
                if (isReachable(url)) reachable.send(url)
            }
        }
        val winner = withTimeoutOrNull(4_000) { reachable.receive() }
        probes.forEach { it.cancel() }
        winner
    }

    private fun isReachable(url: String): Boolean = try {
        open(url, "application/octet-stream") { connection ->
            connection.setRequestProperty("Range", "bytes=0-0")
            val status = connection.responseCode
            status in 200..299 &&
                (connection.contentLengthLong > 0 || connection.getHeaderField("Content-Range") != null)
        }
    } catch (error: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(context: Context, file: File, asset: UpdateAsset) {
        val manager = context.packageManager
        val signingFlag = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installed = manager.getPackageInfo(context.packageName, signingFlag)
        val archive = manager.getPackageArchiveInfo(file.path, signingFlag)
            ?: throw IOException("Cannot read the downloaded APK")
        val version = PackageInfoCompat.getLongVersionCode(archive)
        if (archive.packageName != context.packageName || version != asset.versionCode ||
            version <= PackageInfoCompat.getLongVersionCode(installed) ||
            archive.versionName != asset.versionName
        ) {
            throw IOException("APK package or version mismatch")
        }
        val nativeAbis = ZipFile(file).use { apk ->
            apk.entries().asSequence()
                .mapNotNull { entry -> nativeLibrary.matchEntire(entry.name)?.groupValues?.get(1) }
                .toSet()
        }
        if (nativeAbis.none { it in Build.SUPPORTED_ABIS } ||
            (asset.abi != "universal" && nativeAbis != setOf(asset.abi))
        ) {
            throw IOException("APK ABI mismatch")
        }
        fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners.orEmpty().toSet()
        } else {
            info.signatures.orEmpty().toSet()
        }
        val installedSigners = signers(installed)
        if (installedSigners.isEmpty() || installedSigners != signers(archive)) {
            throw IOException("APK signing certificate differs from the installed app")
        }
    }

    fun permissionSettings(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", context.packageName, null),
    )

    fun install(activity: Activity, apk: File) {
        if (!apk.isFile) throw IOException("Downloaded APK is missing")
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.apkupdates", apk)
        activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, ApkMimeType)
            clipData = ClipData.newRawUri(apk.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun readMetadata(context: Context, url: String): MetadataResponse {
        var last = MetadataResponse(0)
        for (candidate in UpdateMirror.metadataCandidates(context, url)) {
            val response = try {
                openMetadata(candidate)
            } catch (error: Exception) {
                android.util.Log.w("AppUpdater", "Release metadata request failed", error)
                continue
            }
            if (response.status == 200) return response
            last = response
        }
        return last
    }

    private fun openMetadata(url: String): MetadataResponse = open(url, "application/json") { connection ->
        val status = connection.responseCode
        if (status != 200) return@open MetadataResponse(status)
        val body = connection.inputStream.use { input ->
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val length = input.read(buffer)
                if (length == -1) break
                if (bytes.size() + length > MaxMetadataBytes) throw IOException("Release metadata is too large")
                bytes.write(buffer, 0, length)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
        MetadataResponse(status, body)
    }

    private inline fun <T> open(url: String, accept: String, read: (HttpURLConnection) -> T): T {
        var target = URI(url)
        if (target.scheme != "https" || target.userInfo != null || !UpdateMirror.isAllowedHost(target.host)) {
            throw IOException("Unexpected update URL")
        }
        repeat(6) {
            val connection = target.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("User-Agent", "AsteriskNG-Updater")
                if (connection.responseCode !in setOf(301, 302, 303, 307, 308)) return read(connection)
                val location = connection.getHeaderField("Location") ?: throw IOException("Missing redirect location")
                target = target.resolve(location)
                if (target.scheme != "https" || target.userInfo != null) throw IOException("Unexpected update URL")
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many update redirects")
    }
}

internal class UpdateFileProvider : FileProvider()
