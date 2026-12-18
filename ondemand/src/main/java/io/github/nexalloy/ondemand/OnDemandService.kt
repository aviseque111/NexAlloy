package io.github.nexalloy.ondemand

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Runs patch downloads, patch application, APK downloads and mounting in a foreground service. */
class OnDemandService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_APPLY && action != ACTION_UPDATE && action != ACTION_DOWNLOAD_APK) {
            stopSelf()
            return START_NOT_STICKY
        }
        val initialTitle = when (action) {
            ACTION_APPLY -> getString(R.string.progress_applying)
            ACTION_DOWNLOAD_APK -> getString(R.string.progress_downloading_apk)
            else -> getString(R.string.progress_updating)
        }
        // Every startForegroundService() call must call startForeground() promptly.
        startForeground(NOTIFICATION_ID, notification(initialTitle, null, null))
        if (job?.isActive == true) return START_NOT_STICKY

        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        val target = TARGET_APPS.firstOrNull { it.packageName == packageName }
        if ((action == ACTION_APPLY || action == ACTION_DOWNLOAD_APK) && target == null) {
            OnDemandController.fail(
                getString(R.string.result_failed),
                getString(R.string.error_unknown_app),
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val requestedPatchNames = intent
            .getStringArrayListExtra(EXTRA_PATCH_NAMES)
            ?.filter { it.isNotBlank() }
            ?.toSet()
        val requestedVersion = intent
            .getStringExtra(EXTRA_VERSION_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        job = scope.launch {
            OnDemandController.begin(initialTitle)
            acquireWakeLock()
            try {
                if (OnDemandCache.clearIfBootChanged(this@OnDemandService)) {
                    OnDemandController.cacheChanged()
                }
                when (action) {
                    ACTION_APPLY -> applyPatches(requireNotNull(target), requestedPatchNames)
                    ACTION_DOWNLOAD_APK -> downloadApk(requireNotNull(target), requestedVersion)
                    ACTION_UPDATE -> updatePatches()
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                Log.e(TAG, "On-demand operation failed", error)
                OnDemandController.fail(
                    getString(R.string.result_failed),
                    error.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.error_unknown),
                )
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun applyPatches(
        target: TargetApp,
        requestedPatchNames: Set<String>?,
    ) {
        OnDemandController.progress(PatchProgress(getString(R.string.progress_checking_root)))
        updateNotification(getString(R.string.progress_checking_root), target.label, null)
        if (!RootShell.hasRoot(cacheDir)) {
            error(getString(R.string.error_root_required))
        }
        val result = OnDemandPatchRunner.apply(
            context = this,
            target = target,
            requestedPatchNames = requestedPatchNames,
        ) { progress ->
            OnDemandController.progress(progress)
            updateNotification(
                title = progress.title,
                detail = listOfNotNull(target.label, progress.detail)
                    .joinToString(" · ")
                    .ifBlank { null },
                fraction = progress.fraction,
            )
        }
        OnDemandController.cacheChanged()
        OnDemandController.succeed(
            getString(R.string.result_applied_title),
            getString(
                R.string.result_applied_message,
                result.patchCount,
                target.label,
                result.versionName ?: result.versionCode.toString(),
                result.patchRelease,
            ),
        )
    }

    private suspend fun downloadApk(target: TargetApp, requestedVersion: String?) {
        val result = ApkMirrorDownloader.download(this, target, requestedVersion) { progress ->
            OnDemandController.progress(progress)
            updateNotification(
                title = progress.title,
                detail = listOfNotNull(target.label, progress.detail)
                    .joinToString(" · ")
                    .ifBlank { null },
                fraction = progress.fraction,
            )
        }
        OnDemandController.cacheChanged()
        OnDemandController.succeed(
            getString(R.string.result_downloaded_title),
            getString(
                R.string.result_downloaded_message,
                target.label,
                result.versionName,
                result.versionCode,
                result.formatLabel,
                result.savedLocation,
            ),
        )
    }

    private suspend fun updatePatches() {
        val result = PatchRepository.update(this) { progress ->
            OnDemandController.progress(progress)
            updateNotification(progress.title, progress.detail, progress.fraction)
        }
        OnDemandController.cacheChanged()
        if (result.updated) {
            OnDemandController.succeed(
                getString(R.string.result_updated_title),
                getString(
                    R.string.result_updated_message,
                    result.release.displayVersion,
                    result.release.assetName,
                ),
            )
        } else {
            OnDemandController.succeed(
                getString(R.string.result_up_to_date_title),
                getString(
                    R.string.result_up_to_date_message,
                    result.release.displayVersion,
                ),
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        if (OnDemandController.state.value.running) {
            OnDemandController.fail(
                getString(R.string.result_failed),
                getString(R.string.error_interrupted),
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification(title: String, detail: String?, fraction: Float?) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification(title, detail, fraction))
    }

    private fun notification(title: String, detail: String?, fraction: Float?): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ondemand_notification)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (!detail.isNullOrBlank()) builder.setContentText(detail)
        if (fraction != null) {
            builder.setProgress(100, (fraction * 100).roundToInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(100, 0, true)
        }
        return builder.build()
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "NexAlloyOnDemand:operation",
        ).apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "NexAlloyOnDemandSvc"
        private const val CHANNEL_ID = "on_demand_operations"
        private const val NOTIFICATION_ID = 0x4E59
        const val ACTION_APPLY = "io.github.nexalloy.ondemand.action.APPLY"
        const val ACTION_DOWNLOAD_APK = "io.github.nexalloy.ondemand.action.DOWNLOAD_APK"
        const val ACTION_UPDATE = "io.github.nexalloy.ondemand.action.UPDATE"
        const val EXTRA_PACKAGE_NAME = "package_name"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_PATCH_NAMES = "patch_names"
        const val EXTRA_VERSION_NAME = "version_name"

        internal fun apply(
            context: Context,
            target: TargetApp,
            patchNames: Set<String>? = null,
        ) {
            val intent = Intent(context, OnDemandService::class.java)
                .setAction(ACTION_APPLY)
                .putExtra(EXTRA_PACKAGE_NAME, target.packageName)
                .putExtra(EXTRA_APP_NAME, target.label)
            if (patchNames != null) {
                intent.putStringArrayListExtra(
                    EXTRA_PATCH_NAMES,
                    ArrayList(patchNames.sorted()),
                )
            }
            context.startForegroundService(intent)
        }

        internal fun downloadApk(
            context: Context,
            target: TargetApp,
            versionName: String? = null,
        ) {
            val intent = Intent(context, OnDemandService::class.java)
                .setAction(ACTION_DOWNLOAD_APK)
                .putExtra(EXTRA_PACKAGE_NAME, target.packageName)
                .putExtra(EXTRA_APP_NAME, target.label)
            if (versionName != null) {
                intent.putExtra(EXTRA_VERSION_NAME, versionName)
            }
            context.startForegroundService(intent)
        }

        fun update(context: Context) {
            context.startForegroundService(
                Intent(context, OnDemandService::class.java)
                    .setAction(ACTION_UPDATE)
            )
        }
    }
}
