package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.data.VaultStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class PaneViewModeOverride {
  AUTO,
  FORCE_TERMINAL,
  FORCE_BROWSER,
}

data class TerminalLogLine(
  val id: Long,
  val timestamp: String,
  val step: String,
  val message: String,
)

data class TabPaneState(
  val tabKey: String,
  val isEngineReady: Boolean = false,
  val isRunning: Boolean = false,
  val currentStep: String = "idle",
  val taskCount: Int = 0,
  val currentUrl: String = "about:blank",
  val pageTitle: String = "",
  val pageStatus: String = "complete",
  val viewOverride: PaneViewModeOverride = PaneViewModeOverride.AUTO,
  val logs: List<TerminalLogLine> = emptyList(),
  val lastError: String? = null,
  val webViewGeneration: Int = 0,
) {
  val isMuseBrowserPhase: Boolean
    get() {
      val s = currentStep.lowercase()
      val u = currentUrl.lowercase()
      if (s in setOf(
          "open_muse",
          "fill_muse_email",
          "click_continue_muse",
          "fill_muse_code",
          "handle_verification_and_selfie",
          "waitlist_check",
        )
      ) {
        return true
      }
      val isMetaOnlyStep = s.startsWith("open_meta") ||
        s.startsWith("open_2fa") ||
        s.startsWith("open_contact") ||
        s.startsWith("clear_") ||
        s.startsWith("save_") ||
        s.startsWith("cooling") ||
        s.startsWith("restarting") ||
        s.startsWith("reloading") ||
        s.startsWith("rate-limit") ||
        s.startsWith("recovering")
      return !isMetaOnlyStep && u.contains("muse.ai")
    }

  val shouldShowBrowser: Boolean
    get() = when (viewOverride) {
      PaneViewModeOverride.FORCE_BROWSER -> true
      PaneViewModeOverride.FORCE_TERMINAL -> false
      PaneViewModeOverride.AUTO -> isMuseBrowserPhase
    }
}

class TabAutomationSession(
  private val context: Context,
  override val tabKey: String,
  initialTabId: Int,
  private val profileName: String,
  private val vaultStorage: VaultStorage,
  private val extensionZipManager: ExtensionZipManager,
  private val extensionRuntimeHost: ExtensionRuntimeHost,
  private val onVaultUpdated: () -> Unit,
) : TargetTabHost {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val nextVirtualTabId = AtomicInteger(initialTabId)
  private val activeVirtualTabId = AtomicInteger(initialTabId)
  private val blockMediaRequests = AtomicBoolean(false)
  private val nextCommandId = AtomicInteger(1)
  private val nextLogId = AtomicInteger(1)

  private val pendingCommands = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
  private val pendingExecuteScripts = ConcurrentHashMap<String, String>() // callId -> engineBridgeCallId
  private val framePorts = ConcurrentHashMap<String, ExtensionRuntimeHost.FramePortEntry>()
  private val pendingFrameEvalReplies = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()

  private val _state = MutableStateFlow(TabPaneState(tabKey = tabKey))
  val state: StateFlow<TabPaneState> = _state.asStateFlow()

  @Volatile private var liveCurrentUrl: String = "about:blank"
  @Volatile private var livePageStatus: String = "complete"
  @Volatile private var livePageTitle: String = ""

  private val clickLock = Any()
  private var lastClickSig: String = ""
  private var lastClickAtMs: Long = 0L
  private var lastNativeTapAtMs: Long = 0L

  private var targetProfileHandles: ProfileHandles? = null
  private var targetWebViewInstance: WebView? = null
  private var engineWebViewInstance: WebView? = null
  private var docStartScriptHandler: ScriptHandler? = null

  private val assetLoader = WebViewAssetLoader.Builder()
    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
    .build()

  init {
    extensionRuntimeHost.registerTabHost(this)
    scope.launch {
      extensionZipManager.bundleVersion.collectLatest {
        mainHandler.post {
          targetWebViewInstance?.let { wv ->
            installOrRefreshDocumentStartScripts(wv)
          }
        }
      }
    }
  }

  private fun installOrRefreshDocumentStartScripts(wv: WebView) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    runCatching {
      docStartScriptHandler?.remove()
      docStartScriptHandler = null
      val bundle = extensionZipManager.buildDocumentStartScriptBundle()
      if (bundle.isNotBlank()) {
        docStartScriptHandler = WebViewCompat.addDocumentStartJavaScript(wv, bundle, setOf("*"))
      }
    }
  }

  @Synchronized
  fun getOrCreateTargetWebView(hostContext: Context): WebView {
    targetWebViewInstance?.let { return it }
    val wv = createTargetWebView(hostContext)
    targetWebViewInstance = wv
    initEngineIfNeeded(hostContext)
    return wv
  }

  @SuppressLint("JavascriptInterface")
  private fun createTargetWebView(hostContext: Context): WebView {
    val wv = WebView(hostContext)
    targetProfileHandles = WebViewProfileHelper.configureTargetWebView(wv, profileName)
    wv.addJavascriptInterface(TargetJsBridge(), "__MetaTargetBridge")

    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
      runCatching {
        WebViewCompat.addWebMessageListener(
          wv,
          "__metaExtPort",
          setOf("*"),
        ) { _, message: WebMessageCompat, _, _, replyProxy: JavaScriptReplyProxy ->
          val raw = message.data ?: return@addWebMessageListener
          val parsed = runCatching { JSONObject(raw) }.getOrNull()
          val kind = parsed?.optString("kind", "").orEmpty()
          if (kind == "tabMessageReply" || kind == "evalFnReply") {
            val cid = parsed?.optString("callId", "").orEmpty()
            if (cid.isNotBlank()) {
              pendingFrameEvalReplies.remove(cid)?.complete(parsed!!)
            }
          } else {
            extensionRuntimeHost.handleFrameWebMessage(
              tabHost = this@TabAutomationSession,
              frameRegistry = framePorts,
              rawMessage = raw,
              replyProxy = replyProxy,
            )
          }
        }
      }
    }

    installOrRefreshDocumentStartScripts(wv)

    wv.webChromeClient = object : WebChromeClient() {
      override fun onReceivedTitle(view: WebView?, title: String?) {
        val cleanTitle = title.orEmpty()
        livePageTitle = cleanTitle
        _state.update { it.copy(pageTitle = cleanTitle) }
      }

      override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
        result?.confirm()
        return true
      }

      override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
        result?.confirm()
        return true
      }

      override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult?,
      ): Boolean {
        result?.confirm(defaultValue ?: "")
        return true
      }
    }

    wv.webViewClient = object : WebViewClient() {
      override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
      ): WebResourceResponse? {
        val uri = request?.url ?: return null
        if (uri.host == "appassets.androidplatform.net") {
          val path = uri.path.orEmpty()
          if (path.startsWith("/ext/")) {
            val rest = path.removePrefix("/ext/")
            val slash = rest.indexOf('/')
            if (slash > 0) {
              val extId = rest.substring(0, slash)
              val rel = rest.substring(slash + 1)
              extensionZipManager.resolveExtensionAssetResponse(extId, rel)?.let { return it }
            }
          }
          return assetLoader.shouldInterceptRequest(uri)
        }
        if (blockMediaRequests.get()) {
          val path = uri.path?.lowercase().orEmpty()
          if (path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mp3")) {
            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
          }
        }
        return null
      }

      override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val url = request?.url?.toString().orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://") || url == "about:blank") {
          return false
        }
        return true
      }

      override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        val cleanUrl = url ?: "about:blank"
        framePorts.clear()
        // Flush any stale evaluateJavascript waiters from the outgoing document immediately
        val staleKeys = pendingExecuteScripts.keys.toList()
        for (k in staleKeys) {
          pendingExecuteScripts.remove(k)?.let { bid ->
            resolveEngineCall(bid, true, "[]")
          }
        }
        liveCurrentUrl = cleanUrl
        livePageStatus = "loading"
        _state.update { it.copy(currentUrl = cleanUrl, pageStatus = "loading") }
        dispatchTabUpdatedToEngine("loading", cleanUrl)
      }

      override fun onPageCommitVisible(view: WebView?, url: String?) {
        val cleanUrl = url ?: view?.url ?: return
        if (cleanUrl.isNotBlank() && cleanUrl != liveCurrentUrl) {
          liveCurrentUrl = cleanUrl
          _state.update { it.copy(currentUrl = cleanUrl) }
          dispatchTabUpdatedToEngine(livePageStatus, cleanUrl)
        }
      }

      override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        val cleanUrl = url ?: return
        if (cleanUrl.isNotBlank() && cleanUrl != liveCurrentUrl) {
          liveCurrentUrl = cleanUrl
          _state.update { it.copy(currentUrl = cleanUrl) }
          dispatchTabUpdatedToEngine(livePageStatus, cleanUrl)
        }
      }

      override fun onPageFinished(view: WebView?, url: String?) {
        val cleanUrl = url ?: view?.url ?: "about:blank"
        liveCurrentUrl = cleanUrl
        livePageStatus = "complete"
        _state.update { it.copy(currentUrl = cleanUrl, pageStatus = "complete") }
        dispatchTabUpdatedToEngine("complete", cleanUrl)
        if (view != null && (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://"))) {
          if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            injectExtensionsAndCaptcha(view, cleanUrl)
          }
        }
      }

      override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?,
      ) {
        if (request?.isForMainFrame == true) {
          val desc = error?.description?.toString().orEmpty()
          appendSystemLog("Network load issue: $desc")
        }
      }

      override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        appendSystemLog("WebView renderer restarted — recovering tab...")
        framePorts.clear()
        docStartScriptHandler = null
        mainHandler.post {
          val old = targetWebViewInstance
          if (old != null) {
            runCatching { old.destroy() }
          }
          targetWebViewInstance = null
          _state.update { it.copy(webViewGeneration = it.webViewGeneration + 1) }
        }
        return true
      }
    }

    wv.loadUrl("about:blank")
    return wv
  }

  @SuppressLint("JavascriptInterface")
  private fun initEngineIfNeeded(hostContext: Context) {
    if (engineWebViewInstance != null) return
    val engine = WebView(hostContext.applicationContext)
    WebViewProfileHelper.configureEngineWebView(engine)
    engine.addJavascriptInterface(EngineJsBridge(), "AndroidEngineBridge")

    engine.webChromeClient = object : WebChromeClient() {
      override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
        if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
          val msg = consoleMessage.message().orEmpty()
          if (msg.isNotBlank()) {
            appendSystemLog("[JS] $msg")
          }
        }
        return true
      }
    }

    engine.webViewClient = object : WebViewClient() {
      override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
      ): WebResourceResponse? {
        val uri = request?.url ?: return null
        return assetLoader.shouldInterceptRequest(uri)
      }
    }

    engineWebViewInstance = engine
    engine.loadUrl("https://appassets.androidplatform.net/assets/extension/engine.html")
  }

  private fun injectExtensionsAndCaptcha(webView: WebView, url: String) {
    val script = extensionZipManager.buildInjectionScriptForUrl(url)
    if (script.isBlank()) return
    mainHandler.post {
      runCatching {
        webView.evaluateJavascript(script, null)
      }
    }
  }

  fun toggleViewOverride() {
    _state.update { cur ->
      val next = when (cur.viewOverride) {
        PaneViewModeOverride.AUTO ->
          if (cur.shouldShowBrowser) PaneViewModeOverride.FORCE_TERMINAL else PaneViewModeOverride.FORCE_BROWSER
        PaneViewModeOverride.FORCE_TERMINAL -> PaneViewModeOverride.FORCE_BROWSER
        PaneViewModeOverride.FORCE_BROWSER -> PaneViewModeOverride.AUTO
      }
      cur.copy(viewOverride = next)
    }
  }

  fun resetViewToAuto() {
    _state.update { it.copy(viewOverride = PaneViewModeOverride.AUTO) }
  }

  fun startAutomation(password: String, countryCode: String) {
    scope.launch {
      _state.update { it.copy(lastError = null) }
      val resp = sendCommandToEngine(
        JSONObject().apply {
          put("action", "start")
          put("password", password)
          put("country", countryCode)
        }
      )
      val ok = resp.optBoolean("ok", false)
      if (!ok) {
        val err = resp.optString("error", "Failed to start $tabKey")
        _state.update { it.copy(lastError = err, isRunning = false) }
        appendSystemLog("Start error: $err")
      }
    }
  }

  fun stopAutomation() {
    scope.launch {
      sendCommandToEngine(JSONObject().apply { put("action", "stop") })
      _state.update { it.copy(isRunning = false, currentStep = "idle") }
    }
  }

  fun setCountry(countryCode: String) {
    scope.launch {
      sendCommandToEngine(
        JSONObject().apply {
          put("action", "setCountry")
          put("country", countryCode)
        }
      )
    }
  }

  fun reloadCurrentPage() {
    mainHandler.post {
      targetWebViewInstance?.reload()
    }
  }

  fun clearSessionNow() {
    mainHandler.post {
      val wv = targetWebViewInstance
      val handles = targetProfileHandles
      if (wv != null && handles != null) {
        WebViewProfileHelper.clearAllSessionDataAsync(wv, handles, includeDiskCache = false) {
          liveCurrentUrl = "about:blank"
          livePageStatus = "complete"
          _state.update { it.copy(currentUrl = "about:blank", pageStatus = "complete") }
          wv.loadUrl("about:blank")
        }
      }
    }
    appendSystemLog("Cleared isolated session cookies and storage.")
  }

  suspend fun exportXlsxFromEngine(): Result<Int> {
    val resp = sendCommandToEngine(JSONObject().apply { put("action", "downloadCredentials") })
    return if (resp.optBoolean("ok", false)) {
      Result.success(resp.optInt("count", vaultStorage.savedAccounts.value.size))
    } else {
      Result.failure(IllegalStateException(resp.optString("error", "Export failed")))
    }
  }

  private suspend fun sendCommandToEngine(payload: JSONObject): JSONObject {
    if (!_state.value.isEngineReady) {
      // Wait briefly for engine.html to finish loading
      var waited = 0
      while (!_state.value.isEngineReady && waited < 4000) {
        kotlinx.coroutines.delay(100)
        waited += 100
      }
    }
    val callId = "cmd_${nextCommandId.getAndIncrement()}"
    val deferred = CompletableDeferred<JSONObject>()
    pendingCommands[callId] = deferred

    val js = "if (window.__dispatchRuntimeCommand) { window.__dispatchRuntimeCommand(${JSONObject.quote(callId)}, $payload); }"
    mainHandler.post {
      engineWebViewInstance?.evaluateJavascript(js, null)
        ?: deferred.complete(JSONObject().put("ok", false).put("error", "Engine WebView unavailable"))
    }

    return withTimeoutOrNull(8000) { deferred.await() }
      ?: JSONObject().put("ok", false).put("error", "Engine command timeout").also {
        pendingCommands.remove(callId)
      }
  }

  private fun resolveEngineCall(
    bridgeId: String,
    ok: Boolean,
    resultJson: String,
    errorMsg: String = "",
  ) {
    val js = "if (window.__resolveAndroidCall) { window.__resolveAndroidCall(${JSONObject.quote(bridgeId)}, $ok, ${JSONObject.quote(resultJson)}, ${JSONObject.quote(errorMsg)}); }"
    mainHandler.post {
      engineWebViewInstance?.evaluateJavascript(js, null)
    }
  }

  private fun dispatchTabUpdatedToEngine(status: String, url: String) {
    val tabId = activeVirtualTabId.get()
    val changeInfo = JSONObject().apply {
      put("status", status)
      put("url", url)
    }
    val tabObj = buildTabJson(tabId)
    val js = "if (window.__dispatchTabUpdated) { window.__dispatchTabUpdated($tabId, $changeInfo, $tabObj); }"
    mainHandler.post {
      engineWebViewInstance?.evaluateJavascript(js, null)
    }
    extensionRuntimeHost.notifyTabUpdated(tabId, changeInfo.toString(), tabObj.toString())
  }

  private fun buildTabJson(tabId: Int = activeVirtualTabId.get()): JSONObject {
    return JSONObject().apply {
      put("id", tabId)
      put("url", liveCurrentUrl)
      put("status", livePageStatus)
      put("active", true)
      put("title", livePageTitle)
    }
  }

  // --- TargetTabHost implementation for imported Chrome extensions ---

  override fun getActiveTabId(): Int = activeVirtualTabId.get()

  override fun getTabJson(): JSONObject = buildTabJson()

  override fun getTargetWebView(): WebView? = targetWebViewInstance

  override fun sendTabMessageToFrames(
    extId: String,
    messageJson: String,
    frameId: String?,
    onReply: (Boolean, String) -> Unit,
  ) {
    val targets = if (!frameId.isNullOrBlank() && framePorts.containsKey(frameId)) {
      listOfNotNull(framePorts[frameId])
    } else {
      framePorts.values.toList()
    }
    if (targets.isEmpty()) {
      onReply(true, "null")
      return
    }
    val msgVal = runCatching { JSONObject("{\"v\":$messageJson}").get("v") }.getOrDefault(messageJson)
    scope.launch {
      val waiters = mutableListOf<CompletableDeferred<JSONObject>>()
      for (entry in targets) {
        val cid = "tm_${nextCommandId.getAndIncrement()}"
        val d = CompletableDeferred<JSONObject>()
        pendingFrameEvalReplies[cid] = d
        waiters.add(d)
        val pkt = JSONObject().apply {
          put("kind", "tabMessage")
          put("callId", cid)
          put("extId", extId)
          put("message", msgVal)
        }
        mainHandler.post {
          runCatching { entry.replyProxy.postMessage(pkt.toString()) }
            .onFailure { pendingFrameEvalReplies.remove(cid)?.complete(JSONObject()) }
        }
      }
      var finalJson = "null"
      withTimeoutOrNull(4000) {
        for (d in waiters) {
          val r = d.await()
          val candidate = r.optString("resultJson", "null")
          if (candidate != "null" && candidate.isNotBlank()) {
            finalJson = candidate
            break
          }
        }
      }
      onReply(true, finalJson)
    }
  }

  override fun executeExtensionScript(
    allFrames: Boolean,
    files: List<String>,
    fnSrc: String,
    argsJson: String,
    onDone: (String) -> Unit,
  ) {
    val wv = targetWebViewInstance
    if (wv == null) {
      onDone("[]")
      return
    }
    if (fnSrc.isNotBlank() && allFrames && framePorts.isNotEmpty()) {
      val argsArr = runCatching { JSONArray(argsJson) }.getOrDefault(JSONArray())
      scope.launch {
        val out = JSONArray()
        for ((idx, entry) in framePorts.values.withIndex()) {
          val cid = "ef_${nextCommandId.getAndIncrement()}"
          val d = CompletableDeferred<JSONObject>()
          pendingFrameEvalReplies[cid] = d
          val pkt = JSONObject().apply {
            put("kind", "evalFn")
            put("callId", cid)
            put("fnSrc", fnSrc)
            put("args", argsArr)
          }
          mainHandler.post {
            runCatching { entry.replyProxy.postMessage(pkt.toString()) }
              .onFailure { pendingFrameEvalReplies.remove(cid)?.complete(JSONObject()) }
          }
          val resObj = withTimeoutOrNull(3000) { d.await() }
          out.put(JSONObject().apply {
            put("frameId", if (entry.isTop) 0 else idx + 1)
            put("result", resObj?.opt("result") ?: JSONObject.NULL)
          })
        }
        onDone(out.toString())
      }
      return
    }
    onDone("[]")
  }

  override fun insertExtensionCss(
    allFrames: Boolean,
    files: List<String>,
    cssText: String,
    onDone: () -> Unit,
  ) {
    val wv = targetWebViewInstance
    if (wv != null && cssText.isNotBlank()) {
      val quoted = JSONObject.quote(cssText)
      mainHandler.post {
        wv.evaluateJavascript(
          "(function(){try{var s=document.createElement('style');s.textContent=$quoted;(document.head||document.documentElement).appendChild(s);}catch(e){}})();",
          null
        )
      }
    }
    onDone()
  }

  override fun updateTabUrl(url: String) {
    liveCurrentUrl = url
    livePageStatus = if (url == "about:blank") "complete" else "loading"
    mainHandler.post {
      _state.update { it.copy(currentUrl = url, pageStatus = livePageStatus) }
      targetWebViewInstance?.stopLoading()
      targetWebViewInstance?.loadUrl(url)
      dispatchTabUpdatedToEngine(livePageStatus, url)
    }
  }

  override fun createTabUrl(url: String): JSONObject {
    updateTabUrl(url)
    return buildTabJson()
  }

  override fun reloadTab() = reloadCurrentPage()

  override fun broadcastStorageChanged(extId: String, changesJson: String, area: String) {
    val changesObj = runCatching { JSONObject(changesJson) }.getOrDefault(JSONObject())
    val pkt = JSONObject().apply {
      put("kind", "storageChanged")
      put("extId", extId)
      put("area", area)
      put("changes", changesObj)
    }.toString()
    mainHandler.post {
      for (entry in framePorts.values) {
        runCatching { entry.replyProxy.postMessage(pkt) }
      }
    }
  }

  private fun appendSystemLog(msg: String) {
    val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
    appendLogEntry(ts, _state.value.currentStep, msg)
  }

  private fun appendLogEntry(timestamp: String, step: String, message: String) {
    val line = TerminalLogLine(
      id = nextLogId.getAndIncrement().toLong(),
      timestamp = timestamp,
      step = step,
      message = message,
    )
    _state.update { cur ->
      val updated = (cur.logs + line).takeLast(120)
      cur.copy(logs = updated)
    }
  }

  fun destroy() {
    extensionRuntimeHost.unregisterTabHost(tabKey)
    scope.cancel()
    framePorts.clear()
    mainHandler.post {
      runCatching { docStartScriptHandler?.remove() }
      docStartScriptHandler = null
      runCatching { engineWebViewInstance?.destroy() }
      runCatching { targetWebViewInstance?.destroy() }
      engineWebViewInstance = null
      targetWebViewInstance = null
    }
  }

  inner class TargetJsBridge {
    @JavascriptInterface
    fun onScriptResult(scriptCallId: String, resultsJson: String) {
      val engineBridgeId = pendingExecuteScripts.remove(scriptCallId) ?: return
      resolveEngineCall(engineBridgeId, true, resultsJson)
    }

    @JavascriptInterface
    fun recordClickCandidate(signature: String, normX: Double, normY: Double) {
      if (signature.isBlank() || normX <= 0.0 || normX >= 1.0 || normY <= 0.0 || normY >= 1.0) return
      val now = System.currentTimeMillis()
      val shouldNativeTap: Boolean
      synchronized(clickLock) {
        val repeated = signature == lastClickSig && (now - lastClickAtMs) in 180L..5000L
        val cooledDown = (now - lastNativeTapAtMs) > 650L
        shouldNativeTap = repeated && cooledDown
        lastClickSig = signature
        lastClickAtMs = now
        if (shouldNativeTap) {
          lastNativeTapAtMs = now
        }
      }
      if (shouldNativeTap) {
        mainHandler.postDelayed({
          val wv = targetWebViewInstance ?: return@postDelayed
          if (wv.width <= 0 || wv.height <= 0) return@postDelayed
          val px = (normX.toFloat() * wv.width.toFloat()).coerceIn(4f, wv.width - 4f)
          val py = (normY.toFloat() * wv.height.toFloat()).coerceIn(4f, wv.height - 4f)
          val downTime = SystemClock.uptimeMillis()
          val downEv = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
          val upEv = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, px, py, 0)
          runCatching {
            wv.dispatchTouchEvent(downEv)
            wv.dispatchTouchEvent(upEv)
          }
          downEv.recycle()
          upEv.recycle()
        }, 55L)
      }
    }
  }

  inner class EngineJsBridge {

    @JavascriptInterface
    fun onEngineReady() {
      _state.update { it.copy(isEngineReady = true) }
      appendSystemLog("Engine initialized (${if (targetProfileHandles?.isIsolatedProfile == true) "isolated profile $profileName" else "shared profile"}). Ready.")
    }

    @JavascriptInterface
    fun onCommandResponse(callId: String, respJson: String) {
      val deferred = pendingCommands.remove(callId) ?: return
      val obj = runCatching { JSONObject(respJson) }.getOrDefault(JSONObject())
      deferred.complete(obj)
    }

    @JavascriptInterface
    fun onRuntimeMessage(payloadJson: String) {
      val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
      when (obj.optString("type")) {
        "log" -> {
          val ts = obj.optString("timestamp", "")
          val msg = obj.optString("msg", obj.optString("message", ""))
          val st = obj.optJSONObject("state")
          val step = st?.optString("currentStep", _state.value.currentStep) ?: _state.value.currentStep
          if (st != null) {
            _state.update { cur ->
              cur.copy(
                isRunning = st.optBoolean("isRunning", cur.isRunning),
                currentStep = step,
                taskCount = st.optInt("taskCount", cur.taskCount),
              )
            }
          }
          if (msg.isNotBlank()) {
            appendLogEntry(ts.ifBlank { "--:--:--" }, step, msg)
          }
        }

        "step" -> {
          val stepName = obj.optString("name", "")
          if (stepName.isNotBlank()) {
            _state.update { it.copy(currentStep = stepName) }
          }
        }

        "count" -> {
          val count = obj.optInt("val", _state.value.taskCount)
          _state.update { it.copy(taskCount = count) }
        }

        "stateUpdate" -> {
          val st = obj.optJSONObject("state") ?: return
          _state.update { cur ->
            cur.copy(
              isRunning = st.optBoolean("isRunning", cur.isRunning),
              currentStep = st.optString("currentStep", cur.currentStep),
              taskCount = st.optInt("taskCount", cur.taskCount),
            )
          }
        }

        "credentialsUpdated" -> {
          vaultStorage.refreshSavedAccountsFlow()
          onVaultUpdated()
        }
      }
    }

    @JavascriptInterface
    fun httpRequest(
      bridgeId: String,
      url: String,
      method: String,
      headersJson: String,
      bodyStr: String?,
    ) {
      scope.launch {
        try {
          val res = vaultStorage.executeHttpRequest(url, method, headersJson, bodyStr)
          val json = JSONObject().apply {
            put("status", res.status)
            put("statusText", res.statusText)
            put("headers", res.headers)
            put("body", res.body)
          }
          resolveEngineCall(bridgeId, true, json.toString())
        } catch (t: Throwable) {
          resolveEngineCall(bridgeId, false, "", t.message ?: "HTTP request failed")
        }
      }
    }

    @JavascriptInterface
    fun storageGet(bridgeId: String, keysJson: String) {
      scope.launch {
        val arr = runCatching { JSONArray(keysJson) }.getOrDefault(JSONArray())
        val keys = buildList {
          for (i in 0 until arr.length()) {
            add(arr.optString(i))
          }
        }
        val res = vaultStorage.getStorageItems(tabKey, keys)
        resolveEngineCall(bridgeId, true, res.toString())
      }
    }

    @JavascriptInterface
    fun storageSet(bridgeId: String, itemsJson: String) {
      scope.launch {
        val obj = runCatching { JSONObject(itemsJson) }.getOrDefault(JSONObject())
        vaultStorage.setStorageItems(tabKey, obj)
        resolveEngineCall(bridgeId, true, "{}")
      }
    }

    @JavascriptInterface
    fun storageRemove(bridgeId: String, keysJson: String) {
      scope.launch {
        val arr = runCatching { JSONArray(keysJson) }.getOrDefault(JSONArray())
        val keys = buildList {
          for (i in 0 until arr.length()) {
            add(arr.optString(i))
          }
        }
        vaultStorage.removeStorageKeys(tabKey, keys)
        resolveEngineCall(bridgeId, true, "{}")
      }
    }

    @JavascriptInterface
    fun tabsGet(bridgeId: String, tabId: Int) {
      resolveEngineCall(bridgeId, true, buildTabJson(if (tabId > 0) tabId else activeVirtualTabId.get()).toString())
    }

    @JavascriptInterface
    fun tabsQuery(bridgeId: String, _queryJson: String) {
      val arr = JSONArray().apply { put(buildTabJson()) }
      resolveEngineCall(bridgeId, true, arr.toString())
    }

    @JavascriptInterface
    fun tabsUpdate(bridgeId: String, tabId: Int, updatePropsJson: String) {
      val props = runCatching { JSONObject(updatePropsJson) }.getOrDefault(JSONObject())
      val destUrl = props.optString("url", "")
      if (destUrl.isNotBlank()) {
        liveCurrentUrl = destUrl
        livePageStatus = if (destUrl == "about:blank") "complete" else "loading"
      }
      mainHandler.post {
        if (destUrl.isNotBlank()) {
          _state.update { it.copy(currentUrl = destUrl, pageStatus = livePageStatus) }
          targetWebViewInstance?.stopLoading()
          targetWebViewInstance?.loadUrl(destUrl)
          dispatchTabUpdatedToEngine(livePageStatus, destUrl)
        }
        resolveEngineCall(bridgeId, true, buildTabJson(if (tabId > 0) tabId else activeVirtualTabId.get()).toString())
      }
    }

    @JavascriptInterface
    fun tabsCreate(bridgeId: String, createPropsJson: String) {
      val props = runCatching { JSONObject(createPropsJson) }.getOrDefault(JSONObject())
      val destUrl = props.optString("url", "about:blank").ifBlank { "about:blank" }
      val newId = nextVirtualTabId.incrementAndGet()
      activeVirtualTabId.set(newId)
      liveCurrentUrl = destUrl
      livePageStatus = if (destUrl == "about:blank") "complete" else "loading"
      mainHandler.post {
        _state.update { it.copy(currentUrl = destUrl, pageStatus = livePageStatus) }
        targetWebViewInstance?.stopLoading()
        targetWebViewInstance?.loadUrl(destUrl)
        dispatchTabUpdatedToEngine(livePageStatus, destUrl)
        resolveEngineCall(bridgeId, true, buildTabJson(newId).toString())
      }
    }

    @JavascriptInterface
    fun tabsReload(bridgeId: String, tabId: Int) {
      livePageStatus = "loading"
      mainHandler.post {
        _state.update { it.copy(pageStatus = "loading") }
        targetWebViewInstance?.reload()
        dispatchTabUpdatedToEngine("loading", liveCurrentUrl)
        resolveEngineCall(bridgeId, true, buildTabJson(if (tabId > 0) tabId else activeVirtualTabId.get()).toString())
      }
    }

    @JavascriptInterface
    fun tabsRemove(bridgeId: String, _tabId: Int) {
      resolveEngineCall(bridgeId, true, "{}")
    }

    @JavascriptInterface
    fun executeScript(
      bridgeId: String,
      _tabId: Int,
      allFrames: Boolean,
      fnSource: String,
      argsJson: String,
    ) {
      val wv = targetWebViewInstance
      if (wv == null) {
        resolveEngineCall(bridgeId, true, "[]")
        return
      }
      val scriptCallId = "sc_${nextCommandId.getAndIncrement()}"
      pendingExecuteScripts[scriptCallId] = bridgeId

      val isClickRunner = fnSource.contains("closestClickable")

      // Embed fnSource directly so evaluateJavascript bypasses page CSP unsafe-eval restrictions
      val wrapperJs = """
        (function() {
          var __cid = ${JSONObject.quote(scriptCallId)};
          var __allFrames = $allFrames;
          var __args = $argsJson;
          var __fnSrc = ${JSONObject.quote(fnSource)};
          var __trackClicks = $isClickRunner;
          var __clickedEl = null;
          var __origScrollIntoView = __trackClicks && Element.prototype && Element.prototype.scrollIntoView;
          if (__origScrollIntoView) {
            Element.prototype.scrollIntoView = function() {
              try { __clickedEl = this; } catch (e) {}
              return __origScrollIntoView.apply(this, arguments);
            };
          }
          var __out = [];
          function __restoreScroll() {
            if (__origScrollIntoView && Element.prototype) {
              try { Element.prototype.scrollIntoView = __origScrollIntoView; } catch (e) {}
            }
          }
          function __reportCandidate(topRes) {
            try {
              if (!__trackClicks || !__clickedEl || !(topRes && topRes.ok)) return;
              if (!window.__MetaTargetBridge || typeof window.__MetaTargetBridge.recordClickCandidate !== "function") return;
              var r = __clickedEl.getBoundingClientRect();
              var vw = window.innerWidth || document.documentElement.clientWidth || 0;
              var vh = window.innerHeight || document.documentElement.clientHeight || 0;
              if (r && r.width > 1 && r.height > 1 && vw > 0 && vh > 0) {
                var nx = Math.max(0.02, Math.min(0.98, (r.left + r.width * 0.5) / vw));
                var ny = Math.max(0.02, Math.min(0.98, (r.top + r.height * 0.5) / vh));
                var lbl = String(__clickedEl.getAttribute && (__clickedEl.getAttribute("aria-label") || "") || __clickedEl.innerText || "").replace(/\s+/g, " ").trim().slice(0, 48).toLowerCase();
                var sig = String(__clickedEl.tagName || "") + ":" + lbl + "|" + String(location.pathname || "");
                window.__MetaTargetBridge.recordClickCandidate(sig, nx, ny);
              }
            } catch (e) {}
          }
          function __finish() {
            __restoreScroll();
            try {
              if (window.__MetaTargetBridge && typeof window.__MetaTargetBridge.onScriptResult === "function") {
                window.__MetaTargetBridge.onScriptResult(__cid, JSON.stringify(__out));
              }
            } catch (e) {}
          }
          try {
            var __topFn = ($fnSource);
            var __topPromise = Promise.resolve(__topFn.apply(null, __args));
            var __tasks = [
              __topPromise.then(
                function(res) {
                  __reportCandidate(res);
                  __out.push({ frameId: 0, result: res === undefined ? null : res });
                },
                function() { __out.push({ frameId: 0, result: null }); }
              )
            ];
            if (__allFrames) {
              var __frames = document.querySelectorAll("iframe");
              for (var i = 0; i < __frames.length; i++) {
                (function(idx, ifr) {
                  try {
                    var fw = ifr.contentWindow;
                    if (fw && fw.document) {
                      var fFn = fw.eval("(" + __fnSrc + ")");
                      var fPromise = Promise.resolve(fFn.apply(null, __args));
                      __tasks.push(
                        fPromise.then(
                          function(res) { __out.push({ frameId: idx + 1, result: res === undefined ? null : res }); },
                          function() {}
                        )
                      );
                    }
                  } catch (e) {}
                })(i, __frames[i]);
              }
            }
            Promise.all(__tasks).then(__finish, __finish);
          } catch (err) {
            __out.push({ frameId: 0, result: null, error: String(err && err.message ? err.message : err) });
            __finish();
          }
        })();
      """.trimIndent()

      mainHandler.post {
        runCatching {
          wv.evaluateJavascript(wrapperJs, null)
        }.onFailure {
          if (pendingExecuteScripts.remove(scriptCallId) != null) {
            resolveEngineCall(bridgeId, true, "[]")
          }
        }
      }

      // Safety timeout so broken/navigating frames never hang JS awaiters
      scope.launch {
        kotlinx.coroutines.delay(2600)
        if (pendingExecuteScripts.remove(scriptCallId) != null) {
          resolveEngineCall(bridgeId, true, "[]")
        }
      }
    }

    @JavascriptInterface
    fun cookiesGetAll(bridgeId: String, detailsJson: String) {
      val handles = targetProfileHandles
      if (handles == null) {
        resolveEngineCall(bridgeId, true, "[]")
        return
      }
      val arr = WebViewProfileHelper.getCookiesForDetails(handles, detailsJson)
      resolveEngineCall(bridgeId, true, arr.toString())
    }

    @JavascriptInterface
    fun cookiesRemove(bridgeId: String, detailsJson: String) {
      val handles = targetProfileHandles
      if (handles == null) {
        resolveEngineCall(bridgeId, true, "null")
        return
      }
      val removed = WebViewProfileHelper.removeCookie(handles, detailsJson)
      resolveEngineCall(bridgeId, true, removed?.toString() ?: "null")
    }

    @JavascriptInterface
    fun browsingDataRemove(bridgeId: String, _optionsJson: String) {
      mainHandler.post {
        val wv = targetWebViewInstance
        val handles = targetProfileHandles
        if (wv != null && handles != null) {
          WebViewProfileHelper.clearAllSessionDataAsync(wv, handles, includeDiskCache = false) {
            resolveEngineCall(bridgeId, true, "{}")
          }
        } else {
          resolveEngineCall(bridgeId, true, "{}")
        }
      }
    }

    @JavascriptInterface
    fun downloadsDownload(bridgeId: String, url: String, filename: String) {
      scope.launch {
        val result = vaultStorage.saveDataUrlDownload(url, filename)
        result.fold(
          onSuccess = {
            onVaultUpdated()
            resolveEngineCall(bridgeId, true, "1")
          },
          onFailure = { err ->
            resolveEngineCall(bridgeId, false, "", err.message ?: "Download failed")
          }
        )
      }
    }

    @JavascriptInterface
    fun setBlockMedia(bridgeId: String, block: Boolean) {
      blockMediaRequests.set(block)
      resolveEngineCall(bridgeId, true, "true")
    }
  }
}
