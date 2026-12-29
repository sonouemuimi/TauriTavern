package com.tauritavern.client

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.ProgressStyle
import androidx.core.graphics.drawable.IconCompat

class AiGenerationForegroundService : Service() {
  private data class PendingCompletionAlert(
    val success: Boolean,
    val statusCode: Int,
    val characterName: String?,
  )

  private val notificationManager: NotificationManager by lazy {
    getSystemService(NOTIFICATION_SERVICE) as NotificationManager
  }
  private val mainHandler = Handler(Looper.getMainLooper())

  private var startedAtMs: Long = 0L
  private var outputTokens: Long = 0L
  private var latestStartId: Int = 0
  private val activeTaskCharacters = linkedMapOf<String, String?>()

  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  private var pendingGraceStopRunnable: Runnable? = null
  private var pendingCompletionRunnable: Runnable? = null
  private var pendingCompletionAlert: PendingCompletionAlert? = null

  override fun onCreate() {
    super.onCreate()
    activeInstance = this
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    AndroidAiGenerationNotifier.ensureNotificationChannels(this)
    latestStartId = startId

    when (intent?.action) {
      null -> {
        if (activeTaskCharacters.isEmpty() && pendingGraceStopRunnable == null) {
          stopSelf(startId)
        }
      }
      ACTION_GENERATION_START -> handleGenerationStart(requireNotNull(intent.extras))
      ACTION_GENERATION_PROGRESS ->
        handleGenerationProgress(requireNotNull(intent.extras), startId)
      ACTION_GENERATION_FINISH ->
        handleGenerationFinish(requireNotNull(intent.extras), startId)
      else -> error("Unknown intent action: ${intent.action}")
    }

    return START_NOT_STICKY
  }

  override fun onDestroy() {
    if (activeInstance === this) {
      activeInstance = null
    }
    cancelGraceStop()
    clearPendingCompletionAlert()
    activeTaskCharacters.clear()
    releaseKeepAliveLocks()
    stopForeground(STOP_FOREGROUND_REMOVE)
    super.onDestroy()
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.w(LOG_TAG, "AI generation foreground service reached the Android time limit")
    cancelGraceStop()
    clearPendingCompletionAlert()
    activeTaskCharacters.clear()
    stopForegroundAndSelf(startId)
  }

  private fun supportsLiveUpdates(): Boolean {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
  }

  private fun currentDisplayCharacterName(): String? {
    return activeTaskCharacters.values.lastOrNull { !it.isNullOrBlank() }
  }

  private fun handleGenerationStart(extras: Bundle) {
    val taskId = requireTaskId(extras)
    val characterName = normalizeCharacterName(extras.getString(EXTRA_CHARACTER_NAME))
    val hadActiveTasks = activeTaskCharacters.isNotEmpty()
    val previousCharacterName = currentDisplayCharacterName()

    cancelGraceStop()
    // Pause any 2.5s completion alert debounce while follow-up extension tasks run,
    // keeping pendingCompletionAlert so the alert fires once everything settles.
    cancelPendingCompletionTimer()
    acquireOrRenewKeepAliveLocks()

    activeTaskCharacters[taskId] = characterName
    val nextCharacterName = currentDisplayCharacterName()
    if (!hadActiveTasks || previousCharacterName != nextCharacterName) {
      startedAtMs = System.currentTimeMillis()
      outputTokens = 0L
    }

    if (!supportsLiveUpdates()) {
      startForegroundCompat(buildKeepAliveNotification(nextCharacterName))
      return
    }

    startForegroundCompat(buildLiveUpdateGeneratingNotification(nextCharacterName))
  }

  private fun handleGenerationProgress(extras: Bundle, startId: Int) {
    if (activeTaskCharacters.isEmpty()) {
      if (pendingGraceStopRunnable == null) {
        stopSelf(startId)
      }
      return
    }
    check(extras.containsKey(EXTRA_OUTPUT_TOKENS)) { "Missing output token count extra" }

    val displayCharacterName = currentDisplayCharacterName()
    val hasActiveMainTask = displayCharacterName != null
    if (extras.containsKey(EXTRA_IS_MAIN_GENERATION)) {
      val reportedFromMain = extras.getBoolean(EXTRA_IS_MAIN_GENERATION)
      if (hasActiveMainTask && !reportedFromMain) {
        // Keep displaying the main character reply token count while it is still active.
        return
      }
      if (!hasActiveMainTask && reportedFromMain) {
        // Ignore stale progress ticks emitted just after the main task finished.
        return
      }
    }

    outputTokens = extras.getLong(EXTRA_OUTPUT_TOKENS)

    if (!supportsLiveUpdates()) {
      return
    }

    notificationManager.notify(
      NOTIFICATION_ID,
      buildLiveUpdateGeneratingNotification(displayCharacterName),
    )
  }

  private fun handleGenerationFinish(extras: Bundle, startId: Int) {
    val taskId = requireTaskId(extras)
    check(extras.containsKey(EXTRA_OUTCOME)) { "Missing generation outcome extra" }
    check(extras.containsKey(EXTRA_STATUS_CODE)) { "Missing status code extra" }
    check(extras.containsKey(EXTRA_SHOW_COMPLETION_NOTIFICATION)) {
      "Missing show completion notification extra"
    }

    val outcome = requireNotNull(extras.getString(EXTRA_OUTCOME))
    require(outcome == OUTCOME_SUCCEEDED || outcome == OUTCOME_FAILED || outcome == OUTCOME_CANCELLED) {
      "Invalid generation outcome: $outcome"
    }
    val statusCode = extras.getInt(EXTRA_STATUS_CODE)
    val showCompletionNotification = extras.getBoolean(EXTRA_SHOW_COMPLETION_NOTIFICATION)

    val previousCharacterName = currentDisplayCharacterName()
    val wasTracked = activeTaskCharacters.containsKey(taskId)
    val finishedCharacterName = activeTaskCharacters.remove(taskId)
    if (!wasTracked) {
      Log.w(LOG_TAG, "Ignoring completion for unknown AI generation task: $taskId")
    }

    if (showCompletionNotification && outcome != OUTCOME_CANCELLED) {
      val resolvedAlertCharacter = finishedCharacterName ?: pendingCompletionAlert?.characterName
      pendingCompletionAlert =
        PendingCompletionAlert(
          success = outcome == OUTCOME_SUCCEEDED,
          statusCode = statusCode,
          characterName = resolvedAlertCharacter,
        )
    }

    if (activeTaskCharacters.isNotEmpty()) {
      val remainingCharacterName = currentDisplayCharacterName()
      if (previousCharacterName != remainingCharacterName) {
        outputTokens = 0L
        if (supportsLiveUpdates()) {
          notificationManager.notify(
            NOTIFICATION_ID,
            buildLiveUpdateGeneratingNotification(remainingCharacterName),
          )
        } else {
          notificationManager.notify(
            NOTIFICATION_ID,
            buildKeepAliveNotification(remainingCharacterName),
          )
        }
      }
      return
    }

    if (pendingCompletionAlert != null) {
      schedulePendingCompletionAlert()
    }

    scheduleGraceStop(startId)
  }

  private fun schedulePendingCompletionAlert() {
    cancelPendingCompletionTimer()
    val runnable = Runnable {
      pendingCompletionRunnable = null
      if (activeTaskCharacters.isNotEmpty()) {
        return@Runnable
      }
      val alert = pendingCompletionAlert ?: return@Runnable
      pendingCompletionAlert = null
      notifyCompletionNotification(alert.success, alert.statusCode, alert.characterName)
    }
    pendingCompletionRunnable = runnable
    mainHandler.postDelayed(runnable, COMPLETION_DEBOUNCE_MS)
  }

  private fun cancelPendingCompletionTimer() {
    pendingCompletionRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingCompletionRunnable = null
  }

  internal fun clearPendingCompletionAlert() {
    cancelPendingCompletionTimer()
    pendingCompletionAlert = null
  }

  private fun scheduleGraceStop(startId: Int) {
    cancelGraceStop()
    latestStartId = startId
    val runnable = Runnable {
      pendingGraceStopRunnable = null
      if (activeTaskCharacters.isNotEmpty()) {
        return@Runnable
      }
      clearPendingCompletionAlert()
      startedAtMs = 0L
      outputTokens = 0L
      stopForegroundAndSelf(latestStartId)
    }
    pendingGraceStopRunnable = runnable
    mainHandler.postDelayed(runnable, GRACE_PERIOD_MS)
  }

  private fun cancelGraceStop() {
    pendingGraceStopRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingGraceStopRunnable = null
  }

  private fun acquireOrRenewKeepAliveLocks() {
    try {
      val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
      if (powerManager != null) {
        val currentWakeLock =
          wakeLock ?: powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
          }
        wakeLock = currentWakeLock
        currentWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
      }
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Failed to acquire or renew AI generation wake lock", error)
    }

    try {
      val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
      if (wifiManager != null) {
        val currentWifiLock =
          wifiLock ?: createWifiLock(wifiManager).apply {
            setReferenceCounted(false)
          }
        wifiLock = currentWifiLock
        if (!currentWifiLock.isHeld) {
          currentWifiLock.acquire()
        }
      }
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Failed to acquire AI generation Wi-Fi lock", error)
    }
  }

  @Suppress("DEPRECATION")
  private fun createWifiLock(wifiManager: WifiManager): WifiManager.WifiLock {
    val mode =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
      } else {
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
      }
    return wifiManager.createWifiLock(mode, WIFI_LOCK_TAG)
  }

  private fun releaseKeepAliveLocks() {
    try {
      wakeLock?.let { lock ->
        if (lock.isHeld) {
          lock.release()
        }
      }
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Failed to release AI generation wake lock", error)
    } finally {
      wakeLock = null
    }

    try {
      wifiLock?.let { lock ->
        if (lock.isHeld) {
          lock.release()
        }
      }
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Failed to release AI generation Wi-Fi lock", error)
    } finally {
      wifiLock = null
    }
  }

  private fun requireTaskId(extras: Bundle): String {
    val taskId = requireNotNull(extras.getString(EXTRA_TASK_ID)).trim()
    require(taskId.isNotEmpty()) { "Missing generation task id extra" }
    return taskId
  }

  private fun stopForegroundAndSelf(startId: Int) {
    releaseKeepAliveLocks()
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelfResult(startId)
  }

  private fun notifyCompletionNotification(
    success: Boolean,
    statusCode: Int,
    characterName: String?,
  ) {
    if (AndroidAppPresence.isForegroundInteractive()) {
      return
    }

    AndroidAiGenerationNotifier.postCompletionAlert(
      this,
      if (success) {
        buildCompletionSuccessNotification(characterName)
      } else {
        buildCompletionFailureNotification(statusCode, characterName)
      },
    )
  }

  private fun startForegroundCompat(notification: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
      return
    }

    startForeground(NOTIFICATION_ID, notification)
  }

  private fun buildKeepAliveNotification(characterName: String?): Notification {
    val compactName = truncateDisplayName(characterName, LIVE_ISLAND_MAX_NAME_UNITS)
    val title =
      if (compactName != null) {
        getString(R.string.notification_ai_keepalive_title_with_char, compactName)
      } else {
        getString(R.string.notification_ai_keepalive_title)
      }
    return NotificationCompat.Builder(this, AndroidAiGenerationNotifier.KEEPALIVE_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle(title)
      .setContentText(getString(R.string.notification_ai_keepalive_body))
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setOnlyAlertOnce(true)
      .setSilent(true)
      .setOngoing(true)
      .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(this))
      .build()
  }

  private fun buildLiveUpdateGeneratingNotification(characterName: String?): Notification {
    val pointColor = 0xFFECB7FF.toInt()
    val segmentColor = 0xFF86F7FA.toInt()

    val progressStyle =
      ProgressStyle()
        .setProgressIndeterminate(true)
        .setProgressPoints(
          listOf(
            ProgressStyle.Point(25).setColor(pointColor),
            ProgressStyle.Point(50).setColor(pointColor),
            ProgressStyle.Point(75).setColor(pointColor),
            ProgressStyle.Point(100).setColor(pointColor),
          ),
        )
        .setProgressSegments(
          listOf(
            ProgressStyle.Segment(25).setColor(segmentColor),
            ProgressStyle.Segment(25).setColor(segmentColor),
            ProgressStyle.Segment(25).setColor(segmentColor),
            ProgressStyle.Segment(25).setColor(segmentColor),
          ),
        )
        .setProgressTrackerIcon(IconCompat.createWithResource(this, R.drawable.ic_launcher_foreground))

    val compactName = truncateDisplayName(characterName, LIVE_ISLAND_MAX_NAME_UNITS)
    val title =
      if (compactName != null) {
        getString(R.string.notification_ai_live_title_with_char, compactName)
      } else {
        getString(R.string.notification_ai_live_title)
      }
    val body =
      if (compactName != null) {
        getString(R.string.notification_ai_live_body_with_char, outputTokens)
      } else {
        getString(R.string.notification_ai_live_body, outputTokens)
      }

    return NotificationCompat.Builder(this, AndroidAiGenerationNotifier.LIVE_UPDATE_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle(title)
      .setContentText(body)
      .setShortCriticalText(getString(R.string.notification_ai_live_short))
      .setStyle(progressStyle)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setPriority(NotificationCompat.PRIORITY_DEFAULT)
      .setOnlyAlertOnce(true)
      .setSilent(true)
      .setOngoing(true)
      .setRequestPromotedOngoing(true)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .setWhen(startedAtMs)
      .setUsesChronometer(true)
      .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(this))
      .build()
  }

  private fun buildCompletionSuccessNotification(characterName: String?): Notification {
    val alertName = truncateDisplayName(characterName, COMPLETION_ALERT_MAX_NAME_UNITS)
    val title =
      if (alertName != null) {
        getString(R.string.notification_ai_done_title_with_char, alertName)
      } else {
        getString(R.string.notification_ai_done_title)
      }
    return NotificationCompat.Builder(this, AndroidAiGenerationNotifier.COMPLETION_ALERT_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle(title)
      .setContentText(getString(R.string.notification_ai_done_body))
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setDefaults(NotificationCompat.DEFAULT_ALL)
      .setOngoing(false)
      .setOnlyAlertOnce(false)
      .setAutoCancel(true)
      .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(this))
      .build()
  }

  private fun buildCompletionFailureNotification(
    statusCode: Int,
    characterName: String?,
  ): Notification {
    val alertName = truncateDisplayName(characterName, COMPLETION_ALERT_MAX_NAME_UNITS)
    val title =
      if (alertName != null) {
        getString(R.string.notification_ai_failed_title_with_char, alertName)
      } else {
        getString(R.string.notification_ai_failed_title)
      }
    val body =
      if (statusCode > 0) {
        getString(R.string.notification_ai_failed_body_with_code, statusCode)
      } else {
        getString(R.string.notification_ai_failed_body)
      }

    return NotificationCompat.Builder(this, AndroidAiGenerationNotifier.COMPLETION_ALERT_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle(title)
      .setContentText(body)
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setDefaults(NotificationCompat.DEFAULT_ALL)
      .setOngoing(false)
      .setOnlyAlertOnce(false)
      .setAutoCancel(true)
      .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(this))
      .build()
  }

  private fun normalizeCharacterName(raw: String?): String? {
    val normalized = raw?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    return normalized.ifEmpty { null }
  }

  private fun truncateDisplayName(raw: String?, maxUnits: Int): String? {
    val name = normalizeCharacterName(raw) ?: return null
    var units = 0
    val builder = StringBuilder()
    var index = 0
    while (index < name.length) {
      val codePoint = name.codePointAt(index)
      val charCount = Character.charCount(codePoint)
      val width = if (codePoint <= 0x007F) 1 else 2
      if (units + width > maxUnits) {
        builder.append('…')
        return builder.toString()
      }
      builder.appendCodePoint(codePoint)
      units += width
      index += charCount
    }
    return name
  }

  companion object {
    private const val LOG_TAG = "TauriTavernAI"
    private const val WAKE_LOCK_TAG = "TauriTavern:AiGenerationKeepAlive"
    private const val WIFI_LOCK_TAG = "TauriTavern:AiGenerationWifiKeepAlive"
    private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
    private const val GRACE_PERIOD_MS = 25_000L
    private const val COMPLETION_DEBOUNCE_MS = 2_500L
    private const val LIVE_ISLAND_MAX_NAME_UNITS = 12
    private const val COMPLETION_ALERT_MAX_NAME_UNITS = 28

    @Volatile
    private var activeInstance: AiGenerationForegroundService? = null

    internal fun cancelPendingCompletionAlert() {
      val instance = activeInstance ?: return
      if (Looper.myLooper() == Looper.getMainLooper()) {
        instance.clearPendingCompletionAlert()
      } else {
        instance.mainHandler.post { instance.clearPendingCompletionAlert() }
      }
    }

    const val ACTION_GENERATION_START = "com.tauritavern.client.action.AI_GENERATION_START"
    const val ACTION_GENERATION_PROGRESS = "com.tauritavern.client.action.AI_GENERATION_PROGRESS"
    const val ACTION_GENERATION_FINISH = "com.tauritavern.client.action.AI_GENERATION_FINISH"

    const val EXTRA_TASK_ID = "com.tauritavern.client.extra.TASK_ID"
    const val EXTRA_CHARACTER_NAME = "com.tauritavern.client.extra.CHARACTER_NAME"
    const val EXTRA_OUTPUT_TOKENS = "com.tauritavern.client.extra.OUTPUT_TOKENS"
    const val EXTRA_IS_MAIN_GENERATION = "com.tauritavern.client.extra.IS_MAIN_GENERATION"
    const val EXTRA_OUTCOME = "com.tauritavern.client.extra.OUTCOME"
    const val EXTRA_STATUS_CODE = "com.tauritavern.client.extra.STATUS_CODE"
    const val EXTRA_SHOW_COMPLETION_NOTIFICATION =
      "com.tauritavern.client.extra.SHOW_COMPLETION_NOTIFICATION"

    const val OUTCOME_SUCCEEDED = "succeeded"
    const val OUTCOME_FAILED = "failed"
    const val OUTCOME_CANCELLED = "cancelled"

    const val NOTIFICATION_ID = 42000
    const val COMPLETION_NOTIFICATION_ID = 42001
  }
}
