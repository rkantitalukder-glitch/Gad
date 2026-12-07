package com.example.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SavedAccountRecord(
  val phone: String,
  val password: String,
  val twoFaKey: String,
  val initialGmail: String,
  val email: String,
  val username: String,
  val country: String,
  val createdAt: String,
)

data class HttpBridgeResult(
  val status: Int,
  val statusText: String,
  val headers: JSONObject,
  val body: String,
  val bodyBase64: String? = null,
)

class VaultStorage(private val context: Context) {

  private val prefs = context.getSharedPreferences("meta_auto_pro_storage", Context.MODE_PRIVATE)
  private val lock = Any()
  private val tabScopedStore = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

  private val _savedAccounts = MutableStateFlow<List<SavedAccountRecord>>(emptyList())
  val savedAccounts: StateFlow<List<SavedAccountRecord>> = _savedAccounts.asStateFlow()

  private val _lastExportedUri = MutableStateFlow<Uri?>(null)
  val lastExportedUri: StateFlow<Uri?> = _lastExportedUri.asStateFlow()

  private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(25, TimeUnit.SECONDS)
    .writeTimeout(20, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()

  init {
    refreshSavedAccountsFlow()
  }

  companion object {
    private val SHARED_KEYS = setOf(
      "savedAccounts",
      "savedCredentials",
      "latestCredentials",
      "accountPassword",
      "selectedCountry",
      "recentGeneratedEmails",
    )
  }

  fun isSharedKey(key: String): Boolean = SHARED_KEYS.contains(key)

  fun getSavedPassword(): String {
    synchronized(lock) {
      val raw = prefs.getString("shared_accountPassword", null) ?: return ""
      return runCatching { JSONObject("{\"v\":$raw}").optString("v", "") }
        .getOrDefault(raw.trim('"'))
    }
  }

  fun setSavedPassword(password: String) {
    synchronized(lock) {
      prefs.edit().putString("shared_accountPassword", JSONObject.quote(password)).apply()
    }
  }

  fun getSavedCountry(): String {
    synchronized(lock) {
      val raw = prefs.getString("shared_selectedCountry", null) ?: return "US"
      val cleaned = raw.trim().trim('"').uppercase()
      return if (cleaned in listOf("US", "CA", "BD", "JP")) cleaned else "US"
    }
  }

  fun setSavedCountry(country: String) {
    val norm = country.trim().uppercase().let { if (it in listOf("US", "CA", "BD", "JP")) it else "US" }
    synchronized(lock) {
      prefs.edit().putString("shared_selectedCountry", JSONObject.quote(norm)).apply()
    }
  }

  fun getStorageItems(tabKey: String, keys: List<String>): JSONObject {
    val out = JSONObject()
    val tabMap = tabScopedStore.getOrPut(tabKey) { ConcurrentHashMap() }
    synchronized(lock) {
      for (key in keys) {
        val rawJson = if (isSharedKey(key)) {
          prefs.getString("shared_$key", null)
        } else {
          tabMap[key] ?: prefs.getString("tab_${tabKey}_$key", null)
        }
        if (rawJson != null) {
          val parsed = parseJsonValue(rawJson)
          out.put(key, parsed)
        }
      }
    }
    return out
  }

  fun setStorageItems(tabKey: String, items: JSONObject) {
    val tabMap = tabScopedStore.getOrPut(tabKey) { ConcurrentHashMap() }
    var touchedAccounts = false
    synchronized(lock) {
      val editor = prefs.edit()
      val keys = items.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        val value = items.opt(key)
        val encoded = serializeJsonValue(value)
        if (isSharedKey(key)) {
          editor.putString("shared_$key", encoded)
          if (key == "savedAccounts" || key == "savedCredentials") {
            touchedAccounts = true
          }
        } else {
          tabMap[key] = encoded
          if (key in setOf("workerState", "workerStartTime", "state", "tempMailSession")) {
            editor.putString("tab_${tabKey}_$key", encoded)
          }
        }
      }
      editor.apply()
    }
    if (touchedAccounts) {
      refreshSavedAccountsFlow()
    }
  }

  fun removeStorageKeys(tabKey: String, keys: List<String>) {
    val tabMap = tabScopedStore.getOrPut(tabKey) { ConcurrentHashMap() }
    var touchedAccounts = false
    synchronized(lock) {
      val editor = prefs.edit()
      for (key in keys) {
        if (isSharedKey(key)) {
          editor.remove("shared_$key")
          if (key == "savedAccounts" || key == "savedCredentials") {
            touchedAccounts = true
          }
        } else {
          tabMap.remove(key)
          editor.remove("tab_${tabKey}_$key")
        }
      }
      editor.apply()
    }
    if (touchedAccounts) {
      refreshSavedAccountsFlow()
    }
  }

  fun clearVaultAccounts() {
    removeStorageKeys("T1", listOf("savedAccounts", "savedCredentials", "latestCredentials"))
  }

  fun refreshSavedAccountsFlow() {
    val list = synchronized(lock) {
      val raw = prefs.getString("shared_savedAccounts", null)
        ?: prefs.getString("shared_savedCredentials", null)
      if (raw.isNullOrBlank()) {
        emptyList()
      } else {
        runCatching {
          val arr = JSONArray(raw)
          buildList {
            for (i in 0 until arr.length()) {
              val obj = arr.optJSONObject(i) ?: continue
              add(
                SavedAccountRecord(
                  phone = obj.optString("phone", ""),
                  password = obj.optString("password", ""),
                  twoFaKey = obj.optString("twoFaKey", ""),
                  initialGmail = obj.optString("initialGmail", ""),
                  email = obj.optString("email", ""),
                  username = obj.optString("username", ""),
                  country = obj.optString("country", "US"),
                  createdAt = obj.optString("createdAt", ""),
                )
              )
            }
          }
        }.getOrDefault(emptyList())
      }
    }
    _savedAccounts.value = list
  }

  fun saveDataUrlDownload(dataUrl: String, filename: String): Result<Uri> {
    return runCatching {
      val cleanName = filename.ifBlank { "meta_vault.xlsx" }
      val bytes = decodeDataUrlBytes(dataUrl)
        ?: throw IllegalArgumentException("Invalid download data URL")

      // Always write internal copy for quick sharing via FileProvider
      val internalFile = File(context.filesDir, cleanName)
      FileOutputStream(internalFile).use { it.write(bytes) }
      val internalUri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        internalFile
      )

      var publicUri: Uri? = null
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
          put(
            MediaStore.Downloads.MIME_TYPE,
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
          )
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
          resolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
          values.clear()
          values.put(MediaStore.Downloads.IS_PENDING, 0)
          resolver.update(uri, values, null, null)
          publicUri = uri
        }
      }

      val finalUri = publicUri ?: internalUri
      _lastExportedUri.value = internalUri
      finalUri
    }
  }

  fun buildShareXlsxIntent(): Intent? {
    val internalFile = File(context.filesDir, "meta_vault.xlsx")
    if (!internalFile.exists()) return null
    val uri = FileProvider.getUriForFile(
      context,
      "${context.packageName}.fileprovider",
      internalFile
    )
    return Intent(Intent.ACTION_SEND).apply {
      type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_SUBJECT, "Meta Auto Pro Vault Export")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }

  fun executeHttpRequest(
    url: String,
    method: String,
    headersJson: String,
    bodyStr: String?,
    bodyIsBase64: Boolean = false,
    returnBase64: Boolean = false,
  ): HttpBridgeResult {
    val reqBuilder = Request.Builder().url(url)
    val hdrObj = runCatching { JSONObject(headersJson) }.getOrDefault(JSONObject())
    val hdrKeys = hdrObj.keys()
    var contentType = "application/json; charset=utf-8"
    while (hdrKeys.hasNext()) {
      val k = hdrKeys.next()
      val v = hdrObj.optString(k, "")
      if (k.equals("content-type", ignoreCase = true) && v.isNotBlank()) {
        contentType = v
      }
      if (!k.equals("content-length", ignoreCase = true) && v.isNotBlank()) {
        reqBuilder.header(k, v)
      }
    }
    if (!hdrObj.has("User-Agent") && !hdrObj.has("user-agent")) {
      reqBuilder.header(
        "User-Agent",
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
      )
    }

    val upperMethod = method.uppercase().ifBlank { "GET" }
    if (upperMethod in setOf("POST", "PUT", "PATCH", "DELETE")) {
      val mediaType = contentType.toMediaTypeOrNull()
      val body = if (bodyIsBase64 && !bodyStr.isNullOrEmpty()) {
        val rawBytes = Base64.decode(bodyStr, Base64.DEFAULT)
        rawBytes.toRequestBody(mediaType)
      } else {
        (bodyStr ?: "").toRequestBody(mediaType)
      }
      reqBuilder.method(upperMethod, body)
    } else {
      reqBuilder.method(upperMethod, null)
    }

    okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
      val respHeaders = JSONObject()
      for (name in response.headers.names()) {
        respHeaders.put(name.lowercase(), response.headers[name] ?: "")
      }
      val rawBytes = response.body?.bytes() ?: ByteArray(0)
      val respBody = if (returnBase64) "" else String(rawBytes, Charsets.UTF_8)
      val respB64 = if (returnBase64) Base64.encodeToString(rawBytes, Base64.NO_WRAP) else null
      return HttpBridgeResult(
        status = response.code,
        statusText = response.message.ifBlank { "OK" },
        headers = respHeaders,
        body = respBody,
        bodyBase64 = respB64,
      )
    }
  }

  private fun decodeDataUrlBytes(dataUrl: String): ByteArray? {
    val commaIdx = dataUrl.indexOf(',')
    if (commaIdx < 0) return null
    val meta = dataUrl.substring(0, commaIdx)
    val payload = dataUrl.substring(commaIdx + 1)
    return if (meta.contains(";base64", ignoreCase = true)) {
      Base64.decode(payload, Base64.DEFAULT)
    } else {
      Uri.decode(payload).toByteArray(Charsets.UTF_8)
    }
  }

  private fun parseJsonValue(raw: String): Any {
    val trimmed = raw.trim()
    return when {
      trimmed == "null" -> JSONObject.NULL
      trimmed == "true" -> true
      trimmed == "false" -> false
      trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.getOrDefault(trimmed)
      trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrDefault(trimmed)
      trimmed.startsWith("\"") -> runCatching { JSONObject("{\"v\":$trimmed}").get("v") }.getOrDefault(trimmed)
      else -> trimmed.toDoubleOrNull()?.let { d ->
        if (d % 1.0 == 0.0 && d in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) {
          d.toLong()
        } else {
          d
        }
      } ?: trimmed
    }
  }

  private fun serializeJsonValue(value: Any?): String {
    return when (value) {
      null, JSONObject.NULL -> "null"
      is Boolean, is Number, is JSONObject, is JSONArray -> value.toString()
      is String -> JSONObject.quote(value)
      else -> JSONObject.quote(value.toString())
    }
  }
}
