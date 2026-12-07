package com.example.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

data class ExtensionContentRule(
  val matches: List<String>,
  val jsFiles: List<String>,
  val cssFiles: List<String>,
  val runAt: String,
  val allFrames: Boolean,
)

data class InstalledZipExtension(
  val id: String,
  val name: String,
  val version: String,
  val description: String,
  val folderPath: String,
  val enabled: Boolean,
  val rules: List<ExtensionContentRule>,
)

class ExtensionZipManager(private val context: Context) {

  private val prefs = context.getSharedPreferences("meta_auto_extensions", Context.MODE_PRIVATE)
  private val extensionsRoot = File(context.filesDir, "installed_extensions").apply { mkdirs() }

  private val _extensions = MutableStateFlow<List<InstalledZipExtension>>(emptyList())
  val extensions: StateFlow<List<InstalledZipExtension>> = _extensions.asStateFlow()

  private val _captchaAutoAssistEnabled = MutableStateFlow(
    prefs.getBoolean("builtin_captcha_assist", true)
  )
  val captchaAutoAssistEnabled: StateFlow<Boolean> = _captchaAutoAssistEnabled.asStateFlow()

  private val builtinCaptchaScript: String by lazy {
    runCatching {
      context.assets.open("extension/captcha_autosolve.js").bufferedReader().use { it.readText() }
    }.getOrDefault("")
  }

  init {
    reloadInstalledExtensions()
  }

  fun setCaptchaAutoAssistEnabled(enabled: Boolean) {
    _captchaAutoAssistEnabled.value = enabled
    prefs.edit().putBoolean("builtin_captcha_assist", enabled).apply()
  }

  fun toggleExtensionEnabled(id: String, enabled: Boolean) {
    val current = _extensions.value.map {
      if (it.id == id) it.copy(enabled = enabled) else it
    }
    persistRegistry(current)
    _extensions.value = current
  }

  fun removeExtension(id: String) {
    val target = _extensions.value.find { it.id == id }
    if (target != null) {
      runCatching { File(target.folderPath).deleteRecursively() }
    }
    val remaining = _extensions.value.filterNot { it.id == id }
    persistRegistry(remaining)
    _extensions.value = remaining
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

      val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
      val rawName = manifest.optString("name", "").trim()
      val resolvedName = when {
        rawName.isNotBlank() && !rawName.startsWith("__MSG_") -> rawName
        !displayName.isNullOrBlank() -> displayName.removeSuffix(".zip")
        else -> "Custom Extension ($extId)"
      }
      val version = manifest.optString("version", "1.0").ifBlank { "1.0" }
      val desc = manifest.optString("description", "").let { d ->
        if (d.startsWith("__MSG_")) "Imported Chrome extension" else d
      }

      val rules = parseContentScriptRules(manifest)
      val installed = InstalledZipExtension(
        id = extId,
        name = resolvedName,
        version = version,
        description = desc,
        folderPath = baseDir.absolutePath,
        enabled = true,
        rules = rules,
      )

      val updated = _extensions.value + installed
      persistRegistry(updated)
      _extensions.value = updated
      installed
    }
  }

  fun buildInjectionScriptForUrl(url: String): String {
    val sb = StringBuilder()
    val urlLower = url.lowercase()

    if (_captchaAutoAssistEnabled.value && builtinCaptchaScript.isNotBlank()) {
      val relevantUrl = urlLower.startsWith("http://") || urlLower.startsWith("https://")
      if (relevantUrl) {
        sb.append("\n// --- Built-in Captcha Auto-Assist ---\n")
        sb.append(builtinCaptchaScript).append("\n")
      }
    }

    val activeExtensions = _extensions.value.filter { it.enabled }
    for (ext in activeExtensions) {
      val baseDir = File(ext.folderPath)
      val matchedRules = ext.rules.filter { rule ->
        rule.matches.any { pattern -> matchesChromePattern(url, pattern) }
      }
      if (matchedRules.isEmpty()) continue

      sb.append("\n// --- Extension: ").append(ext.name).append(" ---\n")
      sb.append(buildContentScriptChromeShim(ext))

      for (rule in matchedRules) {
        for (cssRel in rule.cssFiles) {
          val cssFile = File(baseDir, cssRel.trimStart('/'))
          if (cssFile.exists() && cssFile.isFile) {
            val cssText = runCatching { cssFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val quotedCss = JSONObject.quote(cssText)
            sb.append(
              """
              (function(){
                try {
                  var s = document.createElement('style');
                  s.textContent = $quotedCss;
                  (document.head || document.documentElement).appendChild(s);
                } catch(e) {}
              })();
              """.trimIndent()
            ).append("\n")
          }
        }
        for (jsRel in rule.jsFiles) {
          val jsFile = File(baseDir, jsRel.trimStart('/'))
          if (jsFile.exists() && jsFile.isFile) {
            val jsText = runCatching { jsFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            sb.append("(function(){\ntry{\n").append(jsText).append("\n}catch(e){}\n})();\n")
          }
        }
      }
    }

    return sb.toString()
  }

  private fun buildContentScriptChromeShim(ext: InstalledZipExtension): String {
    val safeId = JSONObject.quote(ext.id)
    return """
      (function(){
        if (!window.chrome) window.chrome = {};
        if (!window.chrome.runtime) {
          window.chrome.runtime = {
            id: $safeId,
            lastError: null,
            getURL: function(p) { return String(p || ''); },
            sendMessage: function(_msg, cb) { if (typeof cb === 'function') setTimeout(function(){ cb({}); }, 0); return Promise.resolve({}); },
            onMessage: { addListener: function(){}, removeListener: function(){} }
          };
        }
        if (!window.chrome.storage) {
          var memStore = {};
          var prefix = 'meta_ext_' + $safeId + '_';
          window.chrome.storage = {
            local: {
              get: function(keys, cb) {
                var out = {};
                var list = Array.isArray(keys) ? keys : (typeof keys === 'string' ? [keys] : (keys && typeof keys === 'object' ? Object.keys(keys) : []));
                list.forEach(function(k) {
                  try {
                    var raw = localStorage.getItem(prefix + k);
                    if (raw !== null) out[k] = JSON.parse(raw);
                    else if (keys && typeof keys === 'object' && !Array.isArray(keys) && keys[k] !== undefined) out[k] = keys[k];
                  } catch(e) {}
                });
                if (typeof cb === 'function') cb(out);
                return Promise.resolve(out);
              },
              set: function(items, cb) {
                try {
                  Object.keys(items || {}).forEach(function(k) {
                    memStore[k] = items[k];
                    localStorage.setItem(prefix + k, JSON.stringify(items[k]));
                  });
                } catch(e) {}
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              }
            },
            sync: null
          };
          window.chrome.storage.sync = window.chrome.storage.local;
        }
      })();
    """.trimIndent() + "\n"
  }

  private fun parseContentScriptRules(manifest: JSONObject): List<ExtensionContentRule> {
    val arr = manifest.optJSONArray("content_scripts") ?: return emptyList()
    val list = mutableListOf<ExtensionContentRule>()
    for (i in 0 until arr.length()) {
      val item = arr.optJSONObject(i) ?: continue
      val matches = item.optJSONArray("matches").toStringList()
      val jsFiles = item.optJSONArray("js").toStringList()
      val cssFiles = item.optJSONArray("css").toStringList()
      val runAt = item.optString("run_at", "document_idle")
      val allFrames = item.optBoolean("all_frames", false)
      if (matches.isNotEmpty() && (jsFiles.isNotEmpty() || cssFiles.isNotEmpty())) {
        list.add(
          ExtensionContentRule(
            matches = matches,
            jsFiles = jsFiles,
            cssFiles = cssFiles,
            runAt = runAt,
            allFrames = allFrames,
          )
        )
      }
    }
    return list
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

  private fun matchesChromePattern(url: String, pattern: String): Boolean {
    val u = url.trim()
    val p = pattern.trim()
    if (p == "<all_urls>" || p == "*://*/*" || p == "https://*/*" || p == "http://*/*") {
      return u.startsWith("http://") || u.startsWith("https://")
    }
    val regexStr = buildString {
      append('^')
      for (ch in p) {
        when (ch) {
          '*' -> append(".*")
          '.', '?', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append('\\').append(ch)
          else -> append(ch)
        }
      }
      append('$')
    }
    return runCatching { Regex(regexStr, RegexOption.IGNORE_CASE).matches(u) }.getOrDefault(false)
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
      val rulesArr = JSONArray()
      for (r in ext.rules) {
        rulesArr.put(
          JSONObject().apply {
            put("matches", JSONArray(r.matches))
            put("jsFiles", JSONArray(r.jsFiles))
            put("cssFiles", JSONArray(r.cssFiles))
            put("runAt", r.runAt)
            put("allFrames", r.allFrames)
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
          if (!File(folder).exists()) continue
          val rulesArr = obj.optJSONArray("rules") ?: JSONArray()
          val rules = buildList {
            for (j in 0 until rulesArr.length()) {
              val ro = rulesArr.optJSONObject(j) ?: continue
              add(
                ExtensionContentRule(
                  matches = ro.optJSONArray("matches").toStringList(),
                  jsFiles = ro.optJSONArray("jsFiles").toStringList(),
                  cssFiles = ro.optJSONArray("cssFiles").toStringList(),
                  runAt = ro.optString("runAt", "document_idle"),
                  allFrames = ro.optBoolean("allFrames", false),
                )
              )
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
              rules = rules,
            )
          )
        }
      }
    }.getOrDefault(emptyList())
    _extensions.value = parsed
  }
}
