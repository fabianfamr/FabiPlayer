package com.fabian.player.data.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import com.fabian.player.BuildConfig
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.di.AppScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data class UpToDate(val channel: UpdateChannel) : UpdateStatus

    /**
     * [requiresReinstall] means the release is signed differently from this install (other
     * channel, or a side-loaded build), so Android refuses to install it over the app.
     */
    data class Available(val release: AppRelease, val requiresReinstall: Boolean) : UpdateStatus
    data class Downloading(val release: AppRelease, val progress: Float?) : UpdateStatus
    data class AwaitingInstallPermission(val release: AppRelease) : UpdateStatus
    data class AwaitingConfirmation(val release: AppRelease, val confirmIntent: Intent) : UpdateStatus
    data class Installing(val release: AppRelease) : UpdateStatus
    data class Failed(val error: UpdateError, val release: AppRelease?) : UpdateStatus
}

enum class UpdateError {
    CHECK_FAILED,
    NOTHING_PUBLISHED,
    DOWNLOAD_FAILED,
    INVALID_APK,
    NOT_NEWER,
    INSTALL_FAILED,
}

/**
 * Checks the selected channel for a newer build and installs same-channel updates through
 * [PackageInstaller]. Cross-channel releases are only reported: F-Droid and GitHub builds are
 * signed with different keys, so moving between them needs an uninstall the user drives.
 */
@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val releaseSource: AppReleaseSource,
    private val preferences: UserPreferencesRepository,
    baseClient: OkHttpClient,
    @AppScope private val scope: CoroutineScope,
) {
    val installedVersionName: String = BuildConfig.VERSION_NAME
    val installedChannel: UpdateChannel = UpdateChannel.ofVersionName(installedVersionName)

    val selectedChannel: Flow<UpdateChannel> =
        preferences.updateChannelFlow.map { it ?: installedChannel }

    /** F-Droid already notifies its users, so background checks are opt-in there. */
    val autoCheckEnabled: Flow<Boolean> =
        preferences.updateAutoCheckFlow.map { it ?: (installedChannel == UpdateChannel.ALPHA) }

    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    private val downloadClient = baseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private var job: Job? = null

    /** The in-flight APK download; cancelled directly because OkHttp reads ignore coroutine cancellation. */
    @Volatile
    private var activeDownload: Call? = null

    private var downloadJob: Job? = null

    /**
     * The latest deletion of the updates directory. Cleanups chain onto each other and every
     * download waits for the last one, so a cleanup from an earlier cancel can't delete the files
     * of a retry. A fresh process starts with one: no install is in flight, so whatever a finished
     * or abandoned update left behind can go.
     */
    @Volatile
    private var apkCleanup: Job = scope.launch { updatesDir().deleteRecursively() }

    private fun scheduleApkCleanup() {
        val previous = apkCleanup
        apkCleanup = scope.launch(Dispatchers.IO) {
            previous.join()
            updatesDir().deleteRecursively()
        }
    }

    fun setChannel(channel: UpdateChannel) {
        job?.cancel()
        job = scope.launch {
            preferences.setUpdateChannel(channel)
            runCheck()
        }
    }

    fun setAutoCheck(enabled: Boolean) {
        scope.launch { preferences.setUpdateAutoCheck(enabled) }
    }

    fun checkNow() {
        job?.cancel()
        job = scope.launch { runCheck() }
    }

    private suspend fun runCheck() {
        _status.value = UpdateStatus.Checking
        _status.value = try {
            findUpdate()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Timber.w(error, "Update check failed")
            UpdateStatus.Failed(UpdateError.CHECK_FAILED, release = null)
        }
    }

    /** One lookup of the selected channel, without touching [status]; used by the background worker. */
    suspend fun findUpdate(): UpdateStatus {
        val channel = selectedChannel.first()
        val release = releaseSource.latest(channel)
            ?: return UpdateStatus.Failed(UpdateError.NOTHING_PUBLISHED, release = null)
        return when {
            channel != installedChannel -> UpdateStatus.Available(release, requiresReinstall = true)
            release.isNewerThan(installedVersionName, installedVersionCode()) -> UpdateStatus.Available(
                release,
                // Debug builds carry an applicationId suffix; the published APK installs beside them.
                requiresReinstall = context.packageName != AppReleaseSource.PUBLISHED_PACKAGE,
            )
            else -> UpdateStatus.UpToDate(channel)
        }
    }

    fun downloadAndInstall() {
        val available = _status.value as? UpdateStatus.Available ?: return
        if (available.requiresReinstall) return
        val release = available.release
        // A cancelled download may still be unwinding (even if a check ran since); let it
        // finish before this one reuses its files.
        val previousDownload = downloadJob
        job?.cancel()
        _status.value = UpdateStatus.Downloading(release, progress = null)
        UpdateDownloadService.start(context)
        job = scope.launch {
            previousDownload?.join()
            val apk = try {
                download(release)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // cancel() aborts the call, which surfaces here as an IOException; Idle stands.
                ensureActive()
                Timber.w(error, "Update download failed")
                _status.value = UpdateStatus.Failed(UpdateError.DOWNLOAD_FAILED, release)
                return@launch
            }
            val check = verify(apk)
            ensureActive()
            when (check) {
                ApkCheck.OK -> install(release, apk)
                ApkCheck.SIGNER_MISMATCH -> {
                    apk.delete()
                    _status.value = UpdateStatus.Available(release, requiresReinstall = true)
                }
                ApkCheck.NOT_NEWER -> {
                    apk.delete()
                    _status.value = UpdateStatus.Failed(UpdateError.NOT_NEWER, release)
                }
                ApkCheck.INVALID -> {
                    apk.delete()
                    _status.value = UpdateStatus.Failed(UpdateError.INVALID_APK, release)
                }
            }
        }
        downloadJob = job
    }

    /**
     * Stops a download or an install still waiting for the "install unknown apps" grant. Once a
     * session is committed, the system prompt owns the decision and reports back on its own.
     */
    fun cancel() {
        val current = _status.value
        if (current !is UpdateStatus.Downloading && current !is UpdateStatus.AwaitingInstallPermission) return
        job?.cancel()
        activeDownload?.cancel()
        _status.value = UpdateStatus.Idle
        scheduleApkCleanup()
    }

    /** Resumes an install that waited for the "install unknown apps" grant. */
    fun resumeInstall() {
        val waiting = _status.value as? UpdateStatus.AwaitingInstallPermission ?: return
        val apk = downloadedApk(waiting.release)
        if (!apk.isFile) {
            _status.value = UpdateStatus.Available(waiting.release, requiresReinstall = false)
            return
        }
        job = scope.launch { install(waiting.release, apk) }
    }

    fun canRequestPackageInstalls(): Boolean = context.packageManager.canRequestPackageInstalls()

    internal fun onInstallStatus(status: Int, confirmIntent: Intent?, message: String?) {
        val release = when (val current = _status.value) {
            is UpdateStatus.Installing -> current.release
            is UpdateStatus.AwaitingConfirmation -> current.release
            else -> null
        }
        _status.value = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (release == null || confirmIntent == null) return
                UpdateStatus.AwaitingConfirmation(release, confirmIntent)
            }
            PackageInstaller.STATUS_SUCCESS -> UpdateStatus.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED ->
                release?.let { UpdateStatus.Available(it, requiresReinstall = false) } ?: UpdateStatus.Idle
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                release?.let { UpdateStatus.Available(it, requiresReinstall = true) }
                    ?: UpdateStatus.Failed(UpdateError.INSTALL_FAILED, null)
            else -> {
                Timber.w("Update install failed: status=$status message=$message")
                UpdateStatus.Failed(UpdateError.INSTALL_FAILED, release)
            }
        }
    }

    fun dismiss() {
        if (_status.value is UpdateStatus.Failed) _status.value = UpdateStatus.Idle
    }

    private suspend fun download(release: AppRelease): File = withContext(Dispatchers.IO) {
        val downloadUrl = release.apkUrl.toHttpUrlOrNull()
            ?: throw IOException("Invalid update URL")
        if (!downloadUrl.isHttps) {
            throw IOException("Update download URL must use HTTPS")
        }

        apkCleanup.join()
        val dir = updatesDir()
        if (dir.exists()) {
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { it.deleteRecursively() }
            } else if (!dir.delete()) {
                throw IOException("Could not clear $dir")
            }
        }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create $dir")

        val target = downloadedApk(release)
        val partial = File(dir, target.name + ".part")

        var lastError: IOException? = null
        for (attempt in 1..DOWNLOAD_MAX_ATTEMPTS) {
            ensureActive()
            partial.delete()
            target.delete()
            try {
                downloadOnce(release, downloadUrl.toString(), partial)
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
                return@withContext target
            } catch (error: CancellationException) {
                partial.delete()
                target.delete()
                throw error
            } catch (error: IOException) {
                partial.delete()
                target.delete()
                ensureActive()
                lastError = error
                val retryable = error !is HttpStatusException || error.code == 429 || error.code in 500..599
                if (!retryable || attempt >= DOWNLOAD_MAX_ATTEMPTS) {
                    throw error
                }
                Timber.w(error, "Update download attempt %d failed, retrying", attempt)
                delay(DOWNLOAD_RETRY_DELAY_MS)
            }
        }
        throw lastError ?: IOException("Update download failed")
    }

    private suspend fun downloadOnce(release: AppRelease, apkUrl: String, partial: File) {
        val request = Request.Builder()
            .url(apkUrl)
            .header("User-Agent", "FabiPlayer/${BuildConfig.VERSION_NAME} ($PROJECT_URL)")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = downloadClient.newCall(request).also { activeDownload = it }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw HttpStatusException(response.code)
                }
                val body = response.body
                val headerLength = body.contentLength().takeIf { it > 0L }
                val total = headerLength ?: release.apkSizeBytes
                var written = 0L
                body.byteStream().use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 8)
                        var lastReported = -1
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            written += count
                            if (total != null && total > 0L) {
                                val percent = (written * 100 / total).toInt()
                                if (percent != lastReported && coroutineContext.isActive) {
                                    lastReported = percent
                                    _status.value = UpdateStatus.Downloading(
                                        release,
                                        (written.toFloat() / total).coerceIn(0f, 1f)
                                    )
                                }
                            }
                        }
                    }
                }
                if (written <= 0L) {
                    throw IOException("Downloaded update file is empty")
                }
                if (headerLength != null && written < headerLength) {
                    throw IOException("Update download ended early ($written/$headerLength bytes)")
                }
            }
        } finally {
            activeDownload = null
        }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private enum class ApkCheck { OK, SIGNER_MISMATCH, NOT_NEWER, INVALID }

    private fun verify(apk: File): ApkCheck {
        val packageManager = context.packageManager
        val archive = archiveInfo(packageManager, apk) ?: return ApkCheck.INVALID
        // Debug builds carry an applicationId suffix; a release APK would install beside them.
        if (archive.packageName != context.packageName) return ApkCheck.INVALID
        val installed = packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        if (archive.longVersionCode <= installed.longVersionCode) return ApkCheck.NOT_NEWER
        val installedSigners = installed.signingInfo?.signers().orEmpty()
        val archiveSigners = archive.signingInfo?.signers().orEmpty()
        // Without signer info, PackageInstaller still enforces the signature; let it decide.
        if (installedSigners.isEmpty() || archiveSigners.isEmpty()) return ApkCheck.OK
        return if (archiveSigners.any { it in installedSigners }) ApkCheck.OK else ApkCheck.SIGNER_MISMATCH
    }

    private fun archiveInfo(packageManager: PackageManager, apk: File) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                apk.path,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
        }

    /** Current signers plus the rotation history, which a rotated key still accepts. */
    private fun SigningInfo.signers(): List<Signature> =
        if (hasMultipleSigners()) apkContentsSigners.toList() else signingCertificateHistory.toList()

    private suspend fun install(release: AppRelease, apk: File) {
        if (!canRequestPackageInstalls()) {
            _status.value = UpdateStatus.AwaitingInstallPermission(release)
            return
        }
        _status.value = UpdateStatus.Installing(release)
        try {
            withContext(Dispatchers.IO) { commitSession(apk) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Timber.w(error, "Could not start the update install session")
            _status.value = UpdateStatus.Failed(UpdateError.INSTALL_FAILED, release)
        }
    }

    private fun commitSession(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val callback = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, UpdateInstallReceiver::class.java).setAction(UpdateInstallReceiver.ACTION_INSTALL_STATUS),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(callback.intentSender)
            }
        } catch (error: Exception) {
            installer.abandonSession(sessionId)
            throw error
        }
    }

    private fun installedVersionCode(): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun updatesDir() = File(context.cacheDir, UPDATES_DIR)

    private fun downloadedApk(release: AppRelease) =
        File(updatesDir(), "FabiPlayer-${release.versionName}.apk")

    private companion object {
        const val UPDATES_DIR = "updates"
        const val PROJECT_URL = "https://github.com/fabianfamr/FabiPlayer"
        const val DOWNLOAD_MAX_ATTEMPTS = 2
        const val DOWNLOAD_RETRY_DELAY_MS = 1_000L
    }
}
