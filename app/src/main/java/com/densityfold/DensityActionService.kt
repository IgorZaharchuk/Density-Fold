package com.densityfold

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.densityfold.compatible.engine.DensityApplyResult
import com.densityfold.compatible.engine.DensityExecutor
import com.densityfold.compatible.engine.DensityProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DensityActionService : Service() {
    private val TAG = "DensityFold-Service"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val actionLock = Any()
    private var activeActions = 0
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        registerAction(startId)

        val action = intent?.action ?: run {
            finishAction()
            return START_NOT_STICKY
        }

        val profile = when (action) {
            ACTION_OPEN -> DensityProfile.INNER
            ACTION_CLOSED -> DensityProfile.OUTER
            else -> {
                Log.w(TAG, "Unknown action: $action")
                finishAction()
                return START_NOT_STICKY
            }
        }

        val fromMonitor = intent.getBooleanExtra(EXTRA_MONITOR_REQUEST, false)
        val isRecovery = intent.getBooleanExtra(EXTRA_RECOVERY_REQUEST, false)
        val monitorRequestId = if (fromMonitor) {
            intent.getLongExtra(EXTRA_MONITOR_REQUEST_ID, 0L)
        } else {
            0L
        }

        scope.launch {
            var succeeded = false
            var applied: DensityApplyResult? = null
            var failureMessage: String? = null
            var cancelled = false

            try {
                if (isRecovery) {
                    // Activity запущена только для восстановления Shizuku Binder.
                    // DPI не меняем.
                    Log.i(TAG, "Shizuku recovery trigger delivered; DPI unchanged")
                } else {
                    val value = DensityExecutor.apply(
                        applicationContext,
                        profile
                    ).getOrThrow()
                    succeeded = true
                    applied = value

                    val screenName = if (value.isExternal) "Внешний" else "Внутренний"
                    Log.i(
                        TAG,
                        "Action confirmed: screen=$screenName " +
                            "target=${value.targetDpi} actual=${value.actualDpi}"
                    )

                    if (!fromMonitor) {
                        showNotification(
                            applicationContext,
                            screenName,
                            value.targetDpi,
                            true,
                            null
                        )
                    }
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: Exception) {
                failureMessage = reportFailure(e, profile, fromMonitor)
            } finally {
                if (!cancelled && !isRecovery) {
                    sendCompletionBroadcast(
                        fromMonitor = fromMonitor,
                        success = succeeded,
                        applied = applied,
                        error = failureMessage,
                        expectedExternal = profile == DensityProfile.OUTER,
                        monitorRequestId = monitorRequestId
                    )
                }
                finishAction()
            }
        }

        return START_NOT_STICKY
    }

    private fun registerAction(startId: Int) {
        synchronized(actionLock) {
            activeActions++
            latestStartId = startId
        }
    }

    private fun finishAction() {
        val stopId = synchronized(actionLock) {
            activeActions--
            if (activeActions == 0) latestStartId else null
        }

        if (stopId != null) {
            stopSelfResult(stopId)
        }
    }

    private fun reportFailure(
        error: Throwable,
        profile: DensityProfile,
        fromMonitor: Boolean
    ): String {
        val message = error.message ?: "Не удалось применить DPI"
        Log.e(TAG, "Density action failed: $message", error)

        if (!fromMonitor) {
            showNotification(
                applicationContext,
                if (profile == DensityProfile.OUTER) "Внешний" else "Внутренний",
                0,
                false,
                message
            )
        }

        return message
    }

    private fun sendCompletionBroadcast(
        fromMonitor: Boolean,
        success: Boolean,
        applied: DensityApplyResult?,
        error: String?,
        expectedExternal: Boolean,
        monitorRequestId: Long
    ) {
        val intent = Intent(ACTION_COMPLETED).apply {
            setPackage(packageName)
            putExtra(EXTRA_MONITOR_REQUEST, fromMonitor)
            putExtra(EXTRA_MONITOR_REQUEST_ID, monitorRequestId)
            putExtra(EXTRA_SUCCESS, success)
            putExtra(EXTRA_IS_EXTERNAL, applied?.isExternal ?: expectedExternal)
            putExtra(EXTRA_ACTUAL_DPI, applied?.actualDpi ?: 0)
            putExtra(EXTRA_ERROR, error)
        }
        sendBroadcast(intent)
    }

    private fun showNotification(
        context: Context,
        screenName: String,
        dpi: Int,
        isSuccess: Boolean,
        errorMsg: String?
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "density_actions_channel"

        manager.createNotificationChannel(
            NotificationChannel(
                channelId,
                "Действия Density Fold",
                NotificationManager.IMPORTANCE_LOW
            )
        )

        val title = if (isSuccess) "Density Fold: Успешно" else "Density Fold: Ошибка"
        val text = if (isSuccess) {
            "$screenName экран: установлено $dpi DPI"
        } else {
            errorMsg ?: "Не удалось применить DPI"
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()

        manager.notify(System.currentTimeMillis().toInt(), notification)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN = "com.densityfold.compatible.ACTION_OPEN"
        const val ACTION_CLOSED = "com.densityfold.compatible.ACTION_CLOSED"
        const val ACTION_COMPLETED = "com.densityfold.compatible.ACTION_COMPLETED"

        const val EXTRA_MONITOR_REQUEST = "com.densityfold.compatible.EXTRA_MONITOR_REQUEST"
        const val EXTRA_RECOVERY_REQUEST = "com.densityfold.compatible.EXTRA_RECOVERY_REQUEST"
        const val EXTRA_MONITOR_REQUEST_ID = "com.densityfold.compatible.EXTRA_MONITOR_REQUEST_ID"
        const val EXTRA_SUCCESS = "com.densityfold.compatible.EXTRA_SUCCESS"
        const val EXTRA_IS_EXTERNAL = "com.densityfold.compatible.EXTRA_IS_EXTERNAL"
        const val EXTRA_ACTUAL_DPI = "com.densityfold.compatible.EXTRA_ACTUAL_DPI"
        const val EXTRA_ERROR = "com.densityfold.compatible.EXTRA_ERROR"

        private fun startAction(
            context: Context,
            action: String,
            fromMonitor: Boolean,
            requestId: Long? = null
        ) {
            context.startService(
                Intent(context, DensityActionService::class.java).apply {
                    this.action = action
                    putExtra(EXTRA_MONITOR_REQUEST, fromMonitor)
                    requestId?.let { putExtra(EXTRA_MONITOR_REQUEST_ID, it) }
                }
            )
        }

        fun startOpen(
            context: Context,
            fromMonitor: Boolean = false,
            requestId: Long? = null
        ) = startAction(context, ACTION_OPEN, fromMonitor, requestId)

        fun startClosed(
            context: Context,
            fromMonitor: Boolean = false,
            requestId: Long? = null
        ) = startAction(context, ACTION_CLOSED, fromMonitor, requestId)
    }
}
