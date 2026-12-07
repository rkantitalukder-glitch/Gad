package com.example

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.engine.InstalledZipExtension
import com.example.ui.components.ExtensionConfigWebViewDialog
import com.example.ui.components.ExtensionManagerBottomSheet
import com.example.ui.components.LIMEWIRE_EXTENSION_URL
import com.example.ui.components.TabPaneView
import com.example.ui.components.TopControlPanel
import com.example.ui.components.VaultBottomSheet
import com.example.ui.theme.DeepDarkBg
import com.example.ui.theme.DeepSpaceBg
import com.example.ui.theme.MetaAutoProTheme
import com.example.viewmodel.AutomationViewModel

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
    )
    enableHighRefreshRate120Fps()
    setContent {
      MetaAutoProTheme {
        MetaAutoProApp()
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun enableHighRefreshRate120Fps() {
    runCatching {
      val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display ?: windowManager.defaultDisplay
      } else {
        windowManager.defaultDisplay
      }
      val modes = currentDisplay?.supportedModes ?: return
      val currentMode = currentDisplay.mode
      val sameResModes = modes.filter {
        it.physicalWidth == currentMode.physicalWidth &&
          it.physicalHeight == currentMode.physicalHeight
      }.ifEmpty { modes.toList() }

      val preferred120Mode = sameResModes
        .filter { it.refreshRate >= 119f }
        .minByOrNull { it.refreshRate }
        ?: sameResModes.maxByOrNull { it.refreshRate }
        ?: return

      val lp = window.attributes
      lp.preferredDisplayModeId = preferred120Mode.modeId
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        lp.preferredRefreshRate = preferred120Mode.refreshRate.coerceAtLeast(120f)
      }
      window.attributes = lp
    }
  }
}

@Composable
fun MetaAutoProApp(
  viewModel: AutomationViewModel = viewModel(),
) {
  val context = LocalContext.current

  val password by viewModel.password.collectAsStateWithLifecycle()
  val selectedCountry by viewModel.selectedCountry.collectAsStateWithLifecycle()
  val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
  val expandedPane by viewModel.expandedPane.collectAsStateWithLifecycle()
  val savedAccounts by viewModel.savedAccounts.collectAsStateWithLifecycle()
  val installedExtensions by viewModel.installedExtensions.collectAsStateWithLifecycle()
  val captchaAutoAssist by viewModel.captchaAutoAssistEnabled.collectAsStateWithLifecycle()

  val stateT1 by viewModel.stateT1.collectAsStateWithLifecycle()
  val stateT2 by viewModel.stateT2.collectAsStateWithLifecycle()
  val stateT3 by viewModel.stateT3.collectAsStateWithLifecycle()

  var showVaultSheet by remember { mutableStateOf(false) }
  var showExtensionsSheet by remember { mutableStateOf(false) }
  var activeConfigExtension by remember { mutableStateOf<InstalledZipExtension?>(null) }

  val zipPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocument()
  ) { uri: Uri? ->
    if (uri != null) {
      viewModel.importExtensionZip(uri)
    }
  }

  BackHandler(enabled = expandedPane != null) {
    expandedPane?.let { viewModel.togglePaneExpanded(it) }
  }

  val isAnyRunning = stateT1.isRunning || stateT2.isRunning || stateT3.isRunning
  val activeExtensionsCount = installedExtensions.count { it.enabled }

  Scaffold(
    containerColor = DeepDarkBg,
    contentWindowInsets = WindowInsets.safeDrawing,
    modifier = Modifier.fillMaxSize(),
  ) { innerPadding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .background(
          Brush.verticalGradient(
            colors = listOf(DeepSpaceBg, DeepDarkBg, DeepSpaceBg)
          )
        )
        .padding(innerPadding)
        .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
      // STEP 2: Top Glassmorphism Control Panel
      TopControlPanel(
        password = password,
        selectedCountry = selectedCountry,
        isAnyRunning = isAnyRunning,
        savedCount = savedAccounts.size,
        activeExtensionsCount = activeExtensionsCount,
        captchaAutoAssist = captchaAutoAssist,
        statusBanner = statusBanner,
        onPasswordChange = viewModel::updatePassword,
        onCountrySelected = viewModel::selectCountry,
        onStartBoth = viewModel::startBothTabs,
        onStopBoth = viewModel::stopBothTabs,
        onOpenVault = { showVaultSheet = true },
        onOpenExtensions = { showExtensionsSheet = true },
        onDismissBanner = viewModel::dismissStatusBanner,
      )

      Spacer(modifier = Modifier.height(8.dp))

      // STEP 3 & STEP 4: Side-by-Side Triple WebViews (T1, T2 & T3) with Conditional Terminal / Browser
      val weightT1 = when (expandedPane) {
        "T1" -> 0.74f
        "T2", "T3" -> 0.13f
        else -> 1f
      }
      val weightT2 = when (expandedPane) {
        "T2" -> 0.74f
        "T1", "T3" -> 0.13f
        else -> 1f
      }
      val weightT3 = when (expandedPane) {
        "T3" -> 0.74f
        "T1", "T2" -> 0.13f
        else -> 1f
      }

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        TabPaneView(
          session = viewModel.sessionT1,
          paneState = stateT1,
          isExpanded = expandedPane == "T1",
          onToggleExpand = { viewModel.togglePaneExpanded("T1") },
          onToggleRun = { viewModel.toggleSingleTab("T1") },
          modifier = Modifier
            .weight(weightT1)
            .fillMaxHeight(),
        )

        TabPaneView(
          session = viewModel.sessionT2,
          paneState = stateT2,
          isExpanded = expandedPane == "T2",
          onToggleExpand = { viewModel.togglePaneExpanded("T2") },
          onToggleRun = { viewModel.toggleSingleTab("T2") },
          modifier = Modifier
            .weight(weightT2)
            .fillMaxHeight(),
        )

        TabPaneView(
          session = viewModel.sessionT3,
          paneState = stateT3,
          isExpanded = expandedPane == "T3",
          onToggleExpand = { viewModel.togglePaneExpanded("T3") },
          onToggleRun = { viewModel.toggleSingleTab("T3") },
          modifier = Modifier
            .weight(weightT3)
            .fillMaxHeight(),
        )
      }
    }
  }

  if (showVaultSheet) {
    VaultBottomSheet(
      accounts = savedAccounts,
      onExportXlsx = {
        viewModel.exportVaultXlsx { shareIntent ->
          runCatching {
            context.startActivity(Intent.createChooser(shareIntent, "Share meta_vault.xlsx"))
          }
        }
      },
      onClearVault = viewModel::clearVault,
      onDismiss = { showVaultSheet = false },
    )
  }

  if (showExtensionsSheet) {
    ExtensionManagerBottomSheet(
      captchaAutoAssist = captchaAutoAssist,
      extensions = installedExtensions,
      onToggleCaptchaAutoAssist = viewModel::setCaptchaAutoAssist,
      onPickExtensionZip = {
        zipPickerLauncher.launch(
          arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
        )
      },
      onOpenLimewireLink = {
        runCatching {
          context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LIMEWIRE_EXTENSION_URL)))
        }
      },
      onToggleExtension = viewModel::toggleExtensionEnabled,
      onOpenExtensionConfig = { ext -> activeConfigExtension = ext },
      onRemoveExtension = viewModel::removeExtension,
      onDismiss = { showExtensionsSheet = false },
    )
  }

  activeConfigExtension?.let { ext ->
    ExtensionConfigWebViewDialog(
      extension = ext,
      runtimeHost = viewModel.extensionRuntimeHost,
      onDismiss = { activeConfigExtension = null },
    )
  }
}
