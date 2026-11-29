package com.cloudorz.openmonitor.service

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Full-screen, touch-through red frame pulsed briefly when an alert fires.
 * Only the border is painted; the centre stays transparent so the game
 * underneath keeps rendering and receiving input.
 */
@Composable
internal fun AlertFlashContent() {
    val transition = rememberInfiniteTransition(label = "alertFlash")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 350), RepeatMode.Reverse),
        label = "alertFlashAlpha",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .border(width = 6.dp, color = Color(0xFFE53935).copy(alpha = alpha)),
    )
}
