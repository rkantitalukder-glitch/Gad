package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import com.example.data.VaultStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

interface TargetTabHost {
  val tabKey: String
  fun getActiveTabId(): Int
  fun getTabJson(): JSONObject
  fun getTargetWebView(): WebView?
  fun sendTabMessageToFrames(extId: String, messageJson: String, frameId: String? = null, onReply: (Boolean, String) -> Unit)
  fun executeExtensionScript(allFrames: Boolean, files: List<String>, fnSrc: String, argsJson: String, onDone: (String) -> Unit)
  fun insertExtensionCss(allFrames: Boolean, files: List<String>, cssText: String, onDone: () -> Unit)
  fun updateTabUrl(url: String)
  fun createTabUrl(url: String): JSONObject
  fun reloadTab()
  fun broadcastStorageChanged(extId: String, changesJson: String, area: String)
}

class ExtensionRuntimeHost(
  private val context: Context,
  val vaultStorage: VaultStorage,
  val extensionZipManager: ExtensionZipManager,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val seq = AtomicInteger(1)

  private val tabHosts = ConcurrentHashMap<String, TargetTabHost>()
  private val bgRunners = ConcurrentHashMap<String, BackgroundRunner>()

  init {
    scope.launch {
      extensionZipManager.extensions.collectLatest { list ->
        syncBackgroundRunners(list)
      }
    }
  }

  fun registerTabHost(host: TargetTabHost) {
    tabHosts[host.tabKey] = host
  }

  fun unregisterTabHost(tabKey: String) {
    tabHosts.remove(tabKey)
  }

  private fun syncBackgroundRunners(extensions: List<InstalledZipExtension>) {
    val activeBgIds = extensions.filter { it.enabled && it.background.hasBackground }.map { it.id }.toSet()

    // Tear down disabled/removed runners
    for ((extId, runner) in bgRunners.entries.toList()) {
      if (extId !in activeBgIds) {
        bgRunners.remove(extId)?.destroy()
      }
    }

    // Boot newly enabled runners
    for (ext in extensions) {
      if (ext.enabled && ext.background.hasBackground && !bgRunners.containsKey(ext.id)) {
        val runner = BackgroundRunner(ext)
        bgRunners[ext.id] = runner
        runner.start()
      }
    }
  }

  private fun resolveTabHost(tabId: Int): TargetTabHost? {
    if (tabId > 0) {
      tabHosts.values.firstOrNull { it.getActiveTabId() == tabId }?.let { return it }
    }
    return tabHosts["T1"] ?: tabHosts.values.firstOrNull()
  }

  fun notifyTabUpdated(tabId: Int, changeInfoJson: String, tabJson: String) {
    for (runner in bgRunners.values) {
      runner.dispatchTabUpdated(tabId, changeInfoJson, tabJson)
    }
  }

  /**
   * Handles incoming JSON message sent from any frame (including cross-origin reCAPTCHA anchor/bframe iframes)
   * over WebViewCompat.addWebMessageListener("__metaExtPort").
   */
  fun handleFrameWebMessage(
    tabHost: TargetTabHost,
    frameRegistry: ConcurrentHashMap<String, FramePortEntry>,
    rawMessage: String,
    replyProxy: JavaScriptReplyProxy,
  ) {
    val obj = runCatching { JSONObject(rawMessage) }.getOrNull() ?: return
    val kind = obj.optString("kind", "")
    val callId = obj.optString("callId", "")
    val frameId = obj.optString("frameId", "")
    val frameUrl = obj.optString("frameUrl", "")

    if (frameId.isNotBlank()) {
      frameRegistry[frameId] = FramePortEntry(
        frameId = frameId,
        frameUrl = frameUrl,
        isTop = obj.optBoolean("isTop", false),
        replyProxy = replyProxy,
      )
    }

    fun sendRpcReply(ok: Boolean, resultJson: String = "null", error: String = "") {
      if (callId.isBlank()) return
      val reply = JSONObject().apply {
        put("kind", "rpcReply")
        put("callId", callId)
        put("ok", ok)
        put("resultJson", resultJson)
        if (error.isNotBlank()) put("error", error)
      }
      mainHandler.post {
        runCatching { replyProxy.postMessage(reply.toString()) }
      }
    }

    when (kind) {
      "registerFrame" -> Unit

      "storageGet" -> {
        val extId = obj.optString("extId", "")
        val area = obj.optString("area", "local")
        val keysJson = obj.optString("keysJson", "null")
        scope.launch {
          val res = extensionZipManager.getExtensionStorage(extId, area, keysJson)
          sendRpcReply(true, res.toString())
        }
      }

      "storageSet" -> {
        val extId = obj.optString("extId", "")
        val area = obj.optString("area", "local")
        val itemsJson = obj.optString("itemsJson", "{}")
        scope.launch {
          val changes = extensionZipManager.setExtensionStorage(extId, area, itemsJson)
          sendRpcReply(true, "{}")
          notifyStorageChanged(extId, changes.toString(), area)
        }
      }

      "storageRemove" -> {
        val extId = obj.optString("extId", "")
        val area = obj.optString("area", "local")
        val keysJson = obj.optString("keysJson", "[]")
        scope.launch {
          val changes = extensionZipManager.removeExtensionStorage(extId, area, keysJson)
          sendRpcReply(true, "{}")
          notifyStorageChanged(extId, changes.toString(), area)
        }
      }

      "storageClear" -> {
        val extId = obj.optString("extId", "")
        val area = obj.optString("area", "local")
        scope.launch {
          extensionZipManager.clearExtensionStorage(extId, area)
          sendRpcReply(true, "{}")
        }
      }

      "httpFetch" -> {
        val url = obj.optString("url", "")
        val method = obj.optString("method", "GET")
        val headersJson = obj.optString("headersJson", "{}")
        val bodyStr = if (obj.isNull("bodyStr")) null else obj.optString("bodyStr", "")
        val bodyIsBase64 = obj.optBoolean("bodyIsBase64", false)
        scope.launch {
          try {
            val res = vaultStorage.executeHttpRequest(
              url = url,
              method = method,
              headersJson = headersJson,
              bodyStr = bodyStr,
              bodyIsBase64 = bodyIsBase64,
              returnBase64 = true,
            )
            val payload = JSONObject().apply {
              put("status", res.status)
              put("statusText", res.statusText)
              put("headers", res.headers)
              put("bodyBase64", res.bodyBase64 ?: "")
            }
            sendRpcReply(true, payload.toString())
          } catch (t: Throwable) {
            sendRpcReply(false, "null", t.message ?: "Fetch error")
          }
        }
      }

      "runtimeSendMessage" -> {
        val extId = obj.optString("extId", "")
        val messageJson = obj.optString("messageJson", "null")
        val runner = bgRunners[extId]
        if (runner == null) {
          sendRpcReply(true, "null")
          return
        }
        val senderObj = JSONObject().apply {
          put("id", extId)
          put("url", frameUrl)
          put("frameId", if (obj.optBoolean("isTop", false)) 0 else 1)
          put("tab", tabHost.getTabJson())
        }
        scope.launch {
          val reply = runner.sendMessageToBackground(messageJson, senderObj.toString())
          sendRpcReply(reply.first, reply.second, reply.third)
        }
      }

      "portConnect" -> {
        val extId = obj.optString("extId", "")
        val portId = obj.optString("portId", "")
        val name = obj.optString("name", "")
        val runner = bgRunners[extId] ?: return
        val senderObj = JSONObject().apply {
          put("id", extId)
          put("url", frameUrl)
          put("tab", tabHost.getTabJson())
        }
        runner.registerRemotePort(portId, replyProxy)
        runner.deliverPortConnect(portId, name, senderObj.toString())
      }

      "portPostMessage" -> {
        val extId = obj.optString("extId", "")
        val portId = obj.optString("portId", "")
        val messageJson = obj.optString("messageJson", "null")
        bgRunners[extId]?.deliverPortMessage(portId, messageJson)
      }

      "portDisconnect" -> {
        val extId = obj.optString("extId", "")
        val portId = obj.optString("portId", "")
        bgRunners[extId]?.deliverPortDisconnect(portId)
      }
    }
  }

  private fun notifyStorageChanged(extId: String, changesJson: String, area: String) {
    bgRunners[extId]?.deliverStorageChanged(changesJson, area)
    for (host in tabHosts.values) {
      host.broadcastStorageChanged(extId, changesJson, area)
    }
  }

  @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
  fun configureExtensionPopupWebView(
    webView: WebView,
    ext: InstalledZipExtension,
    entryPath: String,
  ) {
    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true
      allowFileAccess = false
      allowContentAccess = true
      setSupportZoom(false)
      builtInZoomControls = false
      displayZoomControls = false
    }
    webView.addJavascriptInterface(ExtContextJsBridge(ext.id, isBg = false, webView = webView), "__MetaExtUiBridge")
    webView.webViewClient = object : WebViewClient() {
      override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
        val uri = request?.url ?: return null
        if (uri.host == "appassets.androidplatform.net") {
          val path = uri.path.orEmpty()
          if (path.startsWith("/ext/")) {
            val rest = path.removePrefix("/ext/")
            val slash = rest.indexOf('/')
            if (slash > 0) {
              val id = rest.substring(0, slash)
              val rel = rest.substring(slash + 1)
              return extensionZipManager.resolveExtensionAssetResponse(id, rel)
            }
          }
        }
        return null
      }
    }
    val cleanEntry = entryPath.trimStart('/')
    webView.loadUrl("https://appassets.androidplatform.net/ext/${ext.id}/$cleanEntry")
  }

  fun destroy() {
    scope.cancel()
    for (runner in bgRunners.values) {
      runner.destroy()
    }
    bgRunners.clear()
  }

  data class FramePortEntry(
    val frameId: String,
    val frameUrl: String,
    val isTop: Boolean,
    val replyProxy: JavaScriptReplyProxy,
  )

  private inner class BackgroundRunner(val ext: InstalledZipExtension) {
    private var bgWebView: WebView? = null
    private val pendingBgMessages = ConcurrentHashMap<String, CompletableDeferred<Triple<Boolean, String, String>>>()
    private val remotePorts = ConcurrentHashMap<String, JavaScriptReplyProxy>()
    @Volatile var isReady: Boolean = false

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun start() {
      mainHandler.post {
        if (bgWebView != null) return@post
        val wv = WebView(context.applicationContext)
        WebViewProfileHelper.configureEngineWebView(wv)
        wv.addJavascriptInterface(ExtContextJsBridge(ext.id, isBg = true, webView = wv, ownerRunner = this), "__MetaBgBridge")
        wv.webChromeClient = object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }
        wv.webViewClient = object : WebViewClient() {
          override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val uri = request?.url ?: return null
            if (uri.host == "appassets.androidplatform.net") {
              val path = uri.path.orEmpty()
              if (path.startsWith("/ext/")) {
                val rest = path.removePrefix("/ext/")
                val slash = rest.indexOf('/')
                if (slash > 0) {
                  val id = rest.substring(0, slash)
                  val rel = rest.substring(slash + 1)
                  return extensionZipManager.resolveExtensionAssetResponse(id, rel)
                }
              }
            }
            return null
          }
        }
        bgWebView = wv
        wv.loadUrl("https://appassets.androidplatform.net/ext/${ext.id}/__ext_bg.html")
      }
    }

    suspend fun sendMessageToBackground(messageJson: String, senderJson: String): Triple<Boolean, String, String> {
      var waited = 0
      while (!isReady && waited < 4000) {
        kotlinx.coroutines.delay(100)
        waited += 100
      }
      val callId = "bg_${seq.getAndIncrement()}"
      val deferred = CompletableDeferred<Triple<Boolean, String, String>>()
      pendingBgMessages[callId] = deferred
      val js = "if (window.__deliverRuntimeMessageToBg) { window.__deliverRuntimeMessageToBg(${JSONObject.quote(callId)}, ${JSONObject.quote(messageJson)}, ${JSONObject.quote(senderJson)}); }"
      mainHandler.post {
        bgWebView?.evaluateJavascript(js, null)
          ?: deferred.complete(Triple(true, "null", ""))
      }
      return withTimeoutOrNull(25_000) { deferred.await() }
        ?: Triple(true, "null", "").also { pendingBgMessages.remove(callId) }
    }

    fun completeBgMessage(callId: String, ok: Boolean, resultJson: String, err: String) {
      pendingBgMessages.remove(callId)?.complete(Triple(ok, resultJson, err))
    }

    fun registerRemotePort(portId: String, proxy: JavaScriptReplyProxy) {
      remotePorts[portId] = proxy
    }

    fun deliverPortConnect(portId: String, name: String, senderJson: String) {
      val js = "if (window.__deliverPortConnectToBg) { window.__deliverPortConnectToBg(${JSONObject.quote(portId)}, ${JSONObject.quote(name)}, ${JSONObject.quote(senderJson)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun deliverPortMessage(portId: String, messageJson: String) {
      val js = "if (window.__deliverPortMsgToBg) { window.__deliverPortMsgToBg(${JSONObject.quote(portId)}, ${JSONObject.quote(messageJson)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun deliverPortDisconnect(portId: String) {
      remotePorts.remove(portId)
      val js = "if (window.__deliverPortDisconnectToBg) { window.__deliverPortDisconnectToBg(${JSONObject.quote(portId)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun postMessageFromBgToPort(portId: String, msgJson: String) {
      val proxy = remotePorts[portId] ?: return
      val msgVal = runCatching { JSONObject("{\"v\":$msgJson}").get("v") }.getOrDefault(msgJson)
      val packet = JSONObject().apply {
        put("kind", "portMessage")
        put("portId", portId)
        put("message", msgVal)
      }
      mainHandler.post { runCatching { proxy.postMessage(packet.toString()) } }
    }

    fun disconnectPortFromBg(portId: String) {
      val proxy = remotePorts.remove(portId) ?: return
      val packet = JSONObject().apply {
        put("kind", "portDisconnect")
        put("portId", portId)
      }
      mainHandler.post { runCatching { proxy.postMessage(packet.toString()) } }
    }

    fun deliverStorageChanged(changesJson: String, area: String) {
      val js = "if (window.__deliverStorageChanged) { window.__deliverStorageChanged(${JSONObject.quote(changesJson)}, ${JSONObject.quote(area)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun dispatchTabUpdated(tabId: Int, changeInfoJson: String, tabJson: String) {
      val js = "if (window.__deliverTabUpdatedToBg) { window.__deliverTabUpdatedToBg($tabId, ${JSONObject.quote(changeInfoJson)}, ${JSONObject.quote(tabJson)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun evalResolve(callId: String, ok: Boolean, resultJson: String, err: String = "") {
      val js = "if (window.__resolveBgCall) { window.__resolveBgCall(${JSONObject.quote(callId)}, $ok, ${JSONObject.quote(resultJson)}, ${JSONObject.quote(err)}); }"
      mainHandler.post { bgWebView?.evaluateJavascript(js, null) }
    }

    fun destroy() {
      pendingBgMessages.values.forEach { it.complete(Triple(true, "null", "")) }
      pendingBgMessages.clear()
      remotePorts.clear()
      mainHandler.post {
        runCatching { bgWebView?.destroy() }
        bgWebView = null
      }
    }
  }

  private inner class ExtContextJsBridge(
    private val extId: String,
    private val isBg: Boolean,
    private val webView: WebView,
    private val ownerRunner: BackgroundRunner? = null,
  ) {
    private fun resolveCall(callId: String, ok: Boolean, resultJson: String, err: String = "") {
      if (ownerRunner != null) {
        ownerRunner.evalResolve(callId, ok, resultJson, err)
      } else {
        val js = "if (window.__resolveBgCall) { window.__resolveBgCall(${JSONObject.quote(callId)}, $ok, ${JSONObject.quote(resultJson)}, ${JSONObject.quote(err)}); }"
        mainHandler.post { webView.evaluateJavascript(js, null) }
      }
    }

    @JavascriptInterface
    fun onBgReady() {
      ownerRunner?.isReady = true
    }

    @JavascriptInterface
    fun onBgMessageReply(callId: String, ok: Boolean, resultJson: String, err: String) {
      ownerRunner?.completeBgMessage(callId, ok, resultJson, err)
    }

    @JavascriptInterface
    fun httpRequest(
      callId: String,
      url: String,
      method: String,
      headersJson: String,
      bodyStr: String?,
      bodyIsBase64: Boolean,
    ) {
      scope.launch {
        try {
          val res = vaultStorage.executeHttpRequest(
            url = url,
            method = method,
            headersJson = headersJson,
            bodyStr = bodyStr,
            bodyIsBase64 = bodyIsBase64,
            returnBase64 = true,
          )
          val json = JSONObject().apply {
            put("status", res.status)
            put("statusText", res.statusText)
            put("headers", res.headers)
            put("bodyBase64", res.bodyBase64 ?: "")
          }
          resolveCall(callId, true, json.toString())
        } catch (t: Throwable) {
          resolveCall(callId, false, "", t.message ?: "HTTP failed")
        }
      }
    }

    @JavascriptInterface
    fun storageGet(callId: String, area: String, keysJson: String) {
      scope.launch {
        val res = extensionZipManager.getExtensionStorage(extId, area, keysJson)
        resolveCall(callId, true, res.toString())
      }
    }

    @JavascriptInterface
    fun storageSet(callId: String, area: String, itemsJson: String) {
      scope.launch {
        val changes = extensionZipManager.setExtensionStorage(extId, area, itemsJson)
        resolveCall(callId, true, "{}")
        notifyStorageChanged(extId, changes.toString(), area)
      }
    }

    @JavascriptInterface
    fun storageRemove(callId: String, area: String, keysJson: String) {
      scope.launch {
        val changes = extensionZipManager.removeExtensionStorage(extId, area, keysJson)
        resolveCall(callId, true, "{}")
        notifyStorageChanged(extId, changes.toString(), area)
      }
    }

    @JavascriptInterface
    fun storageClear(callId: String, area: String) {
      scope.launch {
        extensionZipManager.clearExtensionStorage(extId, area)
        resolveCall(callId, true, "{}")
      }
    }

    @JavascriptInterface
    fun runtimeSendMessage(callId: String, messageJson: String) {
      val runner = bgRunners[extId]
      if (runner == null || isBg) {
        resolveCall(callId, true, "null")
        return
      }
      scope.launch {
        val sender = JSONObject().apply { put("id", extId) }.toString()
        val reply = runner.sendMessageToBackground(messageJson, sender)
        resolveCall(callId, reply.first, reply.second, reply.third)
      }
    }

    @JavascriptInterface
    fun portConnect(_portId: String, _name: String) = Unit

    @JavascriptInterface
    fun portPostMessage(portId: String, msgJson: String) {
      ownerRunner?.postMessageFromBgToPort(portId, msgJson)
    }

    @JavascriptInterface
    fun portDisconnect(portId: String) {
      ownerRunner?.disconnectPortFromBg(portId)
    }

    @JavascriptInterface
    fun tabsQuery(callId: String, _queryJson: String) {
      val arr = JSONArray()
      for (host in tabHosts.values) {
        arr.put(host.getTabJson())
      }
      resolveCall(callId, true, arr.toString())
    }

    @JavascriptInterface
    fun tabsGet(callId: String, tabId: Int) {
      val host = resolveTabHost(tabId)
      resolveCall(callId, true, (host?.getTabJson() ?: JSONObject()).toString())
    }

    @JavascriptInterface
    fun tabsCreate(callId: String, propsJson: String) {
      val url = runCatching { JSONObject(propsJson).optString("url", "about:blank") }.getOrDefault("about:blank")
      val host = resolveTabHost(0)
      val tabObj = host?.createTabUrl(url) ?: JSONObject()
      resolveCall(callId, true, tabObj.toString())
    }

    @JavascriptInterface
    fun tabsUpdate(callId: String, tabId: Int, propsJson: String) {
      val url = runCatching { JSONObject(propsJson).optString("url", "") }.getOrDefault("")
      val host = resolveTabHost(tabId)
      if (url.isNotBlank()) host?.updateTabUrl(url)
      resolveCall(callId, true, (host?.getTabJson() ?: JSONObject()).toString())
    }

    @JavascriptInterface
    fun tabsReload(callId: String, tabId: Int) {
      resolveTabHost(tabId)?.reloadTab()
      resolveCall(callId, true, "{}")
    }

    @JavascriptInterface
    fun tabsSendMessage(callId: String, tabId: Int, optionsJson: String, messageJson: String) {
      val host = resolveTabHost(tabId)
      if (host == null) {
        resolveCall(callId, true, "null")
        return
      }
      val frameIdStr = runCatching {
        val o = JSONObject(optionsJson)
        if (o.has("frameId")) o.optString("frameId") else null
      }.getOrNull()
      host.sendTabMessageToFrames(extId, messageJson, frameIdStr) { ok, resJson ->
        resolveCall(callId, ok, resJson)
      }
    }

    @JavascriptInterface
    fun captureVisibleTab(callId: String, tabId: Int, optionsJson: String) {
      val host = resolveTabHost(tabId)
      val targetWv = host?.getTargetWebView()
      if (targetWv == null) {
        resolveCall(callId, false, "", "No active WebView")
        return
      }
      val opts = runCatching { JSONObject(optionsJson) }.getOrDefault(JSONObject())
      val isJpeg = opts.optString("format", "png").equals("jpeg", ignoreCase = true)
      mainHandler.post {
        runCatching {
          val w = targetWv.width.coerceAtLeast(1)
          val h = targetWv.height.coerceAtLeast(1)
          val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
          val canvas = Canvas(bmp)
          targetWv.draw(canvas)
          val baos = ByteArrayOutputStream()
          bmp.compress(if (isJpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 90, baos)
          bmp.recycle()
          val mime = if (isJpeg) "image/jpeg" else "image/png"
          val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
          resolveCall(callId, true, JSONObject.quote("data:$mime;base64,$b64"))
        }.onFailure { err ->
          resolveCall(callId, false, "", err.message ?: "Capture failed")
        }
      }
    }

    @JavascriptInterface
    fun scriptingExecute(
      callId: String,
      tabId: Int,
      allFrames: Boolean,
      filesJson: String,
      fnSrc: String,
      argsJson: String,
    ) {
      val host = resolveTabHost(tabId)
      if (host == null) {
        resolveCall(callId, true, "[]")
        return
      }
      val files = runCatching {
        val arr = JSONArray(filesJson)
        buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
      }.getOrDefault(emptyList())
      host.executeExtensionScript(allFrames, files, fnSrc, argsJson) { resArrJson ->
        resolveCall(callId, true, resArrJson)
      }
    }

    @JavascriptInterface
    fun scriptingInsertCss(
      callId: String,
      tabId: Int,
      allFrames: Boolean,
      filesJson: String,
      cssText: String,
    ) {
      val host = resolveTabHost(tabId)
      if (host == null) {
        resolveCall(callId, true, "{}")
        return
      }
      val files = runCatching {
        val arr = JSONArray(filesJson)
        buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
      }.getOrDefault(emptyList())
      host.insertExtensionCss(allFrames, files, cssText) {
        resolveCall(callId, true, "{}")
      }
    }
  }
}
