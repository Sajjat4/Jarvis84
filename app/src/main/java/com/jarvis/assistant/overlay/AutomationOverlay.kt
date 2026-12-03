package com.jarvis.assistant.overlay

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.automation.BrowserAutomationState
import com.jarvis.assistant.automation.BrowserAutomationUiState
import com.jarvis.assistant.security.SavedOriginCredential
import com.jarvis.assistant.security.SmartPasswordCard

/**
 * Coordinates all non-blocking automation overlays above the Android WebView:
 * 1) VirtualCursorOverlay (animated pointer + click ripple)
 * 2) BrowserStatusOverlay (floating glass pill + Done/Pause/Stop)
 * 3) SmartPasswordCard (domain-scoped credential modal when needed)
 */
@Composable
fun AutomationOverlay(
    uiState: BrowserAutomationUiState,
    onDoneHandover: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onRequestSavedCredential: () -> SavedOriginCredential?,
    onSubmitPasswordCard: (email: String, password: String, saveToVault: Boolean, onError: (String) -> Unit) -> Unit,
    onDismissPasswordCard: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        VirtualCursorOverlay(
            cursor = uiState.cursor,
            modifier = Modifier.fillMaxSize()
        )

        if (uiState.state != BrowserAutomationState.IDLE || uiState.blockedAdCount > 0) {
            BrowserStatusOverlay(
                uiState = uiState,
                onDoneHandover = onDoneHandover,
                onPauseResume = onPauseResume,
                onStop = onStop,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }

        val cardRequest = uiState.passwordCard
        if (cardRequest != null) {
            SmartPasswordCard(
                request = cardRequest,
                onRequestSavedCredential = onRequestSavedCredential,
                onSubmit = onSubmitPasswordCard,
                onDismissToManual = onDismissPasswordCard,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
