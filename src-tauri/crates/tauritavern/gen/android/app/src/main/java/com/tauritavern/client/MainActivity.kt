package com.tauritavern.client

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ActionMode
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebChromeClient
import org.json.JSONTokener
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : TauriActivity(), AndroidWebFullscreenHost {
  private var webView: WebView? = null
  private val mainHandler = Handler(Looper.getMainLooper())
  private val backgroundExecutor: ExecutorService =
    Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "tauritavern-main-bg").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
  private var isActivityDestroyed: Boolean = false
  private val backNavigationController: AndroidBackNavigationController by lazy {
    AndroidBackNavigationController(
      webViewProvider = { webView },
      consumeNativeBack = { webFullscreenController.hide() },
      exitApp = { finish() },
    )
  }
  private val aiGenerationNotifier: AndroidAiGenerationNotifier by lazy {
    AndroidAiGenerationNotifier(applicationContext)
  }
  private val aiGenerationJsBridge: AndroidAiGenerationJsBridge by lazy {
    AndroidAiGenerationJsBridge(mainHandler, aiGenerationNotifier)
  }
  private val systemUiJsBridge: AndroidSystemUiJsBridge by lazy {
    AndroidSystemUiJsBridge(mainHandler, windowLayout)
  }
  private val readinessPoller: WebViewReadinessPoller by lazy {
    WebViewReadinessPoller(webViewProvider = { webView }, isDestroyed = { isActivityDestroyed })
  }

  val windowLayout: AndroidWindowLayout by lazy {
    AndroidWindowLayout(
      window = window,
      resources = resources,
      contentRootProvider = { window.decorView.findViewById(android.R.id.content) },
      webViewProvider = { webView },
    )
  }
  private val webFullscreenController: AndroidWebFullscreenController by lazy {
    AndroidWebFullscreenController(
      contentRootProvider = { window.decorView.findViewById<ViewGroup>(android.R.id.content) },
      windowLayout = windowLayout,
    )
  }
  private val webViewResumeCover: AndroidWebViewResumeCover by lazy {
    AndroidWebViewResumeCover(
      window = window,
      contentRootProvider = { window.decorView.findViewById<ViewGroup>(android.R.id.content) },
      webViewProvider = { webView },
      isWebFullscreenActive = { webFullscreenController.isShowing() },
      mainHandler = mainHandler,
    )
  }

  val sharedUris = SharedUriRegistry()

  private val shareIntentParser: ShareIntentParser by lazy {
    ShareIntentParser(contentResolver = contentResolver, sharedUris = sharedUris)
  }

  private val sharePayloadDispatcher: SharePayloadDispatcher by lazy {
    SharePayloadDispatcher(
      webViewProvider = { webView },
      isDestroyed = { isActivityDestroyed },
      mainHandler = mainHandler,
      readinessPoller = readinessPoller,
    )
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    backNavigationController.register(onBackPressedDispatcher, this)
    aiGenerationNotifier.acknowledgeCompletionNotification()
    windowLayout.onCreate()
    captureShareIntent(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    aiGenerationNotifier.acknowledgeCompletionNotification()
    captureShareIntent(intent)
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    windowLayout.onConfigurationChanged()
    webViewResumeCover.onConfigurationChanged()
  }

  override fun onWebViewCreate(webView: WebView) {
    this.webView = webView
    webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    webView.addJavascriptInterface(aiGenerationJsBridge, AndroidAiGenerationJsBridge.INTERFACE_NAME)
    webView.addJavascriptInterface(systemUiJsBridge, AndroidSystemUiJsBridge.INTERFACE_NAME)
    windowLayout.onWebViewAvailable()
    sharePayloadDispatcher.requestDispatch()
  }

  override fun onActionModeStarted(mode: ActionMode?) {
    super.onActionModeStarted(mode)
    val actionMode = mode ?: return
    if (actionMode.type != ActionMode.TYPE_FLOATING) {
      return
    }

    val menu = actionMode.menu ?: return
    if (menu.findItem(MENU_ID_BROWSER_SEARCH) == null) {
      menu
        .add(Menu.NONE, MENU_ID_BROWSER_SEARCH, MENU_ORDER_BROWSER_SEARCH, getString(R.string.action_mode_browser_search))
        .setOnMenuItemClickListener {
          handleSelectionLookup(actionMode) { text ->
            "https://www.bing.com/search?q=${Uri.encode(text)}"
          }
          true
        }
    }
    if (menu.findItem(MENU_ID_ZDIC_LOOKUP) == null) {
      menu
        .add(Menu.NONE, MENU_ID_ZDIC_LOOKUP, MENU_ORDER_ZDIC_LOOKUP, getString(R.string.action_mode_zdic_lookup))
        .setOnMenuItemClickListener {
          handleSelectionLookup(actionMode) { text ->
            "https://www.zdic.net/hans/${Uri.encode(text)}"
          }
          true
        }
    }
  }

  override fun onResume() {
    super.onResume()
    acknowledgeCompletionNotificationIfForeground(
      AndroidAppPresence.setActivityResumed(true),
    )
    windowLayout.onResume()
    webViewResumeCover.onResume()
    sharePayloadDispatcher.requestDispatch()
  }

  override fun onPause() {
    AndroidAppPresence.setActivityResumed(false)
    webViewResumeCover.onPause()
    super.onPause()
  }

  override fun onStop() {
    super.onStop()
    webViewResumeCover.onStop()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    acknowledgeCompletionNotificationIfForeground(
      AndroidAppPresence.setWindowFocused(hasFocus),
    )
  }

  override fun showWebFullscreenView(
    view: View,
    callback: WebChromeClient.CustomViewCallback,
  ): Boolean {
    webViewResumeCover.dismissImmediately()
    return webFullscreenController.show(view, callback)
  }

  override fun hideWebFullscreenView(): Boolean = webFullscreenController.hide()

  override fun onDestroy() {
    isActivityDestroyed = true
    webViewResumeCover.onDestroy()
    mainHandler.removeCallbacksAndMessages(null)
    backgroundExecutor.shutdownNow()
    super.onDestroy()
  }

  private fun acknowledgeCompletionNotificationIfForeground(enteredForegroundInteractive: Boolean) {
    if (enteredForegroundInteractive) {
      aiGenerationNotifier.acknowledgeCompletionNotification()
    }
  }

  private fun captureShareIntent(intent: Intent?) {
    val incomingIntent = intent ?: return
    if (!shareIntentParser.canHandle(incomingIntent)) {
      return
    }

    runOnBackground {
      val payloads = shareIntentParser.parse(Intent(incomingIntent))
      if (payloads.isEmpty()) {
        return@runOnBackground
      }

      mainHandler.post {
        if (isActivityDestroyed) {
          return@post
        }
        sharePayloadDispatcher.enqueue(payloads)
      }
    }
  }

  private fun handleSelectionLookup(actionMode: ActionMode, urlBuilder: (String) -> String) {
    val currentWebView = webView
    if (currentWebView == null) {
      actionMode.finish()
      return
    }

    currentWebView.evaluateJavascript("window.getSelection ? window.getSelection().toString() : ''") { rawResult ->
      try {
        val selectedText = decodeSelectionText(rawResult)
        if (selectedText.isNotEmpty()) {
          openExternalBrowser(urlBuilder(selectedText))
        }
      } finally {
        actionMode.finish()
      }
    }
  }

  private fun decodeSelectionText(rawJsResult: String?): String {
    if (rawJsResult.isNullOrBlank() || rawJsResult == "null") {
      return ""
    }
    return try {
      val parsed = JSONTokener(rawJsResult).nextValue()
      (parsed as? String)?.trim().orEmpty()
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Failed to decode WebView selection text", error)
      ""
    }
  }

  private fun openExternalBrowser(url: String) {
    try {
      val browserIntent =
        Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
          addCategory(Intent.CATEGORY_BROWSABLE)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      startActivity(browserIntent)
    } catch (error: ActivityNotFoundException) {
      Log.w(LOG_TAG, "No external browser available to open URL: $url", error)
    }
  }

  private fun runOnBackground(task: () -> Unit) {
    try {
      backgroundExecutor.execute(task)
    } catch (_: RejectedExecutionException) {
      // Activity is shutting down.
    }
  }

  companion object {
    private const val LOG_TAG = "TauriTavernMain"
    private const val MENU_ID_BROWSER_SEARCH = 0x54540001
    private const val MENU_ID_ZDIC_LOOKUP = 0x54540002
    private const val MENU_ORDER_BROWSER_SEARCH = Menu.CATEGORY_SECONDARY + 1
    private const val MENU_ORDER_ZDIC_LOOKUP = Menu.CATEGORY_SECONDARY + 2
  }
}
