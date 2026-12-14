package io.github.nexalloy.activity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import io.github.nexalloy.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Patches one app out of the activity's way: patch runs and split merges take minutes on large
 * APKs and the activity may be closed while they work.
 */
class CommunityPatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.community_patch_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.community_patch_notification_description)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val packageName = intent?.getStringExtra(EXTRA_PACKAGE_NAME)
        val appName = intent?.getStringExtra(EXTRA_APP_NAME) ?: packageName
        if (packageName.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Required for every startForegroundService() call, including one that only reports
        // the run already in progress.
        startForeground(
            NOTIFICATION_ID,
            notification(
                getString(R.string.community_patch_progress_title),
                appName ?: packageName,
                null,
            ),
        )
        if (job?.isActive == true) return START_NOT_STICKY

        job = scope.launch {
            CommunityPatchController.begin(packageName, appName.orEmpty())
            try {
                if (!CommunityPatchInstaller.hasRoot(cacheDir)) {
                    error(getString(R.string.community_root_required))
                }
                val selection = CommunitySelectionStore.read(this@CommunityPatchService, packageName)
                if (selection.values.sumOf { it.size } == 0) {
                    error(getString(R.string.community_no_selection))
                }
                val result = CommunityPatchRunner.patch(
                    context = this@CommunityPatchService,
                    request = CommunityPatchRequest(
                        packageName = packageName,
                        appName = appName.orEmpty(),
                        selection = selection,
                    ),
                    onProgress = { progress ->
                        CommunityPatchController.progress(progress)
                        updateNotification(
                            progress.title,
                            listOfNotNull(progress.detail, progress.fraction.toPercent())
                                .joinToString(" · ")
                                .ifBlank { null },
                            progress.fraction,
                        )
                    },
                )

                CommunityPatchController.progress(
                    CommunityPatchProgress(getString(R.string.community_patch_installing))
                )
                updateNotification(
                    getString(R.string.community_patch_installing),
                    result.appName,
                    null,
                )
                CommunityPatchInstaller.install(
                    context = this@CommunityPatchService,
                    result = result,
                    onProgress = { progress ->
                        CommunityPatchController.progress(progress)
                        updateNotification(progress.title, progress.detail, progress.fraction)
                    },
                )
                CommunityPatchController.succeed(result)
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.e(TAG, "Community patch run failed", error)
                CommunityPatchController.fail(
                    error.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.community_patch_failed_unknown)
                )
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification(title: String, detail: String?, fraction: Float?) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification(title, detail, fraction))
    }

    private fun notification(title: String, detail: String?, fraction: Float?): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_community_patch)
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

    private fun Float?.toPercent(): String? =
        this?.let { "${(it * 100).roundToInt()}%" }

    companion object {
        private const val TAG = "NexAlloyPatchService"
        private const val CHANNEL_ID = "community_patches"
        private const val NOTIFICATION_ID = 0x4E58
        const val EXTRA_PACKAGE_NAME = "community_package_name"
        const val EXTRA_APP_NAME = "community_app_name"

        fun start(context: Context, packageName: String, appName: String) {
            context.startForegroundService(
                Intent(context, CommunityPatchService::class.java)
                    .putExtra(EXTRA_PACKAGE_NAME, packageName)
                    .putExtra(EXTRA_APP_NAME, appName)
            )
        }
    }
}
