package com.awd.teledrive.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.awd.teledrive.R
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Signals that the first screen after start-up has something to show (Home has its folders),
 * so the start-up splash can go away.
 */
object StartupGate {
    val homeReady = MutableStateFlow(false)
}

/**
 * Full-screen start-up cover: a plain white screen (dark in dark mode) with the TeleNest logo in
 * the middle, shown until the app knows whether the user is signed in and Home has its folders.
 * Covers everything underneath, so nothing half-loaded (or the login form) flashes at start.
 */
@Composable
fun StartupSplash(visible: Boolean) {
    AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.EnterTransition.None,
        exit = fadeOut(animationSpec = tween(220))
    ) {
        val background = if (isSystemInDarkTheme()) Color(0xFF111318) else Color.White
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(background)
                // Swallow touches while the cover is shown.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_telenest_logo),
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier.size(112.dp)
            )
        }
    }
}
