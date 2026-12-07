package com.example.viewmodel

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.SavedAccountRecord
import com.example.data.VaultStorage
import com.example.engine.ExtensionRuntimeHost
import com.example.engine.ExtensionZipManager
import com.example.engine.InstalledZipExtension
import com.example.engine.TabAutomationSession
import com.example.engine.TabPaneState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AutomationViewModel(application: Application) : AndroidViewModel(application) {

  val vaultStorage = VaultStorage(application)
  val extensionZipManager = ExtensionZipManager(application)
  val extensionRuntimeHost = ExtensionRuntimeHost(application, vaultStorage, extensionZipManager)

  private val _password = MutableStateFlow(vaultStorage.getSavedPassword())
  val password: StateFlow<String> = _password.asStateFlow()

  private val _selectedCountry = MutableStateFlow(vaultStorage.getSavedCountry())
  val selectedCountry: StateFlow<String> = _selectedCountry.asStateFlow()

  private val _statusBanner = MutableStateFlow<String?>(null)
  val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

  private val _expandedPane = MutableStateFlow<String?>(null)
  val expandedPane: StateFlow<String?> = _expandedPane.asStateFlow()

  val savedAccounts: StateFlow<List<SavedAccountRecord>> = vaultStorage.savedAccounts
  val installedExtensions: StateFlow<List<InstalledZipExtension>> = extensionZipManager.extensions
  val captchaAutoAssistEnabled: StateFlow<Boolean> = extensionZipManager.captchaAutoAssistEnabled

  val sessionT1 = TabAutomationSession(
    context = application,
    tabKey = "T1",
    initialTabId = 101,
    profileName = "profile_t1",
    vaultStorage = vaultStorage,
    extensionZipManager = extensionZipManager,
    extensionRuntimeHost = extensionRuntimeHost,
    onVaultUpdated = {
      vaultStorage.refreshSavedAccountsFlow()
    },
  )

  val sessionT2 = TabAutomationSession(
    context = application,
    tabKey = "T2",
    initialTabId = 201,
    profileName = "profile_t2",
    vaultStorage = vaultStorage,
    extensionZipManager = extensionZipManager,
    extensionRuntimeHost = extensionRuntimeHost,
    onVaultUpdated = {
      vaultStorage.refreshSavedAccountsFlow()
    },
  )

  val sessionT3 = TabAutomationSession(
    context = application,
    tabKey = "T3",
    initialTabId = 301,
    profileName = "profile_t3",
    vaultStorage = vaultStorage,
    extensionZipManager = extensionZipManager,
    extensionRuntimeHost = extensionRuntimeHost,
    onVaultUpdated = {
      vaultStorage.refreshSavedAccountsFlow()
    },
  )

  val stateT1: StateFlow<TabPaneState> = sessionT1.state
  val stateT2: StateFlow<TabPaneState> = sessionT2.state
  val stateT3: StateFlow<TabPaneState> = sessionT3.state

  fun updatePassword(newPassword: String) {
    _password.value = newPassword
    vaultStorage.setSavedPassword(newPassword)
  }

  fun selectCountry(countryCode: String) {
    val norm = countryCode.uppercase()
    _selectedCountry.value = norm
    vaultStorage.setSavedCountry(norm)
    sessionT1.setCountry(norm)
    sessionT2.setCountry(norm)
    sessionT3.setCountry(norm)
  }

  fun startBothTabs() {
    val pwd = _password.value
    if (pwd.length < 6) {
      _statusBanner.value = "Password must be at least 6 characters"
      return
    }
    _statusBanner.value = null
    val country = _selectedCountry.value
    sessionT1.startAutomation(pwd, country)
    sessionT2.startAutomation(pwd, country)
    sessionT3.startAutomation(pwd, country)
  }

  fun stopBothTabs() {
    sessionT1.stopAutomation()
    sessionT2.stopAutomation()
    sessionT3.stopAutomation()
    _statusBanner.value = "Stopped T1, T2 and T3 automation"
  }

  fun toggleSingleTab(tabKey: String) {
    val session = when (tabKey) {
      "T1" -> sessionT1
      "T2" -> sessionT2
      else -> sessionT3
    }
    if (session.state.value.isRunning) {
      session.stopAutomation()
    } else {
      val pwd = _password.value
      if (pwd.length < 6) {
        _statusBanner.value = "Password must be at least 6 characters"
        return
      }
      session.startAutomation(pwd, _selectedCountry.value)
    }
  }

  fun togglePaneExpanded(tabKey: String) {
    _expandedPane.value = if (_expandedPane.value == tabKey) null else tabKey
  }

  fun exportVaultXlsx(onShareIntentReady: ((Intent) -> Unit)? = null) {
    viewModelScope.launch {
      val res = sessionT1.exportXlsxFromEngine()
      res.fold(
        onSuccess = { count ->
          _statusBanner.value = "Exported meta_vault.xlsx ($count accounts)"
          vaultStorage.buildShareXlsxIntent()?.let { intent ->
            onShareIntentReady?.invoke(intent)
          }
        },
        onFailure = { err ->
          _statusBanner.value = err.message ?: "No saved accounts to export"
        }
      )
    }
  }

  fun clearVault() {
    vaultStorage.clearVaultAccounts()
    _statusBanner.value = "Vault cleared"
  }

  fun importExtensionZip(uri: Uri) {
    viewModelScope.launch {
      val name = resolveDisplayName(uri)
      val res = extensionZipManager.importExtensionZip(uri, name)
      res.fold(
        onSuccess = { ext ->
          _statusBanner.value = "Loaded extension: ${ext.name} (${ext.rules.size} rule(s))"
        },
        onFailure = { err ->
          _statusBanner.value = "ZIP import failed: ${err.message}"
        }
      )
    }
  }

  fun toggleExtensionEnabled(id: String, enabled: Boolean) {
    extensionZipManager.toggleExtensionEnabled(id, enabled)
  }

  fun removeExtension(id: String) {
    extensionZipManager.removeExtension(id)
  }

  fun setCaptchaAutoAssist(enabled: Boolean) {
    extensionZipManager.setCaptchaAutoAssistEnabled(enabled)
  }

  fun dismissStatusBanner() {
    _statusBanner.value = null
  }

  private fun resolveDisplayName(uri: Uri): String? {
    val ctx = getApplication<Application>()
    return runCatching {
      ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
      }
    }.getOrNull()
  }

  override fun onCleared() {
    super.onCleared()
    sessionT1.destroy()
    sessionT2.destroy()
    sessionT3.destroy()
    extensionRuntimeHost.destroy()
  }
}
