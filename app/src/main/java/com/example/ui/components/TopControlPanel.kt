package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.BorderGlass
import com.example.ui.theme.BorderSubtle
import com.example.ui.theme.CyberRed
import com.example.ui.theme.DeepDarkBg
import com.example.ui.theme.DeepSpaceBg
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonBlueDim
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.NeonGreenDim
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

private data class CountryChipOption(
  val code: String,
  val dial: String,
)

private val COUNTRY_OPTIONS = listOf(
  CountryChipOption("US", "+1"),
  CountryChipOption("CA", "+1"),
  CountryChipOption("BD", "+880"),
  CountryChipOption("JP", "+81"),
)

@Composable
fun TopControlPanel(
  password: String,
  selectedCountry: String,
  isAnyRunning: Boolean,
  savedCount: Int,
  activeExtensionsCount: Int,
  captchaAutoAssist: Boolean,
  statusBanner: String?,
  onPasswordChange: (String) -> Unit,
  onCountrySelected: (String) -> Unit,
  onStartBoth: () -> Unit,
  onStopBoth: () -> Unit,
  onOpenVault: () -> Unit,
  onOpenExtensions: () -> Unit,
  onDismissBanner: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var passwordVisible by remember { mutableStateOf(false) }
  var panelCollapsed by remember { mutableStateOf(false) }

  val glassGradient = Brush.linearGradient(
    colors = listOf(
      GlassSurfaceElevated,
      GlassSurface,
      Color(0xD90B1220),
    )
  )

  Box(
    modifier = modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(18.dp))
      .background(glassGradient)
      .border(
        width = 1.dp,
        brush = Brush.horizontalGradient(
          listOf(
            NeonGreen.copy(alpha = 0.45f),
            NeonBlue.copy(alpha = 0.45f),
          )
        ),
        shape = RoundedCornerShape(18.dp),
      )
      .padding(horizontal = 12.dp, vertical = 10.dp)
  ) {
    Column(modifier = Modifier.fillMaxWidth()) {
      // Brand + Vault + Extensions + Collapse row
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.weight(1f),
        ) {
          Box(
            modifier = Modifier
              .size(28.dp)
              .clip(RoundedCornerShape(8.dp))
              .background(NeonGreenDim)
              .border(1.dp, NeonGreen.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Filled.Bolt,
              contentDescription = null,
              tint = NeonGreen,
              modifier = Modifier.size(18.dp),
            )
          }
          Spacer(modifier = Modifier.width(8.dp))
          Column {
            Text(
              text = stringResource(R.string.app_name),
              style = MaterialTheme.typography.titleMedium,
              color = TextPrimary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = if (isAnyRunning) "TRIPLE ENGINE ACTIVE" else "TRIPLE WEBVIEW READY",
              style = MaterialTheme.typography.labelSmall,
              color = if (isAnyRunning) NeonGreen else NeonBlue,
              maxLines = 1,
            )
          }
        }

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          // Vault Badge Pill
          Surface(
            onClick = onOpenVault,
            shape = RoundedCornerShape(10.dp),
            color = NeonGreenDim,
            border = BorderStroke(1.dp, NeonGreen.copy(alpha = 0.45f)),
            modifier = Modifier
              .heightIn(min = 36.dp)
              .testTag("vault_badge_button"),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Icon(
                imageVector = Icons.Filled.TableChart,
                contentDescription = "Open Vault",
                tint = NeonGreen,
                modifier = Modifier.size(14.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = "Vault ($savedCount)",
                style = MaterialTheme.typography.labelMedium,
                color = NeonGreen,
              )
            }
          }

          // Extension ZIP / Captcha Pill
          Surface(
            onClick = onOpenExtensions,
            shape = RoundedCornerShape(10.dp),
            color = NeonBlueDim,
            border = BorderStroke(1.dp, NeonBlue.copy(alpha = 0.5f)),
            modifier = Modifier
              .heightIn(min = 36.dp)
              .testTag("extensions_badge_button"),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Icon(
                imageVector = if (activeExtensionsCount > 0) Icons.Filled.FolderZip else Icons.Filled.Extension,
                contentDescription = "Extension ZIP & Captcha",
                tint = NeonBlue,
                modifier = Modifier.size(14.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = if (captchaAutoAssist || activeExtensionsCount > 0) {
                  "EXT ${activeExtensionsCount + if (captchaAutoAssist) 1 else 0}"
                } else {
                  "ZIP"
                },
                style = MaterialTheme.typography.labelMedium,
                color = NeonBlue,
              )
            }
          }

          IconButton(
            onClick = { panelCollapsed = !panelCollapsed },
            modifier = Modifier
              .size(36.dp)
              .testTag("collapse_controls_button"),
          ) {
            Icon(
              imageVector = if (panelCollapsed) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
              contentDescription = if (panelCollapsed) "Expand Controls" else "Collapse Controls",
              tint = TextSecondary,
            )
          }
        }
      }

      AnimatedVisibility(visible = !panelCollapsed) {
        Column(modifier = Modifier.fillMaxWidth()) {
          Spacer(modifier = Modifier.height(8.dp))

          // Password + Country Chips Row
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = password,
              onValueChange = onPasswordChange,
              singleLine = true,
              placeholder = {
                Text(
                  text = stringResource(R.string.label_password_hint),
                  style = MaterialTheme.typography.bodySmall,
                  color = TextMuted,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              },
              leadingIcon = {
                Icon(
                  imageVector = Icons.Filled.Key,
                  contentDescription = null,
                  tint = NeonBlue,
                  modifier = Modifier.size(16.dp),
                )
              },
              trailingIcon = {
                IconButton(
                  onClick = { passwordVisible = !passwordVisible },
                  modifier = Modifier.testTag("toggle_password_visibility"),
                ) {
                  Icon(
                    imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = "Toggle password visibility",
                    tint = TextSecondary,
                    modifier = Modifier.size(16.dp),
                  )
                }
              },
              visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary),
              colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = NeonGreen,
                unfocusedBorderColor = BorderGlass,
                focusedContainerColor = DeepDarkBg.copy(alpha = 0.7f),
                unfocusedContainerColor = DeepDarkBg.copy(alpha = 0.55f),
                cursorColor = NeonGreen,
              ),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier
                .weight(1f)
                .testTag("password_input"),
            )
          }

          Spacer(modifier = Modifier.height(8.dp))

          // Country Selector Chips + Start Both Tabs Button
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              horizontalArrangement = Arrangement.spacedBy(5.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              COUNTRY_OPTIONS.forEach { option ->
                val isSelected = selectedCountry.equals(option.code, ignoreCase = true)
                Surface(
                  onClick = { onCountrySelected(option.code) },
                  shape = RoundedCornerShape(10.dp),
                  color = if (isSelected) NeonBlueDim else DeepDarkBg.copy(alpha = 0.65f),
                  border = BorderStroke(
                    width = 1.dp,
                    color = if (isSelected) NeonBlue else BorderSubtle,
                  ),
                  modifier = Modifier
                    .heightIn(min = 42.dp)
                    .testTag("country_chip_${option.code.lowercase()}"),
                ) {
                  Column(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                  ) {
                    Text(
                      text = option.code,
                      style = MaterialTheme.typography.labelMedium,
                      fontWeight = FontWeight.Bold,
                      color = if (isSelected) NeonBlue else TextPrimary,
                    )
                    Text(
                      text = option.dial,
                      style = MaterialTheme.typography.labelSmall,
                      fontSize = 9.sp,
                      color = if (isSelected) NeonBlue.copy(alpha = 0.9f) else TextMuted,
                    )
                  }
                }
              }
            }

            // Large Neon Green Start Both Tabs / Stop Both Tabs Button
            Button(
              onClick = { if (isAnyRunning) onStopBoth() else onStartBoth() },
              colors = ButtonDefaults.buttonColors(
                containerColor = if (isAnyRunning) CyberRed else NeonGreen,
                contentColor = if (isAnyRunning) TextPrimary else DeepSpaceBg,
              ),
              shape = RoundedCornerShape(12.dp),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
              modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .testTag("start_both_tabs_button"),
            ) {
              Icon(
                imageVector = if (isAnyRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = stringResource(if (isAnyRunning) R.string.label_stop_both else R.string.label_start_both),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }

      if (!statusBanner.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(6.dp))
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(NeonBlueDim)
            .border(1.dp, NeonBlue.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
            .clickable { onDismissBanner() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Box(
              modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(NeonGreen)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = statusBanner,
              style = MaterialTheme.typography.bodySmall,
              color = TextPrimary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          Text(
            text = "DISMISS",
            style = MaterialTheme.typography.labelSmall,
            color = NeonBlue,
          )
        }
      }
    }
  }
}
