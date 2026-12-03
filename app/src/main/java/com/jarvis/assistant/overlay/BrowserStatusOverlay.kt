package com.jarvis.assistant.overlay

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.BrowserAutomationState
import com.jarvis.assistant.automation.BrowserAutomationUiState
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.LocalJarvisGlass

/**
 * Floating live automation status capsule with quick Pause/Resume, Done (handover resume), and Stop controls.
 */
@Composable
fun BrowserStatusOverlay(
    uiState: BrowserAutomationUiState,
    onDoneHandover: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalJarvisGlass.current
    val isHandover = uiState.state == BrowserAutomationState.HANDOVER_REQUIRED ||
        uiState.state == BrowserAutomationState.USER_CONTROL

    val stateColor = when (uiState.state) {
        BrowserAutomationState.NAVIGATING,
        BrowserAutomationState.RESUMING -> glass.accentCyan
        BrowserAutomationState.WAITING_TIMER -> glass.accentAmber
        BrowserAutomationState.HANDLING_AD,
        BrowserAutomationState.COMPLETED -> glass.correctAccent
        BrowserAutomationState.HANDOVER_REQUIRED,
        BrowserAutomationState.USER_CONTROL -> glass.accentIndigo
        BrowserAutomationState.FAILED -> glass.wrongAccent
        BrowserAutomationState.IDLE -> glass.secondaryInk
    }

    AppleGlassPillSurface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .testTag("browser_status_overlay"),
        cornerRadius = 20.dp,
        tonal = true
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(stateColor, CircleShape)
            )

            Text(
                text = uiState.statusMessage,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = glass.primaryInk,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .testTag("browser_status_text")
            )

            if (uiState.blockedAdCount > 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = glass.correctTint
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = stringResource(R.string.desc_blocked_ads_badge),
                            tint = glass.correctAccent,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "${uiState.blockedAdCount}",
                            style = MaterialTheme.typography.labelMedium,
                            color = glass.primaryInk
                        )
                    }
                }
            }

            if (isHandover) {
                Button(
                    onClick = onDoneHandover,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = glass.accentBlue,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("browser_handover_done_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = stringResource(R.string.desc_done_handover),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = stringResource(R.string.browser_action_done))
                }
            } else {
                IconButton(
                    onClick = onPauseResume,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("browser_pause_resume_button")
                ) {
                    Icon(
                        imageVector = if (uiState.isAutomationActive) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        contentDescription = stringResource(
                            if (uiState.isAutomationActive) R.string.browser_action_pause
                            else R.string.browser_action_resume
                        ),
                        tint = glass.primaryInk
                    )
                }
            }

            if (uiState.isAutomationActive || isHandover) {
                IconButton(
                    onClick = onStop,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("browser_stop_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.browser_action_stop),
                        tint = glass.secondaryInk
                    )
                }
            }
        }
    }
}
