package com.example.engine

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

data class ExtensionContentRule(
  val matches: List<String>,
  val excludeMatches: List<String> = emptyList(),
  val includeGlobs: List<String> = emptyList(),
  val excludeGlobs: List<String> = emptyList(),
  val jsFiles: List<String>,
  val cssFiles: List<String>,
  val runAt: String,
  val allFrames: Boolean,
  val matchAboutBlank: Boolean = false,
)

data class ExtensionBackgroundSpec(
  val serviceWorker: String? = null,
  val isModule: Boolean = false,
  val scripts: List<String> = emptyList(),
  val page: String? = null,
) {
  val hasBackground: Boolean
    get() = !serviceWorker.isNullOrBlank() || scripts.isNotEmpty() || !page.isNullOrBlank()
}

data class InstalledZipExtension(
  val id: String,
  val name: String,
  val version: String,
  val description: String,
  val folderPath: String,
  val enabled: Boolean,
  val manifestVersion: Int = 3,
  val defaultLocale: String = "en",
  val popupPath: String? = null,
  val optionsPath: String? = null,
  val manifestJson: String = "{}",
  val background: ExtensionBackgroundSpec = ExtensionBackgroundSpec(),
  val rules: List<ExtensionContentRule>,
) {
  val configEntryPath: String?
    get() = popupPath?.takeIf { it.isNotBlank() } ?: optionsPath?.takeIf { it.isNotBlank() }
}

class ExtensionZipManager(private val context: Context) {

  private val prefs = context.getSharedPreferences("meta_auto_extensions", Context.MODE_PRIVATE)
  private val extensionsRoot = File(context.filesDir, "installed_extensions").apply { mkdirs() }
  private val storageLock = Any()

  private val _extensions = MutableStateFlow<List<InstalledZipExtension>>(emptyList())
  val extensions: StateFlow<List<InstalledZipExtension>> = _extensions.asStateFlow()

  private val _captchaAutoAssistEnabled = MutableStateFlow(
    prefs.getBoolean("builtin_captcha_assist", true)
  )
  val captchaAutoAssistEnabled: StateFlow<Boolean> = _captchaAutoAssistEnabled.asStateFlow()

  private val _bundleVersion = MutableStateFlow(1L)
  val bundleVersion: StateFlow<Long> = _bundleVersion.asStateFlow()

  private val builtinCaptchaScript: String by lazy {
    runCatching {
      context.assets.open("extension/captcha_autosolve.js").bufferedReader().use { it.readText() }
    }.getOrDefault("")
  }

  init {
    reloadInstalledExtensions()
  }

  private fun notifyBundleUpdated() {
    _bundleVersion.value = _bundleVersion.value + 1L
  }

  fun setCaptchaAutoAssistEnabled(enabled: Boolean) {
    _captchaAutoAssistEnabled.value = enabled
    prefs.edit().putBoolean("builtin_captcha_assist", enabled).apply()
    notifyBundleUpdated()
  }

  fun toggleExtensionEnabled(id: String, enabled: Boolean) {
    val current = _extensions.value.map {
      if (it.id == id) it.copy(enabled = enabled) else it
    }
    persistRegistry(current)
    _extensions.value = current
    notifyBundleUpdated()
  }

  fun removeExtension(id: String) {
    val target = _extensions.value.find { it.id == id }
    if (target != null) {
      runCatching { File(target.folderPath).deleteRecursively() }
    }
    runCatching {
      context.getSharedPreferences("meta_ext_storage_$id", Context.MODE_PRIVATE).edit().clear().apply()
    }
    val remaining = _extensions.value.filterNot { it.id == id }
    persistRegistry(remaining)
    _extensions.value = remaining
    notifyBundleUpdated()
  }

  fun importExtensionZip(uri: Uri, displayName: String? = null): Result<InstalledZipExtension> {
    return runCatching {
      val extId = "ext_${UUID.randomUUID().toString().take(8)}"
      val destDir = File(extensionsRoot, extId).apply { mkdirs() }

      val resolver = context.contentResolver
      resolver.openInputStream(uri)?.use { stream ->
        unzipSafe(stream, destDir)
      } ?: throw IllegalStateException("Could not open selected .zip file")

      val manifestFile = findManifestFile(destDir)
        ?: throw IllegalStateException("No manifest.json found inside .zip archive")
      val baseDir = manifestFile.parentFile ?: destDir

      val manifestRaw = manifestFile.readText(Charsets.UTF_8)
      val manifest = JSONObject(manifestRaw)
      val defaultLocale = manifest.optString("default_locale", "en").ifBlank { "en" }
      val localesMap = loadLocalesMap(baseDir, defaultLocale)

      val rawName = manifest.optString("name", "").trim()
      val resolvedName = resolveLocalizedString(rawName, localesMap)
        .takeIf { it.isNotBlank() && !it.startsWith("__MSG_") }
        ?: displayName?.removeSuffix(".zip")?.takeIf { it.isNotBlank() }
        ?: "Custom Extension ($extId)"

      val version = manifest.optString("version", "1.0").ifBlank { "1.0" }
      val desc = resolveLocalizedString(manifest.optString("description", ""), localesMap).let { d ->
        if (d.startsWith("__MSG_")) "Imported Chrome extension" else d
      }
      val manifestVersion = manifest.optInt("manifest_version", 3)

      val popupPath = manifest.optJSONObject("action")?.optString("default_popup", "")?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifest.optJSONObject("browser_action")?.optString("default_popup", "")?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifest.optJSONObject("page_action")?.optString("default_popup", "")?.trim()?.takeIf { it.isNotEmpty() }

      val optionsPath = manifest.optJSONObject("options_ui")?.optString("page", "")?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifest.optString("options_page", "").trim().takeIf { it.isNotEmpty() }

      val background = parseBackgroundSpec(manifest)
      val rules = parseContentScriptRules(manifest)

      val installed = InstalledZipExtension(
        id = extId,
        name = resolvedName,
        version = version,
        description = desc,
        folderPath = baseDir.absolutePath,
        enabled = true,
        manifestVersion = manifestVersion,
        defaultLocale = defaultLocale,
        popupPath = popupPath,
        optionsPath = optionsPath,
        manifestJson = manifestRaw,
        background = background,
        rules = rules,
      )

      val updated = _extensions.value + installed
      persistRegistry(updated)
      _extensions.value = updated
      notifyBundleUpdated()
      installed
    }
  }

  // --- Persistent chrome.storage.local / sync / session per extension ---

  fun getExtensionStorage(extId: String, area: String, keysJson: String): JSONObject {
    val normArea = if (area == "sync" || area == "session") area else "local"
    val sp = context.getSharedPreferences("meta_ext_storage_$extId", Context.MODE_PRIVATE)
    val prefix = "${normArea}_"
    val out = JSONObject()
    synchronized(storageLock) {
      val parsedKeys = runCatching {
        when {
          keysJson.isBlank() || keysJson == "null" -> null
          keysJson.trim().startsWith("[") -> {
            val arr = JSONArray(keysJson)
            buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
          }
          keysJson.trim().startsWith("{") -> {
            val obj = JSONObject(keysJson)
            val ks = mutableListOf<String>()
            val it = obj.keys()
            while (it.hasNext()) {
              val k = it.next()
              ks.add(k)
              out.put(k, obj.opt(k))
            }
            ks
          }
          else -> listOf(JSONObject("{\"k\":$keysJson}").optString("k", keysJson.trim('"')))
        }
      }.getOrNull()

      if (parsedKeys == null) {
        for ((fullKey, value) in sp.all) {
          if (fullKey.startsWith(prefix) && value is String) {
            val k = fullKey.removePrefix(prefix)
            out.put(k, parseStoredJson(value))
          }
        }
      } else {
        for (k in parsedKeys) {
          val raw = sp.getString("$prefix$k", null)
          if (raw != null) {
            out.put(k, parseStoredJson(raw))
          }
        }
      }
    }
    return out
  }

  fun setExtensionStorage(extId: String, area: String, itemsJson: String): JSONObject {
    val normArea = if (area == "sync" || area == "session") area else "local"
    val sp = context.getSharedPreferences("meta_ext_storage_$extId", Context.MODE_PRIVATE)
    val prefix = "${normArea}_"
    val items = runCatching { JSONObject(itemsJson) }.getOrDefault(JSONObject())
    val changes = JSONObject()
    synchronized(storageLock) {
      val editor = sp.edit()
      val it = items.keys()
      while (it.hasNext()) {
        val k = it.next()
        val newVal = items.opt(k)
        val oldRaw = sp.getString("$prefix$k", null)
        val encoded = serializeStoredJson(newVal)
        editor.putString("$prefix$k", encoded)
        changes.put(
          k,
          JSONObject().apply {
            if (oldRaw != null) put("oldValue", parseStoredJson(oldRaw))
            put("newValue", newVal ?: JSONObject.NULL)
          }
        )
      }
      editor.apply()
    }
    return changes
  }

  fun removeExtensionStorage(extId: String, area: String, keysJson: String): JSONObject {
    val normArea = if (area == "sync" || area == "session") area else "local"
    val sp = context.getSharedPreferences("meta_ext_storage_$extId", Context.MODE_PRIVATE)
    val prefix = "${normArea}_"
    val changes = JSONObject()
    val keys = runCatching {
      val trimmed = keysJson.trim()
      if (trimmed.startsWith("[")) {
        val arr = JSONArray(trimmed)
        buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
      } else {
        listOf(trimmed.trim('"'))
      }
    }.getOrDefault(emptyList())
    synchronized(storageLock) {
      val editor = sp.edit()
      for (k in keys) {
        val oldRaw = sp.getString("$prefix$k", null)
        if (oldRaw != null) {
          changes.put(k, JSONObject().apply { put("oldValue", parseStoredJson(oldRaw)) })
        }
        editor.remove("$prefix$k")
      }
      editor.apply()
    }
    return changes
  }

  fun clearExtensionStorage(extId: String, area: String) {
    val normArea = if (area == "sync" || area == "session") area else "local"
    val sp = context.getSharedPreferences("meta_ext_storage_$extId", Context.MODE_PRIVATE)
    val prefix = "${normArea}_"
    synchronized(storageLock) {
      val editor = sp.edit()
      for (k in sp.all.keys) {
        if (k.startsWith(prefix)) editor.remove(k)
      }
      editor.apply()
    }
  }

  // --- Serve extension files over https://appassets.androidplatform.net/ext/<extId>/<path> ---

  fun resolveExtensionAssetResponse(extId: String, rawRelPath: String): WebResourceResponse? {
    val ext = _extensions.value.find { it.id == extId } ?: return null
    val cleanRel = rawRelPath.trimStart('/').substringBefore('?').substringBefore('#')
    if (cleanRel == "__ext_bg.html") {
      val html = buildBackgroundHostHtml(ext)
      return WebResourceResponse(
        "text/html",
        "utf-8",
        200,
        "OK",
        corsHeaders(),
        ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
      )
    }

    val baseDir = File(ext.folderPath)
    val targetFile = File(baseDir, cleanRel)
    val canonicalBase = runCatching { baseDir.canonicalPath }.getOrNull() ?: return null
    val canonicalTarget = runCatching { targetFile.canonicalPath }.getOrNull() ?: return null
    if (!canonicalTarget.startsWith(canonicalBase + File.separator) && canonicalTarget != canonicalBase) {
      return null
    }
    if (!targetFile.exists() || !targetFile.isFile) return null

    // If serving an extension popup/options HTML page, inject the extension shim at <head>
    val extLower = targetFile.name.lowercase(Locale.US)
    if (extLower.endsWith(".html") || extLower.endsWith(".htm")) {
      val originalHtml = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
      val patchedHtml = injectShimIntoExtensionHtml(ext, originalHtml)
      return WebResourceResponse(
        "text/html",
        "utf-8",
        200,
        "OK",
        corsHeaders(),
        ByteArrayInputStream(patchedHtml.toByteArray(Charsets.UTF_8))
      )
    }

    val mime = guessMimeType(extLower)
    val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "utf-8" else null
    return WebResourceResponse(
      mime,
      encoding,
      200,
      "OK",
      corsHeaders(),
      targetFile.inputStream()
    )
  }

  private fun injectShimIntoExtensionHtml(ext: InstalledZipExtension, html: String): String {
    val shim = buildExtensionContextShimJs(ext, isBackgroundContext = false)
    val tag = "<script>\n$shim\n</script>\n"
    return when {
      html.contains("<head>", ignoreCase = true) -> {
        val idx = html.indexOf("<head>", ignoreCase = true) + 6
        html.substring(0, idx) + "\n" + tag + html.substring(idx)
      }
      html.contains("<html", ignoreCase = true) -> {
        val idx = html.indexOf('>', html.indexOf("<html", ignoreCase = true)) + 1
        html.substring(0, idx) + "\n" + tag + html.substring(idx)
      }
      else -> tag + html
    }
  }

  fun buildBackgroundHostHtml(ext: InstalledZipExtension): String {
    val shim = buildExtensionContextShimJs(ext, isBackgroundContext = true)
    val baseDir = File(ext.folderPath)
    val baseHref = "https://appassets.androidplatform.net/ext/${ext.id}/"

    val scriptsSection = StringBuilder()
    val sw = ext.background.serviceWorker?.trimStart('/')
    if (!sw.isNullOrBlank()) {
      val typeAttr = if (ext.background.isModule) " type=\"module\"" else ""
      scriptsSection.append("<script$typeAttr src=\"$baseHref$sw\"></script>\n")
    }
    for (scriptPath in ext.background.scripts) {
      val rel = scriptPath.trimStart('/')
      scriptsSection.append("<script src=\"$baseHref$rel\"></script>\n")
    }
    val bgPage = ext.background.page?.trimStart('/')
    if (!bgPage.isNullOrBlank() && sw.isNullOrBlank() && ext.background.scripts.isEmpty()) {
      val pageFile = File(baseDir, bgPage)
      if (pageFile.exists() && pageFile.isFile) {
        val rawPage = runCatching { pageFile.readText(Charsets.UTF_8) }.getOrDefault("")
        return injectShimIntoExtensionHtml(ext, rawPage)
      }
    }

    return """
      <!DOCTYPE html>
      <html>
      <head>
        <meta charset="utf-8" />
        <base href="$baseHref" />
        <script>
      $shim
        </script>
      </head>
      <body>
      $scriptsSection
      <script>
        try {
          if (window.__metaBgNotifyReady) window.__metaBgNotifyReady();
        } catch (e) {}
      </script>
      </body>
      </html>
    """.trimIndent()
  }

  private fun buildExtensionContextShimJs(ext: InstalledZipExtension, isBackgroundContext: Boolean): String {
    val localesJson = JSONObject(loadLocalesMap(File(ext.folderPath), ext.defaultLocale)).toString()
    val safeManifestJson = runCatching { JSONObject(ext.manifestJson).toString() }.getOrDefault("{}")
    val safeId = JSONObject.quote(ext.id)
    val baseUrl = JSONObject.quote("https://appassets.androidplatform.net/ext/${ext.id}/")
    val bridgeGlobal = if (isBackgroundContext) "__MetaBgBridge" else "__MetaExtUiBridge"

    return """
      (function() {
        if (window.__metaExtContextInstalled) return;
        window.__metaExtContextInstalled = true;

        var __extId = $safeId;
        var __baseUrl = $baseUrl;
        var __manifest = $safeManifestJson;
        var __locales = $localesJson;
        var __isBg = $isBackgroundContext;

        var __pending = new Map();
        var __reqSeq = 1;
        function __defer() {
          var id = String(__reqSeq++);
          var res, rej;
          var p = new Promise(function(resolve, reject) { res = resolve; rej = reject; });
          __pending.set(id, { resolve: res, reject: rej });
          return { id: id, promise: p };
        }
        window.__resolveBgCall = function(id, ok, resultJson, err) {
          var entry = __pending.get(String(id));
          if (!entry) return;
          __pending.delete(String(id));
          if (ok) {
            try {
              entry.resolve(resultJson === "" || resultJson === undefined ? undefined : JSON.parse(resultJson));
            } catch (e) {
              entry.resolve(resultJson);
            }
          } else {
            entry.reject(new Error(err || "Extension bridge error"));
          }
        };

        function __bridge() {
          return window.$bridgeGlobal;
        }

        function __invokeWithCb(promise, cb) {
          if (typeof cb === "function") {
            promise.then(
              function(res) {
                try { window.chrome.runtime.lastError = null; cb(res); } catch(e) {}
              },
              function(err) {
                try { window.chrome.runtime.lastError = { message: String(err && err.message ? err.message : err) }; cb(undefined); } catch(e) {}
              }
            );
            return;
          }
          return promise;
        }

        // Binary-safe CORS-free fetch for extension background & popup/options UI
        var __nativeFetch = typeof window.fetch === "function" ? window.fetch.bind(window) : null;
        function __b64ToBytes(b64) {
          var bin = atob(b64 || "");
          var bytes = new Uint8Array(bin.length);
          for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
          return bytes;
        }
        function __bytesToB64(buf) {
          var bytes = new Uint8Array(buf);
          var chunk = 0x8000;
          var parts = [];
          for (var i = 0; i < bytes.length; i += chunk) {
            parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + chunk)));
          }
          return btoa(parts.join(""));
        }

        window.fetch = function(input, init) {
          var url = typeof input === "string" ? input : (input && input.url) || "";
          if (url.startsWith("/") && !url.startsWith("//")) {
            url = __baseUrl + url.replace(/^\/+/, "");
          } else if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(url)) {
            url = __baseUrl + url;
          }
          if (url.startsWith("https://appassets.androidplatform.net/") || url.startsWith("data:") || url.startsWith("blob:")) {
            if (__nativeFetch) return __nativeFetch(url, init);
          }

          var opts = init || {};
          var method = String(opts.method || (input && input.method) || "GET").toUpperCase();
          var hdrs = {};
          var rawHdrs = opts.headers || (input && input.headers);
          if (rawHdrs) {
            if (typeof rawHdrs.forEach === "function") {
              rawHdrs.forEach(function(v, k) { hdrs[k] = v; });
            } else if (typeof rawHdrs === "object") {
              Object.keys(rawHdrs).forEach(function(k) { hdrs[k] = rawHdrs[k]; });
            }
          }

          function sendBody(bodyStr, isB64) {
            var d = __defer();
            __bridge().httpRequest(d.id, url, method, JSON.stringify(hdrs), bodyStr, Boolean(isB64));
            return d.promise.then(function(res) {
              var bytes = __b64ToBytes(res.bodyBase64 || "");
              var rh = new Headers(res.headers || {});
              var status = Number(res.status || 200);
              var statusText = String(res.statusText || "OK");
              // Response(null) for 204/304
              var payload = (status === 204 || status === 304) ? null : bytes.buffer;
              return new Response(payload, { status: status, statusText: statusText, headers: rh });
            });
          }

          var b = opts.body;
          if (b === undefined || b === null) {
            return sendBody(null, false);
          }
          if (typeof b === "string") {
            return sendBody(b, false);
          }
          if (typeof URLSearchParams !== "undefined" && b instanceof URLSearchParams) {
            if (!hdrs["Content-Type"] && !hdrs["content-type"]) {
              hdrs["Content-Type"] = "application/x-www-form-urlencoded;charset=UTF-8";
            }
            return sendBody(b.toString(), false);
          }
          if (typeof FormData !== "undefined" && b instanceof FormData) {
            try {
              var reqTmp = new Request("https://localhost/", { method: "POST", body: b });
              return reqTmp.arrayBuffer().then(function(ab) {
                var ct = reqTmp.headers.get("content-type");
                if (ct && !hdrs["Content-Type"] && !hdrs["content-type"]) hdrs["Content-Type"] = ct;
                return sendBody(__bytesToB64(ab), true);
              });
            } catch (e) {
              return sendBody("", false);
            }
          }
          if (typeof Blob !== "undefined" && b instanceof Blob) {
            return b.arrayBuffer().then(function(ab) { return sendBody(__bytesToB64(ab), true); });
          }
          if (ArrayBuffer.isView(b)) {
            return sendBody(__bytesToB64(b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength)), true);
          }
          if (b instanceof ArrayBuffer) {
            return sendBody(__bytesToB64(b), true);
          }
          return sendBody(String(b), false);
        };

        // Sync-compatible importScripts for MV3 classic service workers
        window.importScripts = function() {
          for (var i = 0; i < arguments.length; i++) {
            var path = String(arguments[i] || "").replace(/^\/+/, "");
            if (!path) continue;
            var fullUrl = /^https?:\/\//.test(path) ? path : (__baseUrl + path);
            try {
              var xhr = new XMLHttpRequest();
              xhr.open("GET", fullUrl, false);
              xhr.send(null);
              if (xhr.status >= 200 && xhr.status < 300 && xhr.responseText) {
                (0, eval)(xhr.responseText + "\n//# sourceURL=" + fullUrl);
              }
            } catch (e) {}
          }
        };

        var msgListeners = [];
        var msgExternalListeners = [];
        var connectListeners = [];
        var installedListeners = [];
        var startupListeners = [];
        var storageChangedListeners = [];
        var tabUpdatedListeners = [];
        var alarmListeners = [];
        var alarmsMap = new Map();
        var activePorts = new Map();

        function makeStorageArea(areaName) {
          return {
            get: function(keys, cb) {
              var d = __defer();
              var kJson = keys === undefined || keys === null ? "null" : JSON.stringify(keys);
              __bridge().storageGet(d.id, areaName, kJson);
              return __invokeWithCb(d.promise, cb);
            },
            set: function(items, cb) {
              var d = __defer();
              __bridge().storageSet(d.id, areaName, JSON.stringify(items || {}));
              return __invokeWithCb(d.promise, cb);
            },
            remove: function(keys, cb) {
              var d = __defer();
              var kJson = JSON.stringify(Array.isArray(keys) ? keys : [keys]);
              __bridge().storageRemove(d.id, areaName, kJson);
              return __invokeWithCb(d.promise, cb);
            },
            clear: function(cb) {
              var d = __defer();
              __bridge().storageClear(d.id, areaName);
              return __invokeWithCb(d.promise, cb);
            },
            getBytesInUse: function(_k, cb) {
              var p = Promise.resolve(0);
              return __invokeWithCb(p, cb);
            }
          };
        }

        function createHostPort(portId, name, sender) {
          var onMsg = [];
          var onDisc = [];
          var port = {
            name: name || "",
            sender: sender || { id: __extId },
            postMessage: function(msg) {
              try {
                __bridge().portPostMessage(portId, JSON.stringify(msg === undefined ? null : msg));
              } catch (e) {}
            },
            disconnect: function() {
              try {
                __bridge().portDisconnect(portId);
              } catch (e) {}
              activePorts.delete(portId);
              onDisc.slice().forEach(function(fn) { try { fn(port); } catch(e) {} });
            },
            onMessage: {
              addListener: function(fn) { if (typeof fn === "function") onMsg.push(fn); },
              removeListener: function(fn) { var i = onMsg.indexOf(fn); if (i >= 0) onMsg.splice(i, 1); },
              hasListener: function(fn) { return onMsg.indexOf(fn) >= 0; }
            },
            onDisconnect: {
              addListener: function(fn) { if (typeof fn === "function") onDisc.push(fn); },
              removeListener: function(fn) { var i = onDisc.indexOf(fn); if (i >= 0) onDisc.splice(i, 1); },
              hasListener: function(fn) { return onDisc.indexOf(fn) >= 0; }
            },
            __deliverMessage: function(msg) {
              onMsg.slice().forEach(function(fn) { try { fn(msg, port); } catch(e) {} });
            },
            __deliverDisconnect: function() {
              activePorts.delete(portId);
              onDisc.slice().forEach(function(fn) { try { fn(port); } catch(e) {} });
            }
          };
          activePorts.set(portId, port);
          return port;
        }

        var noopEvent = function() {
          return { addListener: function(){}, removeListener: function(){}, hasListener: function(){ return false; } };
        };

        window.chrome = {
          runtime: {
            id: __extId,
            lastError: null,
            getURL: function(p) {
              return __baseUrl + String(p || "").replace(/^\/+/, "");
            },
            getManifest: function() {
              return JSON.parse(JSON.stringify(__manifest));
            },
            getPlatformInfo: function(cb) {
              var info = { os: "android", arch: "arm", nacl_arch: "arm" };
              return __invokeWithCb(Promise.resolve(info), cb);
            },
            sendMessage: function(arg1, arg2, arg3) {
              var message = arg1;
              var cb = typeof arg2 === "function" ? arg2 : (typeof arg3 === "function" ? arg3 : undefined);
              if (typeof arg1 === "string" && arg2 !== undefined && typeof arg2 !== "function") {
                message = arg2;
              }
              var d = __defer();
              __bridge().runtimeSendMessage(d.id, JSON.stringify(message === undefined ? null : message));
              return __invokeWithCb(d.promise, cb);
            },
            connect: function(connectInfo) {
              var name = (connectInfo && connectInfo.name) || "";
              var portId = "p_" + __extId + "_" + (__reqSeq++);
              var p = createHostPort(portId, name, { id: __extId });
              try { __bridge().portConnect(portId, name); } catch(e) {}
              return p;
            },
            onMessage: {
              addListener: function(fn) { if (typeof fn === "function") msgListeners.push(fn); },
              removeListener: function(fn) { var i = msgListeners.indexOf(fn); if (i >= 0) msgListeners.splice(i, 1); },
              hasListener: function(fn) { return msgListeners.indexOf(fn) >= 0; }
            },
            onMessageExternal: {
              addListener: function(fn) { if (typeof fn === "function") msgExternalListeners.push(fn); },
              removeListener: function(fn) { var i = msgExternalListeners.indexOf(fn); if (i >= 0) msgExternalListeners.splice(i, 1); },
              hasListener: function(fn) { return msgExternalListeners.indexOf(fn) >= 0; }
            },
            onConnect: {
              addListener: function(fn) { if (typeof fn === "function") connectListeners.push(fn); },
              removeListener: function(fn) { var i = connectListeners.indexOf(fn); if (i >= 0) connectListeners.splice(i, 1); },
              hasListener: function(fn) { return connectListeners.indexOf(fn) >= 0; }
            },
            onInstalled: {
              addListener: function(fn) { if (typeof fn === "function") installedListeners.push(fn); },
              removeListener: function(){},
              hasListener: function(fn) { return installedListeners.indexOf(fn) >= 0; }
            },
            onStartup: {
              addListener: function(fn) { if (typeof fn === "function") startupListeners.push(fn); },
              removeListener: function(){},
              hasListener: function(fn) { return startupListeners.indexOf(fn) >= 0; }
            },
            openOptionsPage: function(cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setUninstallURL: function(_u, cb) { return __invokeWithCb(Promise.resolve(), cb); }
          },
          storage: {
            local: makeStorageArea("local"),
            sync: makeStorageArea("sync"),
            session: makeStorageArea("session"),
            onChanged: {
              addListener: function(fn) { if (typeof fn === "function") storageChangedListeners.push(fn); },
              removeListener: function(fn) { var i = storageChangedListeners.indexOf(fn); if (i >= 0) storageChangedListeners.splice(i, 1); },
              hasListener: function(fn) { return storageChangedListeners.indexOf(fn) >= 0; }
            }
          },
          i18n: {
            getUILanguage: function() { return navigator.language || "en"; },
            getMessage: function(key, subs) {
              var val = __locales && __locales[key];
              if (!val) return key || "";
              if (Array.isArray(subs)) {
                subs.forEach(function(s, idx) {
                  val = val.replace(new RegExp("\\$" + (idx + 1), "g"), String(s));
                });
              } else if (subs !== undefined) {
                val = val.replace(/\$1/g, String(subs));
              }
              return val;
            },
            getAcceptLanguages: function(cb) { return __invokeWithCb(Promise.resolve(["en-US", "en"]), cb); }
          },
          tabs: {
            query: function(queryInfo, cb) {
              var d = __defer();
              __bridge().tabsQuery(d.id, JSON.stringify(queryInfo || {}));
              return __invokeWithCb(d.promise, cb);
            },
            get: function(tabId, cb) {
              var d = __defer();
              __bridge().tabsGet(d.id, Number(tabId) || 0);
              return __invokeWithCb(d.promise, cb);
            },
            create: function(props, cb) {
              var d = __defer();
              __bridge().tabsCreate(d.id, JSON.stringify(props || {}));
              return __invokeWithCb(d.promise, cb);
            },
            update: function(tabId, props, cb) {
              if (typeof tabId === "object") { cb = props; props = tabId; tabId = 0; }
              var d = __defer();
              __bridge().tabsUpdate(d.id, Number(tabId) || 0, JSON.stringify(props || {}));
              return __invokeWithCb(d.promise, cb);
            },
            reload: function(tabId, _opts, cb) {
              if (typeof _opts === "function") cb = _opts;
              var d = __defer();
              __bridge().tabsReload(d.id, Number(tabId) || 0);
              return __invokeWithCb(d.promise, cb);
            },
            sendMessage: function(tabId, message, options, cb) {
              if (typeof options === "function") { cb = options; options = {}; }
              var d = __defer();
              __bridge().tabsSendMessage(
                d.id,
                Number(tabId) || 0,
                JSON.stringify(options || {}),
                JSON.stringify(message === undefined ? null : message)
              );
              return __invokeWithCb(d.promise, cb);
            },
            captureVisibleTab: function(windowId, options, cb) {
              if (typeof windowId === "function") { cb = windowId; options = {}; windowId = 0; }
              else if (typeof windowId === "object") { cb = options; options = windowId; windowId = 0; }
              if (typeof options === "function") { cb = options; options = {}; }
              var d = __defer();
              __bridge().captureVisibleTab(d.id, Number(windowId) || 0, JSON.stringify(options || {}));
              return __invokeWithCb(d.promise, cb);
            },
            onUpdated: {
              addListener: function(fn) { if (typeof fn === "function") tabUpdatedListeners.push(fn); },
              removeListener: function(fn) { var i = tabUpdatedListeners.indexOf(fn); if (i >= 0) tabUpdatedListeners.splice(i, 1); },
              hasListener: function(fn) { return tabUpdatedListeners.indexOf(fn) >= 0; }
            },
            onRemoved: noopEvent(),
            onActivated: noopEvent()
          },
          scripting: {
            executeScript: function(inj, cb) {
              var tabId = (inj && inj.target && inj.target.tabId) || 0;
              var allFrames = Boolean(inj && inj.target && inj.target.allFrames);
              var files = (inj && Array.isArray(inj.files)) ? inj.files : [];
              var fnSrc = (inj && typeof inj.func === "function") ? inj.func.toString() : "";
              var argsJson = JSON.stringify((inj && Array.isArray(inj.args)) ? inj.args : []);
              var d = __defer();
              __bridge().scriptingExecute(d.id, Number(tabId), allFrames, JSON.stringify(files), fnSrc, argsJson);
              return __invokeWithCb(d.promise, cb);
            },
            insertCSS: function(inj, cb) {
              var tabId = (inj && inj.target && inj.target.tabId) || 0;
              var allFrames = Boolean(inj && inj.target && inj.target.allFrames);
              var files = (inj && Array.isArray(inj.files)) ? inj.files : [];
              var css = (inj && typeof inj.css === "string") ? inj.css : "";
              var d = __defer();
              __bridge().scriptingInsertCss(d.id, Number(tabId), allFrames, JSON.stringify(files), css);
              return __invokeWithCb(d.promise, cb);
            },
            registerContentScripts: function(_s, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            unregisterContentScripts: function(_s, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            getRegisteredContentScripts: function(_s, cb) { return __invokeWithCb(Promise.resolve([]), cb); }
          },
          alarms: {
            create: function(name, info) {
              if (typeof name === "object") { info = name; name = ""; }
              if (alarmsMap.has(name)) clearInterval(alarmsMap.get(name));
              var periodMs = Math.max(5000, Number((info && info.periodInMinutes) || 0.5) * 60000);
              var t = setInterval(function() {
                alarmListeners.slice().forEach(function(fn) { try { fn({ name: name }); } catch(e) {} });
              }, periodMs);
              alarmsMap.set(name, t);
            },
            clear: function(name, cb) {
              if (alarmsMap.has(name)) { clearInterval(alarmsMap.get(name)); alarmsMap.delete(name); }
              return __invokeWithCb(Promise.resolve(true), cb);
            },
            clearAll: function(cb) {
              alarmsMap.forEach(function(t) { clearInterval(t); });
              alarmsMap.clear();
              return __invokeWithCb(Promise.resolve(true), cb);
            },
            get: function(_n, cb) { return __invokeWithCb(Promise.resolve(undefined), cb); },
            getAll: function(cb) { return __invokeWithCb(Promise.resolve([]), cb); },
            onAlarm: {
              addListener: function(fn) { if (typeof fn === "function") alarmListeners.push(fn); },
              removeListener: function(fn) { var i = alarmListeners.indexOf(fn); if (i >= 0) alarmListeners.splice(i, 1); }
            }
          },
          offscreen: {
            Reason: { AUDIO_PLAYBACK: "AUDIO_PLAYBACK", DOM_PARSER: "DOM_PARSER", DOM_SCRAPING: "DOM_SCRAPING", USER_MEDIA: "USER_MEDIA", WORKERS: "WORKERS" },
            hasDocument: function(cb) {
              var has = Boolean(document.getElementById("__meta_offscreen_iframe"));
              return __invokeWithCb(Promise.resolve(has), cb);
            },
            createDocument: function(opts, cb) {
              try {
                var old = document.getElementById("__meta_offscreen_iframe");
                if (old) old.remove();
                var ifr = document.createElement("iframe");
                ifr.id = "__meta_offscreen_iframe";
                ifr.style.display = "none";
                var rel = String((opts && opts.url) || "").replace(/^\/+/, "");
                ifr.src = __baseUrl + rel;
                document.body.appendChild(ifr);
              } catch (e) {}
              return __invokeWithCb(Promise.resolve(), cb);
            },
            closeDocument: function(cb) {
              try {
                var old = document.getElementById("__meta_offscreen_iframe");
                if (old) old.remove();
              } catch (e) {}
              return __invokeWithCb(Promise.resolve(), cb);
            }
          },
          action: {
            setBadgeText: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setBadgeBackgroundColor: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setIcon: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setTitle: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setPopup: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            onClicked: noopEvent()
          },
          browserAction: {
            setBadgeText: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setBadgeBackgroundColor: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setIcon: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            setTitle: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            onClicked: noopEvent()
          },
          contextMenus: {
            create: function(_o, cb) { if (typeof cb === "function") setTimeout(cb, 0); return "cm_1"; },
            update: function(_i, _o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            removeAll: function(cb) { return __invokeWithCb(Promise.resolve(), cb); },
            onClicked: noopEvent()
          },
          declarativeNetRequest: {
            updateDynamicRules: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            updateSessionRules: function(_o, cb) { return __invokeWithCb(Promise.resolve(), cb); },
            getDynamicRules: function(cb) { return __invokeWithCb(Promise.resolve([]), cb); },
            getSessionRules: function(cb) { return __invokeWithCb(Promise.resolve([]), cb); }
          },
          webRequest: {
            onBeforeRequest: noopEvent(),
            onBeforeSendHeaders: noopEvent(),
            onHeadersReceived: noopEvent(),
            onCompleted: noopEvent(),
            onErrorOccurred: noopEvent()
          },
          webNavigation: {
            onCommitted: noopEvent(),
            onCompleted: noopEvent(),
            onBeforeNavigate: noopEvent(),
            getAllFrames: function(_d, cb) { return __invokeWithCb(Promise.resolve([]), cb); }
          },
          windows: {
            getCurrent: function(_o, cb) {
              if (typeof _o === "function") cb = _o;
              return __invokeWithCb(Promise.resolve({ id: 1, focused: true, type: "normal" }), cb);
            },
            getLastFocused: function(_o, cb) {
              if (typeof _o === "function") cb = _o;
              return __invokeWithCb(Promise.resolve({ id: 1, focused: true, type: "normal" }), cb);
            },
            create: function(props, cb) {
              var d = __defer();
              __bridge().tabsCreate(d.id, JSON.stringify({ url: (props && props.url) || "about:blank" }));
              return __invokeWithCb(d.promise.then(function(t){ return { id: 1, tabs: [t] }; }), cb);
            }
          },
          notifications: {
            create: function(_id, _opts, cb) { if (typeof cb === "function") cb("n_1"); return Promise.resolve("n_1"); },
            clear: function(_id, cb) { return __invokeWithCb(Promise.resolve(true), cb); },
            onClicked: noopEvent()
          },
          permissions: {
            contains: function(_p, cb) { return __invokeWithCb(Promise.resolve(true), cb); },
            request: function(_p, cb) { return __invokeWithCb(Promise.resolve(true), cb); }
          }
        };

        window.browser = window.chrome;
        if (typeof window.self === "undefined") window.self = window;
        try {
          window.self.clients = {
            matchAll: function() { return Promise.resolve([]); },
            claim: function() { return Promise.resolve(); }
          };
          window.self.skipWaiting = function() { return Promise.resolve(); };
        } catch (e) {}

        // Incoming message from a content script frame -> dispatch chrome.runtime.onMessage in background
        window.__deliverRuntimeMessageToBg = function(callId, messageJson, senderJson) {
          var msg = null;
          var sender = { id: __extId };
          try { msg = JSON.parse(messageJson); } catch(e) { msg = messageJson; }
          try { sender = JSON.parse(senderJson); } catch(e) {}

          var replied = false;
          function sendResponse(resp) {
            if (replied) return;
            replied = true;
            try {
              __bridge().onBgMessageReply(String(callId), true, JSON.stringify(resp === undefined ? null : resp), "");
            } catch(e) {}
          }

          var wantsAsync = false;
          for (var i = 0; i < msgListeners.length; i++) {
            try {
              var ret = msgListeners[i](msg, sender, sendResponse);
              if (ret === true) {
                wantsAsync = true;
              } else if (ret && typeof ret.then === "function") {
                wantsAsync = true;
                ret.then(
                  function(val) { sendResponse(val); },
                  function(err) {
                    if (!replied) {
                      replied = true;
                      try { __bridge().onBgMessageReply(String(callId), false, "", String(err && err.message ? err.message : err)); } catch(e) {}
                    }
                  }
                );
              }
            } catch (err) {}
          }
          if (!wantsAsync && !replied) {
            // Give microtasks a brief tick before closing if no async listener claimed it
            setTimeout(function() { if (!replied) sendResponse(undefined); }, 40);
          }
        };

        window.__deliverPortConnectToBg = function(portId, name, senderJson) {
          var sender = { id: __extId };
          try { sender = JSON.parse(senderJson); } catch(e) {}
          var port = createHostPort(portId, name, sender);
          connectListeners.slice().forEach(function(fn) { try { fn(port); } catch(e) {} });
        };

        window.__deliverPortMsgToBg = function(portId, msgJson) {
          var port = activePorts.get(portId);
          if (!port) return;
          var msg = null;
          try { msg = JSON.parse(msgJson); } catch(e) { msg = msgJson; }
          port.__deliverMessage(msg);
        };

        window.__deliverPortDisconnectToBg = function(portId) {
          var port = activePorts.get(portId);
          if (port) port.__deliverDisconnect();
        };

        window.__deliverStorageChanged = function(changesJson, areaName) {
          var changes = {};
          try { changes = JSON.parse(changesJson); } catch(e) {}
          storageChangedListeners.slice().forEach(function(fn) { try { fn(changes, areaName); } catch(e) {} });
        };

        window.__deliverTabUpdatedToBg = function(tabId, changeInfoJson, tabJson) {
          var ci = {}, t = {};
          try { ci = JSON.parse(changeInfoJson); } catch(e) {}
          try { t = JSON.parse(tabJson); } catch(e) {}
          tabUpdatedListeners.slice().forEach(function(fn) { try { fn(Number(tabId), ci, t); } catch(e) {} });
        };

        window.__metaBgNotifyReady = function() {
          installedListeners.slice().forEach(function(fn) { try { fn({ reason: "install" }); } catch(e) {} });
          startupListeners.slice().forEach(function(fn) { try { fn(); } catch(e) {} });
          try { if (__bridge() && __bridge().onBgReady) __bridge().onBgReady(); } catch(e) {}
        };
      })();
    """.trimIndent()
  }

  /**
   * Builds one CSP-safe document_start JavaScript payload for WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*")).
   * Executes inside EVERY frame (top page + cross-origin reCAPTCHA anchor/bframe, hCaptcha, Turnstile, etc.) without eval().
   */
  fun buildDocumentStartScriptBundle(): String {
    val sb = StringBuilder()

    // 1. Frame Port Client (over window.__metaExtPort WebMessageListener) + CORS-free fetch fallback
    sb.append(
      """
      (function() {
        if (window.__metaExtPortClient) return;
        var frameId = "f_" + Math.random().toString(36).slice(2, 10) + "_" + Date.now().toString(36);
        var pending = new Map();
        var reqSeq = 1;
        var msgDispatchers = [];
        var storageChangeDispatchers = [];
        var portDispatchers = new Map();

        function postRaw(obj) {
          try {
            if (window.__metaExtPort && typeof window.__metaExtPort.postMessage === "function") {
              window.__metaExtPort.postMessage(JSON.stringify(obj));
              return true;
            }
          } catch (e) {}
          return false;
        }

        if (window.__metaExtPort) {
          window.__metaExtPort.onmessage = function(ev) {
            var data;
            try { data = typeof ev.data === "string" ? JSON.parse(ev.data) : ev.data; } catch (e) { return; }
            if (!data || !data.kind) return;

            if (data.kind === "rpcReply") {
              var entry = pending.get(String(data.callId));
              if (!entry) return;
              pending.delete(String(data.callId));
              if (data.ok) {
                try {
                  entry.resolve(data.resultJson === "" || data.resultJson === undefined ? undefined : JSON.parse(data.resultJson));
                } catch (e) {
                  entry.resolve(data.resultJson);
                }
              } else {
                entry.reject(new Error(data.error || "Extension RPC failed"));
              }
            } else if (data.kind === "tabMessage") {
              var replySent = false;
              var replyFn = function(resp) {
                if (replySent) return;
                replySent = true;
                postRaw({
                  kind: "tabMessageReply",
                  callId: data.callId,
                  ok: true,
                  resultJson: JSON.stringify(resp === undefined ? null : resp)
                });
              };
              var wantsAsync = false;
              msgDispatchers.forEach(function(fn) {
                try {
                  if (fn(data.extId, data.message, replyFn) === true) wantsAsync = true;
                } catch (e) {}
              });
              if (!wantsAsync && !replySent) {
                setTimeout(function() { if (!replySent) replyFn(undefined); }, 30);
              }
            } else if (data.kind === "storageChanged") {
              storageChangeDispatchers.forEach(function(fn) {
                try { fn(data.extId, data.changes || {}, data.area || "local"); } catch (e) {}
              });
            } else if (data.kind === "portMessage") {
              var p = portDispatchers.get(data.portId);
              if (p) p.__deliverMessage(data.message);
            } else if (data.kind === "portDisconnect") {
              var pd = portDispatchers.get(data.portId);
              if (pd) {
                portDispatchers.delete(data.portId);
                pd.__deliverDisconnect();
              }
            } else if (data.kind === "evalFn" && typeof data.fnSrc === "string") {
              // For scripting.executeScript targetting frames via WebMessage
              try {
                var fn = (0, eval)("(" + data.fnSrc + ")");
                Promise.resolve(fn.apply(null, data.args || [])).then(
                  function(res) { postRaw({ kind: "evalFnReply", callId: data.callId, ok: true, result: res === undefined ? null : res }); },
                  function() { postRaw({ kind: "evalFnReply", callId: data.callId, ok: true, result: null }); }
                );
              } catch (e) {
                postRaw({ kind: "evalFnReply", callId: data.callId, ok: false, result: null });
              }
            }
          };
        }

        function rpc(kind, extra) {
          return new Promise(function(resolve, reject) {
            var callId = frameId + "_" + (reqSeq++);
            pending.set(callId, { resolve: resolve, reject: reject });
            var payload = Object.assign({ kind: kind, callId: callId, frameId: frameId, frameUrl: location.href }, extra || {});
            if (!postRaw(payload)) {
              pending.delete(callId);
              reject(new Error("WebMessage bridge unavailable"));
            }
          });
        }

        // Register this frame with Kotlin so background can send messages back
        postRaw({ kind: "registerFrame", frameId: frameId, frameUrl: location.href, isTop: (window === window.top) });

        function b64ToBytes(b64) {
          var bin = atob(b64 || "");
          var bytes = new Uint8Array(bin.length);
          for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
          return bytes;
        }
        function bytesToB64(buf) {
          var bytes = new Uint8Array(buf);
          var chunk = 0x8000;
          var parts = [];
          for (var i = 0; i < bytes.length; i += chunk) {
            parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + chunk)));
          }
          return btoa(parts.join(""));
        }

        var nativeFetch = typeof window.fetch === "function" ? window.fetch.bind(window) : null;
        function createExtFetch(baseUrl) {
          return function(input, init) {
            var url = typeof input === "string" ? input : (input && input.url) || "";
            if (url.startsWith("/") && !url.startsWith("//") && !location.origin.includes("appassets")) {
              // Keep same-origin page paths on nativeFetch
              if (nativeFetch) return nativeFetch(input, init);
            }
            var sameOrigin = false;
            try {
              var resolved = new URL(url, location.href);
              sameOrigin = (resolved.origin === location.origin) || resolved.origin === "https://appassets.androidplatform.net";
              url = resolved.href;
            } catch (e) {}

            if (sameOrigin && nativeFetch) {
              return nativeFetch(input, init);
            }
            // Cross-origin fetch inside extension closure: try nativeFetch first, fallback to Android OkHttp bridge on CORS block
            if (nativeFetch) {
              return nativeFetch(input, init).catch(function() {
                return doBridgeFetch(url, init);
              });
            }
            return doBridgeFetch(url, init);
          };
        }

        function doBridgeFetch(url, init) {
          var opts = init || {};
          var method = String(opts.method || "GET").toUpperCase();
          var hdrs = {};
          if (opts.headers) {
            if (typeof opts.headers.forEach === "function") {
              opts.headers.forEach(function(v, k) { hdrs[k] = v; });
            } else if (typeof opts.headers === "object") {
              Object.keys(opts.headers).forEach(function(k) { hdrs[k] = opts.headers[k]; });
            }
          }
          function sendBody(bodyStr, isB64) {
            return rpc("httpFetch", {
              url: url,
              method: method,
              headersJson: JSON.stringify(hdrs),
              bodyStr: bodyStr,
              bodyIsBase64: Boolean(isB64)
            }).then(function(res) {
              var bytes = b64ToBytes(res && res.bodyBase64 || "");
              var status = Number((res && res.status) || 200);
              var statusText = String((res && res.statusText) || "OK");
              var rh = new Headers((res && res.headers) || {});
              var payload = (status === 204 || status === 304) ? null : bytes.buffer;
              return new Response(payload, { status: status, statusText: statusText, headers: rh });
            });
          }
          var b = opts.body;
          if (b === undefined || b === null) return sendBody(null, false);
          if (typeof b === "string") return sendBody(b, false);
          if (typeof URLSearchParams !== "undefined" && b instanceof URLSearchParams) return sendBody(b.toString(), false);
          if (typeof Blob !== "undefined" && b instanceof Blob) {
            return b.arrayBuffer().then(function(ab) { return sendBody(bytesToB64(ab), true); });
          }
          if (ArrayBuffer.isView(b)) {
            return sendBody(bytesToB64(b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength)), true);
          }
          if (b instanceof ArrayBuffer) return sendBody(bytesToB64(b), true);
          return sendBody(String(b), false);
        }

        window.__metaExtPortClient = {
          frameId: frameId,
          rpc: rpc,
          postRaw: postRaw,
          msgDispatchers: msgDispatchers,
          storageChangeDispatchers: storageChangeDispatchers,
          portDispatchers: portDispatchers,
          createExtFetch: createExtFetch
        };
      })();
      """.trimIndent()
    ).append("\n")

    // 1b. Responsive 412px Viewport Fit (prevents hamburger menu collapse & horizontal button clipping in narrow 3-tab panes while keeping zoom disabled)
    sb.append(
      """
      (function() {
        try {
          if (window !== window.top) return;
          var proto = (window.location && window.location.protocol) || "";
          if (proto !== "http:" && proto !== "https:") return;
          var applyVp = function() {
            try {
              var vw = window.innerWidth || (document.documentElement && document.documentElement.clientWidth) || 0;
              var vp = document.querySelector('meta[name="viewport"]');
              var content = vp ? String(vp.getAttribute("content") || "") : "";
              if (vw > 0 && vw < 360 && !/width\s*=\s*412/i.test(content)) {
                if (!vp) {
                  vp = document.createElement("meta");
                  vp.name = "viewport";
                  (document.head || document.documentElement).appendChild(vp);
                }
                vp.setAttribute("content", "width=412, user-scalable=no");
              }
            } catch (e) {}
          };
          applyVp();
          if (typeof requestAnimationFrame === "function") requestAnimationFrame(applyVp);
          if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", applyVp, { once: true });
          }
          window.addEventListener("load", applyVp, { once: true });
          window.addEventListener("resize", applyVp);
          if (typeof MutationObserver === "function" && document.documentElement) {
            var mo = new MutationObserver(function() { applyVp(); });
            mo.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ["content"] });
            setTimeout(function() { try { mo.disconnect(); } catch (e) {} }, 8000);
          }
        } catch (e) {}
      })();
      """.trimIndent()
    ).append("\n")

    // 2. Built-in Captcha Auto-Assist (runs across all http/https frames including anchor & bframe)
    if (_captchaAutoAssistEnabled.value && builtinCaptchaScript.isNotBlank()) {
      sb.append(
        """
        (function() {
          var u = (window.location && window.location.href || "").toLowerCase();
          if (!(u.startsWith("http://") || u.startsWith("https://"))) return;
          var __runBuiltin = function() {
            try {
        $builtinCaptchaScript
            } catch (e) {}
          };
          if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", __runBuiltin, { once: true });
          } else {
            __runBuiltin();
          }
        })();
        """.trimIndent()
      ).append("\n")
    }

    // 3. Enabled Imported .zip Chrome Extensions
    val activeExtensions = _extensions.value.filter { it.enabled }
    for (ext in activeExtensions) {
      val baseDir = File(ext.folderPath)
      val localesJson = JSONObject(loadLocalesMap(baseDir, ext.defaultLocale)).toString()
      val safeManifest = runCatching { JSONObject(ext.manifestJson).toString() }.getOrDefault("{}")
      val safeId = JSONObject.quote(ext.id)
      val baseUrl = JSONObject.quote("https://appassets.androidplatform.net/ext/${ext.id}/")

      for (rule in ext.rules) {
        val matchesExpr = buildJsPatternPredicate(
          rule.matches,
          rule.excludeMatches,
          rule.includeGlobs,
          rule.excludeGlobs,
          rule.matchAboutBlank,
        )

        val cssInjectors = StringBuilder()
        for (cssRel in rule.cssFiles) {
          val cssFile = File(baseDir, cssRel.trimStart('/'))
          if (cssFile.exists() && cssFile.isFile) {
            val cssText = runCatching { cssFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val quotedCss = JSONObject.quote(cssText)
            cssInjectors.append(
              """
              try {
                var __st = document.createElement("style");
                __st.textContent = $quotedCss;
                (document.head || document.documentElement).appendChild(__st);
              } catch (e) {}
              """.trimIndent()
            ).append("\n")
          }
        }

        val jsChunks = StringBuilder()
        for (jsRel in rule.jsFiles) {
          val jsFile = File(baseDir, jsRel.trimStart('/'))
          if (jsFile.exists() && jsFile.isFile) {
            val jsText = runCatching { jsFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            jsChunks.append("(function(){\ntry{\n").append(jsText).append("\n}catch(e){}\n})();\n")
          }
        }

        if (cssInjectors.isEmpty() && jsChunks.isEmpty()) continue

        val runAt = rule.runAt.lowercase(Locale.US)
        val allowAllFrames = rule.allFrames

        sb.append(
          """
          (function() {
            var __isTop = (window === window.top);
            if (!(__isTop || $allowAllFrames)) return;
            var __u = String(window.location && window.location.href || "");
            if (!($matchesExpr)) return;

            var __extId = $safeId;
            var __baseUrl = $baseUrl;
            var __locales = $localesJson;
            var __manifest = $safeManifest;
            var __client = window.__metaExtPortClient;
            var __extMsgListeners = [];
            var __extStorageChanged = [];
            var __seq = 1;

            __client.msgDispatchers.push(function(targetExtId, msg, sendReply) {
              if (targetExtId !== __extId) return false;
              var wantsAsync = false;
              __extMsgListeners.forEach(function(fn) {
                try {
                  var r = fn(msg, { id: __extId }, sendReply);
                  if (r === true) wantsAsync = true;
                  else if (r && typeof r.then === "function") {
                    wantsAsync = true;
                    r.then(function(v) { sendReply(v); }, function() { sendReply(undefined); });
                  }
                } catch (e) {}
              });
              return wantsAsync;
            });

            __client.storageChangeDispatchers.push(function(targetExtId, changes, area) {
              if (targetExtId !== __extId) return;
              __extStorageChanged.forEach(function(fn) { try { fn(changes, area); } catch (e) {} });
            });

            function __cbOrPromise(promise, cb) {
              if (typeof cb === "function") {
                promise.then(
                  function(v) { try { __chrome.runtime.lastError = null; cb(v); } catch(e) {} },
                  function(e) { try { __chrome.runtime.lastError = { message: String(e && e.message ? e.message : e) }; cb(undefined); } catch(err) {} }
                );
                return;
              }
              return promise;
            }

            function __storageArea(area) {
              return {
                get: function(keys, cb) {
                  var kJson = keys === undefined || keys === null ? "null" : JSON.stringify(keys);
                  return __cbOrPromise(__client.rpc("storageGet", { extId: __extId, area: area, keysJson: kJson }), cb);
                },
                set: function(items, cb) {
                  return __cbOrPromise(__client.rpc("storageSet", { extId: __extId, area: area, itemsJson: JSON.stringify(items || {}) }), cb);
                },
                remove: function(keys, cb) {
                  var kJson = JSON.stringify(Array.isArray(keys) ? keys : [keys]);
                  return __cbOrPromise(__client.rpc("storageRemove", { extId: __extId, area: area, keysJson: kJson }), cb);
                },
                clear: function(cb) {
                  return __cbOrPromise(__client.rpc("storageClear", { extId: __extId, area: area }), cb);
                }
              };
            }

            var __chrome = {
              runtime: {
                id: __extId,
                lastError: null,
                getURL: function(p) { return __baseUrl + String(p || "").replace(/^\/+/, ""); },
                getManifest: function() { return JSON.parse(JSON.stringify(__manifest)); },
                sendMessage: function(arg1, arg2, arg3) {
                  var msg = arg1;
                  var cb = typeof arg2 === "function" ? arg2 : (typeof arg3 === "function" ? arg3 : undefined);
                  if (typeof arg1 === "string" && arg2 !== undefined && typeof arg2 !== "function") msg = arg2;
                  var p = __client.rpc("runtimeSendMessage", {
                    extId: __extId,
                    messageJson: JSON.stringify(msg === undefined ? null : msg)
                  });
                  return __cbOrPromise(p, cb);
                },
                connect: function(connectInfo) {
                  var name = (connectInfo && connectInfo.name) || "";
                  var portId = "p_" + __extId + "_" + __client.frameId + "_" + (__seq++);
                  var onMsg = [], onDisc = [];
                  var port = {
                    name: name,
                    postMessage: function(msg) {
                      __client.postRaw({
                        kind: "portPostMessage",
                        extId: __extId,
                        frameId: __client.frameId,
                        portId: portId,
                        messageJson: JSON.stringify(msg === undefined ? null : msg)
                      });
                    },
                    disconnect: function() {
                      __client.portDispatchers.delete(portId);
                      __client.postRaw({ kind: "portDisconnect", extId: __extId, frameId: __client.frameId, portId: portId });
                      onDisc.slice().forEach(function(fn) { try { fn(port); } catch(e) {} });
                    },
                    onMessage: {
                      addListener: function(fn) { if (typeof fn === "function") onMsg.push(fn); },
                      removeListener: function(fn) { var i = onMsg.indexOf(fn); if (i >= 0) onMsg.splice(i, 1); },
                      hasListener: function(fn) { return onMsg.indexOf(fn) >= 0; }
                    },
                    onDisconnect: {
                      addListener: function(fn) { if (typeof fn === "function") onDisc.push(fn); },
                      removeListener: function(fn) { var i = onDisc.indexOf(fn); if (i >= 0) onDisc.splice(i, 1); },
                      hasListener: function(fn) { return onDisc.indexOf(fn) >= 0; }
                    },
                    __deliverMessage: function(m) { onMsg.slice().forEach(function(fn) { try { fn(m, port); } catch(e) {} }); },
                    __deliverDisconnect: function() { onDisc.slice().forEach(function(fn) { try { fn(port); } catch(e) {} }); }
                  };
                  __client.portDispatchers.set(portId, port);
                  __client.postRaw({ kind: "portConnect", extId: __extId, frameId: __client.frameId, portId: portId, name: name });
                  return port;
                },
                onMessage: {
                  addListener: function(fn) { if (typeof fn === "function") __extMsgListeners.push(fn); },
                  removeListener: function(fn) { var i = __extMsgListeners.indexOf(fn); if (i >= 0) __extMsgListeners.splice(i, 1); },
                  hasListener: function(fn) { return __extMsgListeners.indexOf(fn) >= 0; }
                }
              },
              storage: {
                local: __storageArea("local"),
                sync: __storageArea("sync"),
                session: __storageArea("session"),
                onChanged: {
                  addListener: function(fn) { if (typeof fn === "function") __extStorageChanged.push(fn); },
                  removeListener: function(fn) { var i = __extStorageChanged.indexOf(fn); if (i >= 0) __extStorageChanged.splice(i, 1); }
                }
              },
              i18n: {
                getUILanguage: function() { return navigator.language || "en"; },
                getMessage: function(key, subs) {
                  var val = __locales && __locales[key];
                  if (!val) return key || "";
                  if (Array.isArray(subs)) {
                    subs.forEach(function(s, idx) { val = val.replace(new RegExp("\\$" + (idx + 1), "g"), String(s)); });
                  } else if (subs !== undefined) {
                    val = val.replace(/\$1/g, String(subs));
                  }
                  return val;
                }
              }
            };
            var __extFetch = __client.createExtFetch(__baseUrl);

            function __injectCss() {
              $cssInjectors
            }
            function __runJs() {
              (function(chrome, browser, fetch) {
                $jsChunks
              })(__chrome, __chrome, __extFetch);
            }

            if (document.documentElement) { __injectCss(); }
            else { document.addEventListener("DOMContentLoaded", __injectCss, { once: true }); }

            var __runAt = ${JSONObject.quote(runAt)};
            if (__runAt === "document_start") {
              __runJs();
            } else if (__runAt === "document_end") {
              if (document.readyState === "loading") {
                document.addEventListener("DOMContentLoaded", __runJs, { once: true });
              } else {
                __runJs();
              }
            } else {
              if (document.readyState === "complete") {
                setTimeout(__runJs, 0);
              } else {
                window.addEventListener("load", function() { setTimeout(__runJs, 0); }, { once: true });
              }
            }
          })();
          """.trimIndent()
        ).append("\n")
      }
    }

    return sb.toString()
  }

  /**
   * Fallback injection for pre-KitKat / legacy WebViews without DOCUMENT_START_SCRIPT.
   */
  fun buildInjectionScriptForUrl(url: String): String {
    val sb = StringBuilder()
    val urlLower = url.lowercase(Locale.US)

    if (_captchaAutoAssistEnabled.value && builtinCaptchaScript.isNotBlank()) {
      if (urlLower.startsWith("http://") || urlLower.startsWith("https://")) {
        sb.append(builtinCaptchaScript).append("\n")
      }
    }
    return sb.toString()
  }

  private fun buildJsPatternPredicate(
    matches: List<String>,
    excludeMatches: List<String>,
    includeGlobs: List<String>,
    excludeGlobs: List<String>,
    matchAboutBlank: Boolean,
  ): String {
    val includeExpr = matches.joinToString(" || ") { chromePatternToJsCheck(it, matchAboutBlank) }
      .ifBlank { "false" }
    val excludeExpr = if (excludeMatches.isEmpty()) "false"
    else excludeMatches.joinToString(" || ") { chromePatternToJsCheck(it, matchAboutBlank) }
    val incGlobExpr = if (includeGlobs.isEmpty()) "true"
    else includeGlobs.joinToString(" || ") { globToJsRegexCheck(it) }
    val excGlobExpr = if (excludeGlobs.isEmpty()) "false"
    else excludeGlobs.joinToString(" || ") { globToJsRegexCheck(it) }
    return "(($includeExpr) && !($excludeExpr) && ($incGlobExpr) && !($excGlobExpr))"
  }

  private fun chromePatternToJsCheck(pattern: String, matchAboutBlank: Boolean): String {
    val p = pattern.trim()
    if (p == "<all_urls>" || p == "*://*/*" || p == "https://*/*" || p == "http://*/*") {
      return if (matchAboutBlank) {
        "(__u.startsWith('http://') || __u.startsWith('https://') || __u === 'about:blank')"
      } else {
        "(__u.startsWith('http://') || __u.startsWith('https://'))"
      }
    }
    val regexSrc = buildString {
      append('^')
      // Special Chrome match pattern handling for *://*.domain.com/path
      if (p.startsWith("*://*.")) {
        append("https?:\\/\\/([^\\/]+\\.)?")
        appendRegexEscapedWildcard(p.removePrefix("*://*."))
      } else if (p.startsWith("https://*.")) {
        append("https:\\/\\/([^\\/]+\\.)?")
        appendRegexEscapedWildcard(p.removePrefix("https://*."))
      } else if (p.startsWith("http://*.")) {
        append("http:\\/\\/([^\\/]+\\.)?")
        appendRegexEscapedWildcard(p.removePrefix("http://*."))
      } else {
        appendRegexEscapedWildcard(p)
      }
      append('$')
    }
    return "new RegExp(${JSONObject.quote(regexSrc)}, 'i').test(__u)"
  }

  private fun globToJsRegexCheck(glob: String): String {
    val regexSrc = buildString {
      append('^')
      for (ch in glob.trim()) {
        when (ch) {
          '*' -> append(".*")
          '?' -> append('.')
          '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\', '/' -> append('\\').append(ch)
          else -> append(ch)
        }
      }
      append('$')
    }
    return "new RegExp(${JSONObject.quote(regexSrc)}, 'i').test(__u)"
  }

  private fun StringBuilder.appendRegexEscapedWildcard(input: String) {
    for (ch in input) {
      when (ch) {
        '*' -> append(".*")
        '.', '?', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\', '/' -> append('\\').append(ch)
        else -> append(ch)
      }
    }
  }

  private fun parseBackgroundSpec(manifest: JSONObject): ExtensionBackgroundSpec {
    val bgObj = manifest.optJSONObject("background") ?: return ExtensionBackgroundSpec()
    val sw = bgObj.optString("service_worker", "").trim().takeIf { it.isNotEmpty() }
    val isMod = bgObj.optString("type", "").equals("module", ignoreCase = true)
    val scripts = bgObj.optJSONArray("scripts").toStringList()
    val page = bgObj.optString("page", "").trim().takeIf { it.isNotEmpty() }
    return ExtensionBackgroundSpec(
      serviceWorker = sw,
      isModule = isMod,
      scripts = scripts,
      page = page,
    )
  }

  private fun parseContentScriptRules(manifest: JSONObject): List<ExtensionContentRule> {
    val arr = manifest.optJSONArray("content_scripts") ?: return emptyList()
    val list = mutableListOf<ExtensionContentRule>()
    for (i in 0 until arr.length()) {
      val item = arr.optJSONObject(i) ?: continue
      val matches = item.optJSONArray("matches").toStringList()
      val excludeMatches = item.optJSONArray("exclude_matches").toStringList()
      val includeGlobs = item.optJSONArray("include_globs").toStringList()
      val excludeGlobs = item.optJSONArray("exclude_globs").toStringList()
      val jsFiles = item.optJSONArray("js").toStringList()
      val cssFiles = item.optJSONArray("css").toStringList()
      val runAt = item.optString("run_at", "document_idle")
      val allFrames = item.optBoolean("all_frames", false)
      val matchAboutBlank = item.optBoolean("match_about_blank", false)
      if (matches.isNotEmpty() && (jsFiles.isNotEmpty() || cssFiles.isNotEmpty())) {
        list.add(
          ExtensionContentRule(
            matches = matches,
            excludeMatches = excludeMatches,
            includeGlobs = includeGlobs,
            excludeGlobs = excludeGlobs,
            jsFiles = jsFiles,
            cssFiles = cssFiles,
            runAt = runAt,
            allFrames = allFrames,
            matchAboutBlank = matchAboutBlank,
          )
        )
      }
    }
    return list
  }

  private fun loadLocalesMap(baseDir: File, defaultLocale: String): Map<String, String> {
    val candidates = listOf(defaultLocale, "en", "en_US", "en_GB")
    for (loc in candidates) {
      val f = File(baseDir, "_locales/$loc/messages.json")
      if (f.exists() && f.isFile) {
        val obj = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          val msg = obj.optJSONObject(k)?.optString("message", "") ?: ""
          if (msg.isNotEmpty()) map[k] = msg
        }
        return map
      }
    }
    return emptyMap()
  }

  private fun resolveLocalizedString(raw: String, locales: Map<String, String>): String {
    if (!raw.startsWith("__MSG_") || !raw.endsWith("__")) return raw
    val key = raw.removePrefix("__MSG_").removeSuffix("__")
    return locales[key] ?: raw
  }

  private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return buildList {
      for (i in 0 until length()) {
        val s = optString(i, "").trim()
        if (s.isNotEmpty()) add(s)
      }
    }
  }

  private fun unzipSafe(inputStream: InputStream, targetDir: File) {
    val canonicalTarget = targetDir.canonicalPath
    ZipInputStream(inputStream).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        val outFile = File(targetDir, entry.name)
        if (!outFile.canonicalPath.startsWith(canonicalTarget + File.separator)) {
          throw SecurityException("Invalid zip entry path: ${entry.name}")
        }
        if (entry.isDirectory) {
          outFile.mkdirs()
        } else {
          outFile.parentFile?.mkdirs()
          outFile.outputStream().use { out -> zis.copyTo(out) }
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
  }

  private fun findManifestFile(root: File): File? {
    val direct = File(root, "manifest.json")
    if (direct.exists() && direct.isFile) return direct
    return root.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.name == "manifest.json" }
  }

  private fun persistRegistry(list: List<InstalledZipExtension>) {
    val arr = JSONArray()
    for (ext in list) {
      val obj = JSONObject()
      obj.put("id", ext.id)
      obj.put("name", ext.name)
      obj.put("version", ext.version)
      obj.put("description", ext.description)
      obj.put("folderPath", ext.folderPath)
      obj.put("enabled", ext.enabled)
      obj.put("manifestVersion", ext.manifestVersion)
      obj.put("defaultLocale", ext.defaultLocale)
      obj.put("popupPath", ext.popupPath ?: "")
      obj.put("optionsPath", ext.optionsPath ?: "")
      obj.put("manifestJson", ext.manifestJson)
      obj.put(
        "background",
        JSONObject().apply {
          put("serviceWorker", ext.background.serviceWorker ?: "")
          put("isModule", ext.background.isModule)
          put("scripts", JSONArray(ext.background.scripts))
          put("page", ext.background.page ?: "")
        }
      )
      val rulesArr = JSONArray()
      for (r in ext.rules) {
        rulesArr.put(
          JSONObject().apply {
            put("matches", JSONArray(r.matches))
            put("excludeMatches", JSONArray(r.excludeMatches))
            put("includeGlobs", JSONArray(r.includeGlobs))
            put("excludeGlobs", JSONArray(r.excludeGlobs))
            put("jsFiles", JSONArray(r.jsFiles))
            put("cssFiles", JSONArray(r.cssFiles))
            put("runAt", r.runAt)
            put("allFrames", r.allFrames)
            put("matchAboutBlank", r.matchAboutBlank)
          }
        )
      }
      obj.put("rules", rulesArr)
      arr.put(obj)
    }
    prefs.edit().putString("registry_json", arr.toString()).apply()
  }

  private fun reloadInstalledExtensions() {
    val raw = prefs.getString("registry_json", null)
    if (raw.isNullOrBlank()) {
      _extensions.value = emptyList()
      return
    }
    val parsed = runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val folder = obj.optString("folderPath", "")
          val folderFile = File(folder)
          if (!folderFile.exists()) continue

          // Re-parse manifest from disk if registry entry predates background/popup fields
          val manifestFile = File(folderFile, "manifest.json")
          val diskManifest = if (manifestFile.exists()) {
            runCatching { JSONObject(manifestFile.readText(Charsets.UTF_8)) }.getOrNull()
          } else null

          val manifestRaw = obj.optString("manifestJson", "").takeIf { it.isNotBlank() && it != "{}" }
            ?: runCatching { manifestFile.readText(Charsets.UTF_8) }.getOrDefault("{}")

          val bgObj = obj.optJSONObject("background")
          val background = if (bgObj != null) {
            ExtensionBackgroundSpec(
              serviceWorker = bgObj.optString("serviceWorker", "").takeIf { it.isNotBlank() },
              isModule = bgObj.optBoolean("isModule", false),
              scripts = bgObj.optJSONArray("scripts").toStringList(),
              page = bgObj.optString("page", "").takeIf { it.isNotBlank() },
            )
          } else if (diskManifest != null) {
            parseBackgroundSpec(diskManifest)
          } else {
            ExtensionBackgroundSpec()
          }

          val popupPath = obj.optString("popupPath", "").takeIf { it.isNotBlank() }
            ?: diskManifest?.optJSONObject("action")?.optString("default_popup", "")?.trim()?.takeIf { it.isNotEmpty() }
            ?: diskManifest?.optJSONObject("browser_action")?.optString("default_popup", "")?.trim()?.takeIf { it.isNotEmpty() }

          val optionsPath = obj.optString("optionsPath", "").takeIf { it.isNotBlank() }
            ?: diskManifest?.optJSONObject("options_ui")?.optString("page", "")?.trim()?.takeIf { it.isNotEmpty() }
            ?: diskManifest?.optString("options_page", "")?.trim()?.takeIf { it.isNotEmpty() }

          val rulesArr = obj.optJSONArray("rules") ?: JSONArray()
          val rules = if (diskManifest != null && rulesArr.length() > 0 && !rulesArr.optJSONObject(0)!!.has("excludeMatches")) {
            parseContentScriptRules(diskManifest)
          } else {
            buildList {
              for (j in 0 until rulesArr.length()) {
                val ro = rulesArr.optJSONObject(j) ?: continue
                add(
                  ExtensionContentRule(
                    matches = ro.optJSONArray("matches").toStringList(),
                    excludeMatches = ro.optJSONArray("excludeMatches").toStringList(),
                    includeGlobs = ro.optJSONArray("includeGlobs").toStringList(),
                    excludeGlobs = ro.optJSONArray("excludeGlobs").toStringList(),
                    jsFiles = ro.optJSONArray("jsFiles").toStringList(),
                    cssFiles = ro.optJSONArray("cssFiles").toStringList(),
                    runAt = ro.optString("runAt", "document_idle"),
                    allFrames = ro.optBoolean("allFrames", false),
                    matchAboutBlank = ro.optBoolean("matchAboutBlank", false),
                  )
                )
              }
            }
          }

          add(
            InstalledZipExtension(
              id = obj.optString("id", ""),
              name = obj.optString("name", "Extension"),
              version = obj.optString("version", "1.0"),
              description = obj.optString("description", ""),
              folderPath = folder,
              enabled = obj.optBoolean("enabled", true),
              manifestVersion = obj.optInt("manifestVersion", diskManifest?.optInt("manifest_version", 3) ?: 3),
              defaultLocale = obj.optString("defaultLocale", diskManifest?.optString("default_locale", "en") ?: "en"),
              popupPath = popupPath,
              optionsPath = optionsPath,
              manifestJson = manifestRaw,
              background = background,
              rules = rules,
            )
          )
        }
      }
    }.getOrDefault(emptyList())
    _extensions.value = parsed
  }

  private fun parseStoredJson(raw: String): Any {
    val t = raw.trim()
    return when {
      t == "null" -> JSONObject.NULL
      t == "true" -> true
      t == "false" -> false
      t.startsWith("{") -> runCatching { JSONObject(t) }.getOrDefault(t)
      t.startsWith("[") -> runCatching { JSONArray(t) }.getOrDefault(t)
      t.startsWith("\"") -> runCatching { JSONObject("{\"v\":$t}").get("v") }.getOrDefault(t)
      else -> t.toDoubleOrNull()?.let { d ->
        if (d % 1.0 == 0.0 && d in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) d.toLong() else d
      } ?: t
    }
  }

  private fun serializeStoredJson(value: Any?): String {
    return when (value) {
      null, JSONObject.NULL -> "null"
      is Boolean, is Number, is JSONObject, is JSONArray -> value.toString()
      is String -> JSONObject.quote(value)
      else -> JSONObject.quote(value.toString())
    }
  }

  private fun corsHeaders(): Map<String, String> = mapOf(
    "Access-Control-Allow-Origin" to "*",
    "Access-Control-Allow-Methods" to "GET, OPTIONS",
    "Access-Control-Allow-Headers" to "*",
  )

  private fun guessMimeType(lowerName: String): String = when {
    lowerName.endsWith(".js") || lowerName.endsWith(".mjs") -> "application/javascript"
    lowerName.endsWith(".json") -> "application/json"
    lowerName.endsWith(".css") -> "text/css"
    lowerName.endsWith(".html") || lowerName.endsWith(".htm") -> "text/html"
    lowerName.endsWith(".wasm") -> "application/wasm"
    lowerName.endsWith(".png") -> "image/png"
    lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") -> "image/jpeg"
    lowerName.endsWith(".gif") -> "image/gif"
    lowerName.endsWith(".webp") -> "image/webp"
    lowerName.endsWith(".svg") -> "image/svg+xml"
    lowerName.endsWith(".mp3") -> "audio/mpeg"
    lowerName.endsWith(".wav") -> "audio/wav"
    lowerName.endsWith(".ogg") -> "audio/ogg"
    lowerName.endsWith(".woff2") -> "font/woff2"
    lowerName.endsWith(".woff") -> "font/woff"
    lowerName.endsWith(".ttf") -> "font/ttf"
    else -> "application/octet-stream"
  }
}
