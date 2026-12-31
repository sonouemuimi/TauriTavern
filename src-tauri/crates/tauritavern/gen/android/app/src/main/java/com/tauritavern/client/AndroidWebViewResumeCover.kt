package com.tauritavern.client

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Prevents the brief theme-color flash when returning to the app after Android/Chromium
 * evicts WebView GPU tiles in the background.
 *
 * Lifecycle contract:
 * - Capture in [onPause] while the window Surface is still alive, delivering PixelCopy
 *   callbacks on a dedicated background [HandlerThread].
 * - Attach the non-interactive [ImageView] cover only in [onStop] (never in [onPause]),
 *   so freeform windows, dialogs, and canceled swipe-home gestures keep live updates intact.
 * - Keep the underlying [WebView] [View.VISIBLE] so Chromium actively re-rasterizes tiles
 *   on resume, then fade out after PreDraw + VisualStateCallback (+ tile buffer for longer
 *   background stays), bounded by a hard timeout.
 */
class AndroidWebViewResumeCover(
  private val window: Window,
  private val contentRootProvider: () -> ViewGroup?,
  private val webViewProvider: () -> WebView?,
  private val isWebFullscreenActive: () -> Boolean,
  private val mainHandler: Handler,
) {
  private data class CapturedSnapshot(
    val bitmap: Bitmap,
    val decorWidth: Int,
    val decorHeight: Int,
    val webViewWidth: Int,
    val webViewHeight: Int,
    val leftMargin: Int,
    val topMargin: Int,
  )

  private val pixelCopyThread =
    HandlerThread("tauritavern-resume-cover").apply { start() }
  private val pixelCopyHandler = Handler(pixelCopyThread.looper)

  private var isDestroyed: Boolean = false
  private var isResumed: Boolean = false
  private var isStopped: Boolean = false
  private var stoppedAtMs: Long = 0L
  private var cycleToken: Long = 0L
  private var pendingCaptureToken: Long = 0L

  private var cachedSnapshot: CapturedSnapshot? = null
  private var coverView: ImageView? = null
  private var isCoverVisible: Boolean = false

  private var pendingDismissRunnable: Runnable? = null
  private var hardTimeoutRunnable: Runnable? = null
  private var activePreDrawWebView: WebView? = null
  private var activePreDrawListener: ViewTreeObserver.OnPreDrawListener? = null

  fun onPause() {
    if (isDestroyed) {
      return
    }
    isResumed = false
    cancelPendingDismissWork()

    // If a fully opaque cover from a rapid background/foreground bounce is still mounted,
    // keep it rather than capturing the cover itself. If it was already fading out, drop it
    // cleanly so we capture the fresh visible page.
    val existingCover = coverView
    if (isCoverVisible && existingCover != null && cachedSnapshot?.bitmap?.isRecycled == false) {
      existingCover.animate().cancel()
      if (existingCover.alpha >= 0.99f) {
        existingCover.alpha = 1f
        return
      }
      clearCoverAndRecycleSnapshot()
    }

    if (isWebFullscreenActive()) {
      clearCoverAndRecycleSnapshot()
      return
    }

    val webView = webViewProvider()
    val decor = window.decorView
    if (
      webView == null ||
      !webView.isShown ||
      !webView.isAttachedToWindow ||
      webView.windowToken == null ||
      !decor.isAttachedToWindow ||
      decor.windowToken == null ||
      decor.width <= 0 ||
      decor.height <= 0 ||
      webView.width <= 0 ||
      webView.height <= 0
    ) {
      clearCoverAndRecycleSnapshot()
      return
    }

    val location = IntArray(2)
    webView.getLocationInWindow(location)
    val left = location[0].coerceIn(0, decor.width)
    val top = location[1].coerceIn(0, decor.height)
    val right = (location[0] + webView.width).coerceIn(left, decor.width)
    val bottom = (location[1] + webView.height).coerceIn(top, decor.height)
    val copyWidth = right - left
    val copyHeight = bottom - top
    if (copyWidth <= 0 || copyHeight <= 0) {
      clearCoverAndRecycleSnapshot()
      return
    }

    val layoutParams = webView.layoutParams as? ViewGroup.MarginLayoutParams
    val leftMargin = layoutParams?.leftMargin ?: 0
    val topMargin = layoutParams?.topMargin ?: 0
    val decorWidth = decor.width
    val decorHeight = decor.height
    val sourceRect = Rect(left, top, right, bottom)

    clearCoverAndRecycleSnapshot()
    val token = ++cycleToken
    pendingCaptureToken = token

    val bitmap =
      try {
        Bitmap.createBitmap(copyWidth, copyHeight, Bitmap.Config.ARGB_8888)
      } catch (error: Throwable) {
        Log.w(LOG_TAG, "Skipping resume cover capture: bitmap allocation failed", error)
        pendingCaptureToken = 0L
        return
      }

    try {
      PixelCopy.request(
        window,
        sourceRect,
        bitmap,
        { copyResult ->
          if (copyResult != PixelCopy.SUCCESS) {
            recycleQuietly(bitmap)
            mainHandler.post {
              if (pendingCaptureToken == token) {
                pendingCaptureToken = 0L
              }
            }
            return@request
          }

          mainHandler.post {
            if (isDestroyed || token != pendingCaptureToken || isResumed) {
              recycleQuietly(bitmap)
              return@post
            }

            pendingCaptureToken = 0L
            replaceCachedSnapshot(
              CapturedSnapshot(
                bitmap = bitmap,
                decorWidth = decorWidth,
                decorHeight = decorHeight,
                webViewWidth = copyWidth,
                webViewHeight = copyHeight,
                leftMargin = leftMargin,
                topMargin = topMargin,
              ),
            )
            if (isStopped && !isResumed) {
              attachCoverIfEligible()
            }
          }
        },
        pixelCopyHandler,
      )
    } catch (error: Exception) {
      Log.w(LOG_TAG, "Skipping resume cover capture: PixelCopy request failed", error)
      recycleQuietly(bitmap)
      pendingCaptureToken = 0L
    }
  }

  fun onStop() {
    if (isDestroyed) {
      return
    }
    isStopped = true
    stoppedAtMs = SystemClock.elapsedRealtime()
    attachCoverIfEligible()
  }

  fun onResume() {
    if (isDestroyed) {
      return
    }

    val wasStopped = isStopped
    val backgroundDurationMs =
      if (wasStopped && stoppedAtMs > 0L) {
        (SystemClock.elapsedRealtime() - stoppedAtMs).coerceAtLeast(0L)
      } else {
        0L
      }

    isResumed = true
    isStopped = false
    stoppedAtMs = 0L

    val token = ++cycleToken
    pendingCaptureToken = 0L

    val snapshot = cachedSnapshot
    val decor = window.decorView
    if (
      !wasStopped ||
      !isCoverVisible ||
      coverView == null ||
      snapshot == null ||
      snapshot.bitmap.isRecycled ||
      isWebFullscreenActive() ||
      decor.width != snapshot.decorWidth ||
      decor.height != snapshot.decorHeight
    ) {
      clearCoverAndRecycleSnapshot()
      return
    }

    val webView = webViewProvider()
    if (webView == null || !webView.isAttachedToWindow) {
      clearCoverAndRecycleSnapshot()
      return
    }

    scheduleCoverDismiss(token, webView, backgroundDurationMs)
  }

  fun onConfigurationChanged() {
    if (isDestroyed) {
      return
    }
    val snapshot = cachedSnapshot ?: return
    val decor = window.decorView
    if (decor.width != snapshot.decorWidth || decor.height != snapshot.decorHeight) {
      ++cycleToken
      pendingCaptureToken = 0L
      clearCoverAndRecycleSnapshot()
    }
  }

  fun dismissImmediately() {
    if (isDestroyed) {
      return
    }
    ++cycleToken
    pendingCaptureToken = 0L
    clearCoverAndRecycleSnapshot()
  }

  fun onDestroy() {
    isDestroyed = true
    isResumed = false
    isStopped = false
    ++cycleToken
    pendingCaptureToken = 0L
    clearCoverAndRecycleSnapshot()
    pixelCopyThread.quitSafely()
  }

  private fun attachCoverIfEligible() {
    if (isDestroyed || !isStopped || isResumed || isWebFullscreenActive()) {
      return
    }
    val snapshot = cachedSnapshot ?: return
    if (snapshot.bitmap.isRecycled) {
      cachedSnapshot = null
      return
    }

    val decor = window.decorView
    if (decor.width != snapshot.decorWidth || decor.height != snapshot.decorHeight) {
      clearCoverAndRecycleSnapshot()
      return
    }

    val webView = webViewProvider() ?: return
    val parent = (webView.parent as? ViewGroup) ?: contentRootProvider() ?: return

    detachCoverView()

    // Keep the WebView VISIBLE underneath so Chromium actively re-rasterizes tiles on resume.
    val imageView =
      ImageView(parent.context).apply {
        scaleType = ImageView.ScaleType.MATRIX
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        alpha = 1f
        setImageBitmap(snapshot.bitmap)
      }

    val layoutParams =
      FrameLayout.LayoutParams(snapshot.webViewWidth, snapshot.webViewHeight).apply {
        gravity = Gravity.TOP or Gravity.START
        leftMargin = snapshot.leftMargin
        topMargin = snapshot.topMargin
      }

    val webViewIndex = parent.indexOfChild(webView)
    if (webViewIndex >= 0) {
      parent.addView(imageView, webViewIndex + 1, layoutParams)
    } else {
      parent.addView(imageView, layoutParams)
    }

    coverView = imageView
    isCoverVisible = true
  }

  private fun scheduleCoverDismiss(
    token: Long,
    webView: WebView,
    backgroundDurationMs: Long,
  ) {
    cancelPendingDismissWork()

    val tileBufferMs =
      if (backgroundDurationMs >= SHORT_BACKGROUND_THRESHOLD_MS) {
        TILE_RASTER_BUFFER_MS
      } else {
        0L
      }

    // Hard timeout guarantees the UI can never remain stuck behind a static snapshot.
    val timeoutRunnable = Runnable {
      if (isDestroyed || token != cycleToken) {
        return@Runnable
      }
      beginFadeOutAndClear(token)
    }
    hardTimeoutRunnable = timeoutRunnable
    mainHandler.postDelayed(timeoutRunnable, HARD_MAX_COVER_MS)

    val preDrawListener =
      object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          removeActivePreDrawListener()
          if (isDestroyed || token != cycleToken) {
            return true
          }

          try {
            webView.postVisualStateCallback(
              token,
              object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                  if (isDestroyed || token != cycleToken) {
                    return
                  }
                  if (tileBufferMs <= 0L) {
                    beginFadeOutAndClear(token)
                    return
                  }
                  val dismissRunnable = Runnable {
                    if (isDestroyed || token != cycleToken) {
                      return@Runnable
                    }
                    beginFadeOutAndClear(token)
                  }
                  pendingDismissRunnable?.let { mainHandler.removeCallbacks(it) }
                  pendingDismissRunnable = dismissRunnable
                  mainHandler.postDelayed(dismissRunnable, tileBufferMs)
                }
              },
            )
          } catch (error: Exception) {
            Log.w(LOG_TAG, "postVisualStateCallback failed while dismissing resume cover", error)
            beginFadeOutAndClear(token)
          }
          return true
        }
      }

    activePreDrawWebView = webView
    activePreDrawListener = preDrawListener
    webView.viewTreeObserver.addOnPreDrawListener(preDrawListener)
    webView.invalidate()
  }

  private fun beginFadeOutAndClear(token: Long) {
    cancelPendingDismissWork()
    if (isDestroyed || token != cycleToken) {
      return
    }

    val view = coverView
    if (view == null || !isCoverVisible) {
      clearCoverAndRecycleSnapshot()
      return
    }

    view
      .animate()
      .alpha(0f)
      .setDuration(FADE_OUT_DURATION_MS)
      .withEndAction {
        if (token == cycleToken) {
          clearCoverAndRecycleSnapshot()
        }
      }
      .start()
  }

  private fun cancelPendingDismissWork() {
    pendingDismissRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingDismissRunnable = null
    hardTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
    hardTimeoutRunnable = null
    removeActivePreDrawListener()
  }

  private fun removeActivePreDrawListener() {
    val listener = activePreDrawListener
    val webView = activePreDrawWebView
    activePreDrawListener = null
    activePreDrawWebView = null
    if (listener != null && webView != null) {
      val observer = webView.viewTreeObserver
      if (observer.isAlive) {
        observer.removeOnPreDrawListener(listener)
      }
    }
  }

  private fun replaceCachedSnapshot(next: CapturedSnapshot) {
    val previous = cachedSnapshot
    if (previous != null) {
      detachCoverView()
      cachedSnapshot = null
      recycleQuietly(previous.bitmap)
    }
    cachedSnapshot = next
  }

  private fun clearCoverAndRecycleSnapshot() {
    cancelPendingDismissWork()
    detachCoverView()
    val previous = cachedSnapshot
    cachedSnapshot = null
    if (previous != null) {
      recycleQuietly(previous.bitmap)
    }
  }

  private fun detachCoverView() {
    val view = coverView
    isCoverVisible = false
    if (view != null) {
      view.animate().cancel()
      view.setImageDrawable(null)
      (view.parent as? ViewGroup)?.removeView(view)
      coverView = null
    }
  }

  private fun recycleQuietly(bitmap: Bitmap) {
    if (!bitmap.isRecycled) {
      bitmap.recycle()
    }
  }

  companion object {
    private const val LOG_TAG = "TauriTavernCover"
    private const val SHORT_BACKGROUND_THRESHOLD_MS = 2_000L
    private const val TILE_RASTER_BUFFER_MS = 170L
    private const val FADE_OUT_DURATION_MS = 90L
    private const val HARD_MAX_COVER_MS = 450L
  }
}
