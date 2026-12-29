package com.tauritavern.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

class AndroidAiGenerationNotifier(
  private val context: Context,
) {
  private val mainHandler = Handler(Looper.getMainLooper())

  fun onGenerationStart(taskId: String, characterName: String? = null) {
    ContextCompat.startForegroundService(
      context,
      Intent(context, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_START
        putExtra(AiGenerationForegroundService.EXTRA_TASK_ID, taskId)
        val trimmedName = characterName?.trim().orEmpty()
        if (trimmedName.isNotEmpty()) {
          putExtra(AiGenerationForegroundService.EXTRA_CHARACTER_NAME, trimmedName)
        }
      },
    )
  }

  fun acknowledgeCompletionNotification() {
    AiGenerationForegroundService.cancelPendingCompletionAlert()
    cancelLastCompletionAlert(context)
  }

  fun onGenerationProgress(outputTokens: Long, isMainGeneration: Boolean? = null) {
    try {
      context.startService(
        Intent(context, AiGenerationForegroundService::class.java).apply {
          action = AiGenerationForegroundService.ACTION_GENERATION_PROGRESS
          putExtra(AiGenerationForegroundService.EXTRA_OUTPUT_TOKENS, outputTokens)
          if (isMainGeneration != null) {
            putExtra(AiGenerationForegroundService.EXTRA_IS_MAIN_GENERATION, isMainGeneration)
          }
        },
      )
    } catch (error: IllegalStateException) {
      Log.d(LOG_TAG, "Ignoring a background progress update after the service stopped", error)
    }
  }

  fun onGenerationFinish(
    taskId: String,
    outcome: String,
    statusCode: Int,
    notifyCompletion: Boolean,
  ) {
    try {
      context.startService(
        Intent(context, AiGenerationForegroundService::class.java).apply {
          action = AiGenerationForegroundService.ACTION_GENERATION_FINISH
          putExtra(AiGenerationForegroundService.EXTRA_TASK_ID, taskId)
          putExtra(AiGenerationForegroundService.EXTRA_OUTCOME, outcome)
          putExtra(AiGenerationForegroundService.EXTRA_STATUS_CODE, statusCode)
          putExtra(
            AiGenerationForegroundService.EXTRA_SHOW_COMPLETION_NOTIFICATION,
            notifyCompletion,
          )
        },
      )
    } catch (error: IllegalStateException) {
      Log.w(LOG_TAG, "Failed to deliver generation finish intent while service is inactive", error)
    }
  }

  fun triggerTestNotification(delaySeconds: Int) {
    val clampedDelaySeconds = delaySeconds.coerceIn(0, MAX_TEST_DELAY_SECONDS)
    val delayMs = clampedDelaySeconds * 1000L
    if (delayMs <= 0L) {
      postCompletionAlert(context, buildTestNotification(context))
      return
    }

    // Hold a short partial wake lock so locking the screen immediately for watch testing
    // does not defer the delayed test notification.
    val wakeLock = acquireShortTestWakeLock(context, delayMs + TEST_WAKE_LOCK_BUFFER_MS)
    mainHandler.postDelayed(
      {
        try {
          postCompletionAlert(context, buildTestNotification(context))
        } finally {
          releaseWakeLockQuietly(wakeLock)
        }
      },
      delayMs,
    )
  }

  companion object {
    private const val LOG_TAG = "TauriTavernAI"
    private const val MAX_TEST_DELAY_SECONDS = 60
    private const val TEST_WAKE_LOCK_BUFFER_MS = 10_000L
    private const val TEST_WAKE_LOCK_TAG = "TauriTavern:TestNotificationWakeLock"
    private const val COMPLETION_NOTIFICATION_ID_MIN =
      AiGenerationForegroundService.COMPLETION_NOTIFICATION_ID
    private const val COMPLETION_NOTIFICATION_ID_MAX = 42999

    internal const val KEEPALIVE_CHANNEL_ID = "tauritavern_ai_generation_keepalive"
    internal const val LIVE_UPDATE_CHANNEL_ID = "tauritavern_ai_generation_live_updates"
    internal const val COMPLETION_ALERT_CHANNEL_ID = "tauritavern_ai_generation_completion_alert"

    private val completionIdLock = Any()
    private val nextCompletionNotificationId = AtomicInteger(COMPLETION_NOTIFICATION_ID_MIN)

    @Volatile
    private var lastCompletionNotificationId: Int = COMPLETION_NOTIFICATION_ID_MIN

    internal fun ensureNotificationChannels(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        return
      }

      val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

      val keepAliveChannel =
        NotificationChannel(
          KEEPALIVE_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_generation_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = context.getString(R.string.notification_channel_ai_generation_description)
          setSound(null, null)
          enableVibration(false)
          setShowBadge(false)
        }

      val liveUpdateChannel =
        NotificationChannel(
          LIVE_UPDATE_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_live_updates_name),
          NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
          description =
            context.getString(R.string.notification_channel_ai_live_updates_description)
          setSound(null, null)
          enableVibration(false)
          setShowBadge(false)
        }

      val completionAlertChannel =
        NotificationChannel(
          COMPLETION_ALERT_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_completion_alert_name),
          NotificationManager.IMPORTANCE_HIGH,
        ).apply {
          description =
            context.getString(R.string.notification_channel_ai_completion_alert_description)
          enableVibration(true)
          lockscreenVisibility = Notification.VISIBILITY_PUBLIC
          setShowBadge(true)
        }

      notificationManager.createNotificationChannel(keepAliveChannel)
      notificationManager.createNotificationChannel(liveUpdateChannel)
      notificationManager.createNotificationChannel(completionAlertChannel)
    }

    internal fun postCompletionAlert(context: Context, notification: Notification): Int {
      ensureNotificationChannels(context)
      val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

      val nextId =
        synchronized(completionIdLock) {
          notificationManager.cancel(lastCompletionNotificationId)
          notificationManager.cancel(COMPLETION_NOTIFICATION_ID_MIN)
          val allocated = allocateNextCompletionNotificationId()
          lastCompletionNotificationId = allocated
          allocated
        }

      notificationManager.notify(nextId, notification)
      return nextId
    }

    internal fun cancelLastCompletionAlert(context: Context) {
      val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val lastId =
        synchronized(completionIdLock) {
          lastCompletionNotificationId
        }
      notificationManager.cancel(lastId)
      if (lastId != COMPLETION_NOTIFICATION_ID_MIN) {
        notificationManager.cancel(COMPLETION_NOTIFICATION_ID_MIN)
      }
    }

    private fun allocateNextCompletionNotificationId(): Int {
      val candidate = nextCompletionNotificationId.getAndIncrement()
      if (candidate >= COMPLETION_NOTIFICATION_ID_MAX) {
        nextCompletionNotificationId.set(COMPLETION_NOTIFICATION_ID_MIN)
      }
      return candidate
    }

    private fun buildTestNotification(context: Context): Notification {
      return NotificationCompat.Builder(context, COMPLETION_ALERT_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle(context.getString(R.string.notification_ai_test_title))
        .setContentText(context.getString(R.string.notification_ai_test_body))
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setDefaults(NotificationCompat.DEFAULT_ALL)
        .setOngoing(false)
        .setOnlyAlertOnce(false)
        .setAutoCancel(true)
        .setContentIntent(buildLaunchIntent(context))
        .build()
    }

    private fun acquireShortTestWakeLock(context: Context, timeoutMs: Long): PowerManager.WakeLock? {
      return try {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TEST_WAKE_LOCK_TAG)?.apply {
          setReferenceCounted(false)
          acquire(timeoutMs)
        }
      } catch (error: Exception) {
        Log.w(LOG_TAG, "Failed to acquire wake lock for delayed test notification", error)
        null
      }
    }

    private fun releaseWakeLockQuietly(wakeLock: PowerManager.WakeLock?) {
      try {
        if (wakeLock?.isHeld == true) {
          wakeLock.release()
        }
      } catch (error: Exception) {
        Log.w(LOG_TAG, "Failed to release test notification wake lock", error)
      }
    }

    internal fun buildLaunchIntent(context: Context): PendingIntent {
      val intent =
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

      return PendingIntent.getActivity(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
  }
}
