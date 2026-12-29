package com.tauritavern.client

import android.os.Build
import android.os.Handler
import android.webkit.JavascriptInterface

class AndroidAiGenerationJsBridge(
  private val mainHandler: Handler,
  private val notifier: AndroidAiGenerationNotifier,
) {
  @JavascriptInterface
  fun onGenerationProgress(outputTokens: Long) {
    mainHandler.post { notifier.onGenerationProgress(outputTokens, null) }
  }

  @JavascriptInterface
  fun onGenerationProgressForMode(outputTokens: Long, isMainGeneration: Boolean) {
    mainHandler.post { notifier.onGenerationProgress(outputTokens, isMainGeneration) }
  }

  @JavascriptInterface
  fun supportsLiveUpdates(): Boolean {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
  }

  @JavascriptInterface
  fun supportsNativeCompletion(): Boolean {
    return true
  }

  @JavascriptInterface
  fun triggerTestNotification(delaySeconds: Int) {
    mainHandler.post { notifier.triggerTestNotification(delaySeconds) }
  }

  companion object {
    const val INTERFACE_NAME = "TauriTavernAndroidAiBridge"
  }
}
