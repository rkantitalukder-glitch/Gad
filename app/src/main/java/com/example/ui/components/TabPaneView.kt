package com.example.ui.components

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import com.example.engine.PaneViewModeOverride
import com.example.engine.TabAutomationSession
import com.example.engine.TabPaneState
import com.example.ui.theme.BorderGlass
import com.example.ui.theme.BorderSubtle
import com.example.ui.theme.CyberAmber
import com.example.ui.theme.CyberRed
import com.example.ui.theme.DeepDarkBg
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonBlueDim
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.NeonGreenDim
import com.example.ui.theme.NeonGreenText
import com.example.ui.theme.TerminalSurface
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun TabPaneView(
  session: TabAutomationSession,
  paneState: TabPaneState,
  isExpanded: Boolean,
  onToggleExpand: () -> Unit,
  onToggleRun: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val showingBrowser = paneState.shouldShowBrowser
  val accentColor = if (showingBrowser) NeonBlue else NeonGreen

  Column(
    modifier = modifier
      .clip(RoundedCornerShape(14.dp))
      .background(DeepDarkBg)
      .border(
        width = 1.dp,
        color = if (paneState.isRunning) accentColor.copy(alpha = 0.65f) else BorderSubtle,
        shape = RoundedCornerShape(14.dp),
      )
      .testTag("tab_pane_${paneState.tabKey.lowercase()}")
  ) {
    // Compact 2-Row Pane Header designed cleanly for 3 side-by-side columns
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .background(GlassSurfaceElevated)
        .padding(horizontal = 6.dp, vertical = 4.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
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
              .size(7.dp)
              .clip(CircleShape)
              .background(
                when {
                  paneState.isRunning && showingBrowser -> NeonBlue
                  paneState.isRunning -> NeonGreen
                  else -> TextMuted
                }
              )
          )
          Spacer(modifier = Modifier.width(4.dp))
          Text(
            text = "${paneState.tabKey} #${paneState.taskCount}",
            style = MaterialTheme.typography.labelMedium,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(1.dp),
        ) {
          IconButton(
            onClick = onToggleRun,
            modifier = Modifier
              .size(26.dp)
              .testTag("toggle_run_${paneState.tabKey.lowercase()}"),
          ) {
            Icon(
              imageVector = if (paneState.isRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
              contentDescription = if (paneState.isRunning) "Stop ${paneState.tabKey}" else "Start ${paneState.tabKey}",
              tint = if (paneState.isRunning) CyberRed else NeonGreen,
              modifier = Modifier.size(15.dp),
            )
          }

          IconButton(
            onClick = onToggleExpand,
            modifier = Modifier
              .size(26.dp)
              .testTag("expand_${paneState.tabKey.lowercase()}"),
          ) {
            Icon(
              imageVector = if (isExpanded) Icons.Filled.CloseFullscreen else Icons.Filled.OpenInFull,
              contentDescription = if (isExpanded) "Restore Split View" else "Expand ${paneState.tabKey}",
              tint = TextSecondary,
              modifier = Modifier.size(13.dp),
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        // Conditional View Toggle Pill (AUTO / TERM / WEB)
        Surface(
          onClick = { session.toggleViewOverride() },
          shape = RoundedCornerShape(5.dp),
          color = if (showingBrowser) NeonBlueDim else NeonGreenDim,
          border = BorderStroke(0.8.dp, accentColor.copy(alpha = 0.55f)),
          modifier = Modifier.testTag("toggle_view_${paneState.tabKey.lowercase()}"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = if (showingBrowser) Icons.Filled.Public else Icons.Filled.Terminal,
              contentDescription = "Switch Terminal or Browser view",
              tint = accentColor,
              modifier = Modifier.size(10.dp),
            )
            Spacer(modifier = Modifier.width(2.dp))
            Text(
              text = when (paneState.viewOverride) {
                PaneViewModeOverride.AUTO -> if (showingBrowser) "MUSE" else "TERM"
                PaneViewModeOverride.FORCE_BROWSER -> "WEB"
                PaneViewModeOverride.FORCE_TERMINAL -> "LOG"
              },
              style = MaterialTheme.typography.labelSmall,
              fontSize = 8.sp,
              color = accentColor,
            )
          }
        }

        Text(
          text = paneState.currentStep,
          style = MaterialTheme.typography.labelSmall,
          fontSize = 9.sp,
          color = accentColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )

        IconButton(
          onClick = { session.reloadCurrentPage() },
          modifier = Modifier
            .size(22.dp)
            .testTag("reload_${paneState.tabKey.lowercase()}"),
        ) {
          Icon(
            imageVector = Icons.Filled.Refresh,
            contentDescription = "Reload ${paneState.tabKey}",
            tint = TextSecondary,
            modifier = Modifier.size(13.dp),
          )
        }
      }
    }

    // Pane Body: Always-mounted WebView behind Conditional Hacker Terminal Overlay
    Box(
      modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
        .background(TerminalSurface)
    ) {
      // CRITICAL: Keep TargetWebView mounted at full pane size even when Terminal overlay is active,
      // so helpers.js DOM visibility & getBoundingClientRect() checks always succeed!
      key(paneState.webViewGeneration) {
        AndroidView(
          factory = { hostContext ->
            val wv: WebView = session.getOrCreateTargetWebView(hostContext)
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.layoutParams = ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
            wv
          },
          modifier = Modifier
            .fillMaxSize()
            .zIndex(0f)
            .testTag("webview_${paneState.tabKey.lowercase()}"),
        )
      }

      // Live floating URL strip when Muse AI Full Browser is active
      if (showingBrowser) {
        Box(
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .zIndex(1f)
            .background(Color(0xCC06090F))
            .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = paneState.currentUrl.removePrefix("https://"),
              style = MaterialTheme.typography.labelSmall,
              color = NeonBlue,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            if (paneState.viewOverride != PaneViewModeOverride.AUTO) {
              Surface(
                onClick = { session.resetViewToAuto() },
                shape = RoundedCornerShape(4.dp),
                color = NeonBlueDim,
              ) {
                Text(
                  text = "AUTO",
                  style = MaterialTheme.typography.labelSmall,
                  fontSize = 9.sp,
                  color = NeonBlue,
                  modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                )
              }
            }
          }
        }
      }

      // STEP 4: Hacker-style Terminal Panel (shown during Meta work, hidden on Muse AI)
      androidx.compose.animation.AnimatedVisibility(
        visible = !showingBrowser,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
          .fillMaxSize()
          .zIndex(2f),
      ) {
        HackerTerminalOverlay(
          paneState = paneState,
          onResetAuto = { session.resetViewToAuto() },
        )
      }
    }
  }
}

@Composable
private fun HackerTerminalOverlay(
  paneState: TabPaneState,
  onResetAuto: () -> Unit,
) {
  val listState = rememberLazyListState()

  LaunchedEffect(paneState.logs.size) {
    if (paneState.logs.isNotEmpty()) {
      listState.animateScrollToItem(paneState.logs.size - 1)
    }
  }

  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(TerminalSurface)
      .padding(8.dp)
      .testTag("terminal_overlay_${paneState.tabKey.lowercase()}")
  ) {
    // Terminal prompt header
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(8.dp))
        .background(Color(0xFF0A111D))
        .border(1.dp, BorderGlass, RoundedCornerShape(8.dp))
        .padding(horizontal = 8.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "root@meta-pro:~# [${paneState.tabKey}]",
          fontFamily = JetBrainsMonoFontFamily,
          fontSize = 10.sp,
          fontWeight = FontWeight.Bold,
          color = NeonGreen,
          maxLines = 1,
        )
        Text(
          text = "> step: ${paneState.currentStep}",
          fontFamily = JetBrainsMonoFontFamily,
          fontSize = 10.sp,
          color = if (paneState.isRunning) NeonGreenText else TextSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (paneState.viewOverride != PaneViewModeOverride.AUTO) {
        Surface(
          onClick = onResetAuto,
          shape = RoundedCornerShape(5.dp),
          color = NeonGreenDim,
        ) {
          Text(
            text = "AUTO",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 9.sp,
            color = NeonGreen,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(6.dp))

    if (paneState.logs.isEmpty()) {
      Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.CenterStart,
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = "> [${paneState.tabKey}] Meta Auto Pro terminal ready.",
            fontFamily = JetBrainsMonoFontFamily,
            fontSize = 11.sp,
            color = NeonGreen,
          )
          Text(
            text = "> Meta form tasks run silently here.",
            fontFamily = JetBrainsMonoFontFamily,
            fontSize = 10.sp,
            color = NeonGreenText.copy(alpha = 0.8f),
          )
          Text(
            text = "> Switches to Full WebView on Muse AI.",
            fontFamily = JetBrainsMonoFontFamily,
            fontSize = 10.sp,
            color = NeonBlue,
          )
        }
      }
    } else {
      LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        items(paneState.logs, key = { it.id }) { line ->
          val msgColor = when {
            line.message.contains("error", ignoreCase = true) ||
              line.message.contains("failed", ignoreCase = true) ||
              line.message.contains("denied", ignoreCase = true) -> CyberRed
            line.message.contains("warn", ignoreCase = true) ||
              line.message.contains("retry", ignoreCase = true) ||
              line.message.contains("reloading", ignoreCase = true) -> CyberAmber
            else -> NeonGreenText
          }

          Text(
            text = "[${line.timestamp}] > ${line.message}",
            fontFamily = JetBrainsMonoFontFamily,
            fontSize = 10.sp,
            lineHeight = 14.sp,
            color = msgColor,
          )
        }
      }
    }
  }
}
