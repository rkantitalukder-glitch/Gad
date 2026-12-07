package com.example.engine

import android.annotation.SuppressLint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

data class ProfileHandles(
  val cookieManager: CookieManager,
  val webStorage: WebStorage,
  val isIsolatedProfile: Boolean,
)

object WebViewProfileHelper {

  private const val CHROME_MOBILE_FALLBACK_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

  @SuppressLint("SetJavaScriptEnabled")
  fun configureTargetWebView(webView: WebView, profileName: String): ProfileHandles {
    var isolated = false
    var profileCookieManager: CookieManager? = null
    var profileWebStorage: WebStorage? = null

    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
      runCatching {
        val profile = ProfileStore.getInstance().getOrCreateProfile(profileName)
        WebViewCompat.setProfile(webView, profileName)
        profileCookieManager = profile.cookieManager
        profileWebStorage = profile.webStorage
        isolated = true
      }
    }

    val cookieManager = profileCookieManager ?: CookieManager.getInstance()
    val webStorage = profileWebStorage ?: WebStorage.getInstance()

    cookieManager.setAcceptCookie(true)
    cookieManager.setAcceptThirdPartyCookies(webView, true)

    webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    webView.isVerticalScrollBarEnabled = true
    webView.isHorizontalScrollBarEnabled = false
    webView.setInitialScale(0)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true

      // STEP 3: Disable all WebView zooming and fit content cleanly inside pane width
      setSupportZoom(false)
      builtInZoomControls = false
      displayZoomControls = false
      useWideViewPort = true
      loadWithOverviewMode = true
      layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING

      javaScriptCanOpenWindowsAutomatically = true
      setSupportMultipleWindows(false)
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      cacheMode = WebSettings.LOAD_DEFAULT
      mediaPlaybackRequiresUserGesture = false
      allowContentAccess = true
      allowFileAccess = false

      val baseUa = userAgentString ?: CHROME_MOBILE_FALLBACK_UA
      val cleanedUa = baseUa
        .replace("; wv", "", ignoreCase = true)
        .replace("Version/4.0 ", "", ignoreCase = true)
        .trim()
      userAgentString = if (cleanedUa.contains("Chrome/")) cleanedUa else CHROME_MOBILE_FALLBACK_UA
    }

    return ProfileHandles(
      cookieManager = cookieManager,
      webStorage = webStorage,
      isIsolatedProfile = isolated,
    )
  }

  @SuppressLint("SetJavaScriptEnabled")
  fun configureEngineWebView(webView: WebView) {
    // Headless JS engine never needs hardware GPU surfaces/rendernodes
    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }
    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true
      allowFileAccess = false
      allowContentAccess = false
      setSupportZoom(false)
      builtInZoomControls = false
      displayZoomControls = false
    }
  }

  fun getCookiesForDetails(handles: ProfileHandles, detailsJson: String): JSONArray {
    val details = runCatching { JSONObject(detailsJson) }.getOrDefault(JSONObject())
    val requestedDomain = details.optString("domain", "").trim().trimStart('.').lowercase()
    val requestedUrl = details.optString("url", "").trim()

    val domainsToCheck = if (requestedUrl.isNotBlank()) {
      listOf(requestedUrl)
    } else if (requestedDomain.isNotBlank()) {
      listOf("https://$requestedDomain/", "https://www.$requestedDomain/")
    } else {
      listOf(
        "https://www.meta.ai/",
        "https://meta.ai/",
        "https://auth.meta.com/",
        "https://accountscenter.meta.com/",
        "https://www.meta.com/",
        "https://muse.ai/",
        "https://www.facebook.com/",
        "https://m.facebook.com/",
      )
    }

    val seen = HashSet<String>()
    val out = JSONArray()

    for (targetUrl in domainsToCheck) {
      val host = runCatching { java.net.URI(targetUrl).host ?: requestedDomain }
        .getOrDefault(requestedDomain)
        .ifBlank { "meta.ai" }
      val raw = runCatching { handles.cookieManager.getCookie(targetUrl) }.getOrNull() ?: continue
      for (part in raw.split(';')) {
        val trimmed = part.trim()
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx <= 0) continue
        val name = trimmed.substring(0, eqIdx).trim()
        val value = trimmed.substring(eqIdx + 1).trim()
        val dedup = "$name|$host"
        if (!seen.add(dedup)) continue
        out.put(
          JSONObject().apply {
            put("name", name)
            put("value", value)
            put("domain", host)
            put("path", "/")
            put("secure", targetUrl.startsWith("https://"))
          }
        )
      }
    }
    return out
  }

  fun removeCookie(handles: ProfileHandles, detailsJson: String): JSONObject? {
    val details = runCatching { JSONObject(detailsJson) }.getOrDefault(JSONObject())
    val url = details.optString("url", "")
    val name = details.optString("name", "")
    if (url.isBlank() || name.isBlank()) return null

    val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
    handles.cookieManager.setCookie(
      url,
      "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
    )
    if (host.isNotBlank()) {
      val parts = host.split('.')
      if (parts.size >= 2) {
        val rootDomain = "." + parts.takeLast(2).joinToString(".")
        handles.cookieManager.setCookie(
          url,
          "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Domain=$rootDomain"
        )
      }
    }
    handles.cookieManager.flush()
    return JSONObject().apply {
      put("url", url)
      put("name", name)
    }
  }

  fun clearAllSessionData(webView: WebView, handles: ProfileHandles, includeDiskCache: Boolean = false) {
    handles.cookieManager.removeAllCookies(null)
    handles.cookieManager.flush()
    handles.webStorage.deleteAllData()
    webView.clearCache(includeDiskCache)
    webView.clearFormData()
    webView.clearHistory()
  }

  fun clearAllSessionDataAsync(
    webView: WebView,
    handles: ProfileHandles,
    includeDiskCache: Boolean = false,
    onDone: () -> Unit,
  ) {
    val handler = Handler(Looper.getMainLooper())
    val finished = AtomicBoolean(false)
    fun finishOnce() {
      if (finished.compareAndSet(false, true)) {
        handler.post { onDone() }
      }
    }

    handler.postDelayed({ finishOnce() }, 650L)

    runCatching {
      handles.webStorage.deleteAllData()
      webView.clearCache(includeDiskCache)
      webView.clearFormData()
      webView.clearHistory()
      handles.cookieManager.removeAllCookies {
        runCatching { handles.cookieManager.flush() }
        finishOnce()
      }
    }.onFailure {
      finishOnce()
    }
  }
}
