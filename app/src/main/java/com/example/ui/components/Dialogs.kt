package com.example.ui.components

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.example.R
import com.example.data.SavedAccountRecord
import com.example.engine.ExtensionRuntimeHost
import com.example.engine.InstalledZipExtension
import com.example.ui.theme.BorderGlass
import com.example.ui.theme.BorderSubtle
import com.example.ui.theme.CyberRed
import com.example.ui.theme.DeepDarkBg
import com.example.ui.theme.DeepSpaceBg
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonBlueDim
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.NeonGreenDim
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

const val LIMEWIRE_EXTENSION_URL = "https://limewire.com/d/EYht9#KrbrYP5UuV"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultBottomSheet(
  accounts: List<SavedAccountRecord>,
  onExportXlsx: () -> Unit,
  onClearVault: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val clipboard = LocalClipboardManager.current

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = GlassSurfaceElevated,
    contentColor = TextPrimary,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
        .padding(bottom = 24.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column {
          Text(
            text = "Saved Vault (${accounts.size})",
            style = MaterialTheme.typography.titleLarge,
            color = TextPrimary,
          )
          Text(
            text = "Phone, Password, 2FA Secret & Meta Email",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
          )
        }
        if (accounts.isNotEmpty()) {
          TextButton(
            onClick = onClearVault,
            modifier = Modifier.testTag("clear_vault_button"),
          ) {
            Icon(
              imageVector = Icons.Filled.DeleteOutline,
              contentDescription = null,
              tint = CyberRed,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = stringResource(R.string.label_clear_vault), color = CyberRed)
          }
        }
      }

      Spacer(modifier = Modifier.height(12.dp))

      Button(
        onClick = onExportXlsx,
        enabled = accounts.isNotEmpty(),
        colors = ButtonDefaults.buttonColors(
          containerColor = NeonGreen,
          contentColor = DeepSpaceBg,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp)
          .testTag("export_xlsx_button"),
      ) {
        Icon(imageVector = Icons.Filled.Download, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = "Export & Share meta_vault.xlsx", style = MaterialTheme.typography.labelLarge)
        Spacer(modifier = Modifier.width(6.dp))
        Icon(imageVector = Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
      }

      Spacer(modifier = Modifier.height(14.dp))

      if (accounts.isEmpty()) {
        Text(
          text = "No completed accounts saved yet. Completed cycles appear here and auto-save to meta_vault.xlsx.",
          style = MaterialTheme.typography.bodyMedium,
          color = TextMuted,
          modifier = Modifier.padding(vertical = 18.dp),
        )
      } else {
        LazyColumn(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          itemsIndexed(accounts.reversed()) { idx, item ->
            val summary = "${item.phone} | ${item.password} | 2FA: ${item.twoFaKey}"
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(DeepDarkBg)
                .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                .padding(12.dp)
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = "#${accounts.size - idx} • ${item.country} • ${item.phone}",
                  style = MaterialTheme.typography.titleSmall,
                  color = NeonGreen,
                  modifier = Modifier.weight(1f),
                )
                IconButton(
                  onClick = { clipboard.setText(AnnotatedString(summary)) },
                  modifier = Modifier.size(36.dp),
                ) {
                  Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = "Copy account credentials",
                    tint = NeonBlue,
                    modifier = Modifier.size(16.dp),
                  )
                }
              }
              Text(
                text = "2FA: ${item.twoFaKey}",
                fontFamily = JetBrainsMonoFontFamily,
                style = MaterialTheme.typography.bodySmall,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = "User: ${item.username} | Email: ${item.email}",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtensionManagerBottomSheet(
  captchaAutoAssist: Boolean,
  extensions: List<InstalledZipExtension>,
  onToggleCaptchaAutoAssist: (Boolean) -> Unit,
  onPickExtensionZip: () -> Unit,
  onOpenLimewireLink: () -> Unit,
  onToggleExtension: (String, Boolean) -> Unit,
  onOpenExtensionConfig: (InstalledZipExtension) -> Unit,
  onRemoveExtension: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = GlassSurfaceElevated,
    contentColor = TextPrimary,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
        .padding(bottom = 24.dp)
    ) {
      Text(
        text = "Chrome Extension (.zip) & Captcha",
        style = MaterialTheme.typography.titleLarge,
        color = TextPrimary,
      )
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = "Runs Chrome extension background workers & all-frames content scripts (including reCAPTCHA iframes) in T1 & T2.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
      )

      Spacer(modifier = Modifier.height(14.dp))

      // Built-in Captcha Auto-Assist card
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(12.dp))
          .background(NeonGreenDim)
          .border(1.dp, NeonGreen.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
          .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
          Icon(
            imageVector = Icons.Filled.Shield,
            contentDescription = null,
            tint = NeonGreen,
            modifier = Modifier.size(22.dp),
          )
          Spacer(modifier = Modifier.width(10.dp))
          Column {
            Text(
              text = "Built-in Captcha Auto-Assist",
              style = MaterialTheme.typography.titleSmall,
              color = TextPrimary,
              fontWeight = FontWeight.Bold,
            )
            Text(
              text = "Auto-clicks reCAPTCHA & Turnstile checkpoints",
              style = MaterialTheme.typography.bodySmall,
              color = TextSecondary,
            )
          }
        }
        Switch(
          checked = captchaAutoAssist,
          onCheckedChange = onToggleCaptchaAutoAssist,
          colors = SwitchDefaults.colors(
            checkedThumbColor = DeepSpaceBg,
            checkedTrackColor = NeonGreen,
          ),
          modifier = Modifier.testTag("captcha_assist_switch"),
        )
      }

      Spacer(modifier = Modifier.height(12.dp))

      // Action buttons: Download from LimeWire + Import .zip
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedButton(
          onClick = onOpenLimewireLink,
          border = BorderStroke(1.dp, NeonBlue),
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("open_limewire_button"),
        ) {
          Icon(
            imageVector = Icons.Filled.OpenInBrowser,
            contentDescription = null,
            tint = NeonBlue,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = "Get ZIP Link", color = NeonBlue, maxLines = 1)
        }

        Button(
          onClick = onPickExtensionZip,
          colors = ButtonDefaults.buttonColors(
            containerColor = NeonBlue,
            contentColor = DeepSpaceBg,
          ),
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier
            .weight(1.1f)
            .height(48.dp)
            .testTag("import_extension_zip_button"),
        ) {
          Icon(
            imageVector = Icons.Filled.FolderZip,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = "Import .zip", style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
      }

      Spacer(modifier = Modifier.height(14.dp))

      Text(
        text = "Imported Extensions (${extensions.size})",
        style = MaterialTheme.typography.titleSmall,
        color = TextPrimary,
      )
      Spacer(modifier = Modifier.height(8.dp))

      if (extensions.isEmpty()) {
        Text(
          text = "No custom .zip extensions imported yet. Download your captcha extension .zip using \"Get ZIP Link\" and import it above.",
          style = MaterialTheme.typography.bodySmall,
          color = TextMuted,
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(DeepDarkBg)
            .border(1.dp, BorderGlass, RoundedCornerShape(10.dp))
            .padding(12.dp),
        )
      } else {
        LazyColumn(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          itemsIndexed(extensions) { _, ext ->
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(DeepDarkBg)
                .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "${ext.name} (v${ext.version})",
                  style = MaterialTheme.typography.titleSmall,
                  color = TextPrimary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                val bgTag = if (ext.background.hasBackground) " + BG worker" else ""
                Text(
                  text = "${ext.rules.size} rule(s)$bgTag",
                  style = MaterialTheme.typography.bodySmall,
                  color = NeonBlue,
                )
              }
              Row(verticalAlignment = Alignment.CenterVertically) {
                if (ext.configEntryPath != null) {
                  IconButton(onClick = { onOpenExtensionConfig(ext) }) {
                    Icon(
                      imageVector = Icons.Filled.Settings,
                      contentDescription = "Open ${ext.name} settings",
                      tint = NeonBlue,
                    )
                  }
                }
                Switch(
                  checked = ext.enabled,
                  onCheckedChange = { onToggleExtension(ext.id, it) },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = DeepSpaceBg,
                    checkedTrackColor = NeonGreen,
                  ),
                )
                IconButton(onClick = { onRemoveExtension(ext.id) }) {
                  Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Remove extension",
                    tint = CyberRed,
                  )
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
fun ExtensionConfigWebViewDialog(
  extension: InstalledZipExtension,
  runtimeHost: ExtensionRuntimeHost,
  onDismiss: () -> Unit,
) {
  val entryPath = extension.configEntryPath ?: return
  Dialog(onDismissRequest = onDismiss) {
    Surface(
      shape = RoundedCornerShape(16.dp),
      color = GlassSurfaceElevated,
      border = BorderStroke(1.dp, NeonBlue.copy(alpha = 0.55f)),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Column(modifier = Modifier.fillMaxWidth()) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .background(DeepDarkBg)
            .padding(horizontal = 14.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = extension.name,
              style = MaterialTheme.typography.titleSmall,
              color = TextPrimary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = "Extension Settings / Popup",
              style = MaterialTheme.typography.bodySmall,
              color = NeonBlue,
            )
          }
          IconButton(onClick = onDismiss) {
            Icon(
              imageVector = Icons.Filled.Close,
              contentDescription = "Close extension settings",
              tint = TextSecondary,
            )
          }
        }

        AndroidView(
          factory = { ctx ->
            WebView(ctx).apply {
              layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
              )
              runtimeHost.configureExtensionPopupWebView(this, extension, entryPath)
            }
          },
          modifier = Modifier
            .fillMaxWidth()
            .height(440.dp),
        )
      }
    }
  }
}
