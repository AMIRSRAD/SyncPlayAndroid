package com.syncplay.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.syncplay.android.ui.theme.PlayerScrim
import com.syncplay.android.ui.theme.SyncColors
import com.syncplay.core.sync.SyncConfidence
import kotlin.math.abs

/**
 * Live sync status.
 *
 * The drift figure appears once it is large enough to matter — seeing "0.4s behind" is
 * what separates "sync is broken" from "sync is working on it". The dot pulses while the
 * player is actively correcting, so the state reads as live rather than stuck.
 */
@Composable
fun SyncChip(
    confidence: SyncConfidence,
    driftSeconds: Double,
    modifier: Modifier = Modifier,
) {
    val (label, targetColor) = when (confidence) {
        SyncConfidence.IDLE -> "Offline" to SyncColors.Idle
        SyncConfidence.WAITING_FOR_PEER -> "Waiting for peer" to SyncColors.Idle
        SyncConfidence.WAITING_FOR_SYNC -> "Waiting for sync" to SyncColors.Idle
        SyncConfidence.PEER_PAUSED -> "Host paused" to SyncColors.Idle
        SyncConfidence.SYNCED -> "Synced" to SyncColors.Synced
        SyncConfidence.DRIFTING -> driftLabel("Drifting", driftSeconds) to SyncColors.Drifting
        SyncConfidence.RESYNCING -> driftLabel("Resyncing", driftSeconds) to SyncColors.Resyncing
    }

    val color by animateColorAsState(targetColor, tween(400), label = "syncColor")
    val active = confidence == SyncConfidence.DRIFTING || confidence == SyncConfidence.RESYNCING

    Row(
        modifier
            .clip(CircleShape)
            .background(PlayerScrim.Pill)
            .border(1.dp, color.copy(alpha = 0.35f), CircleShape)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulseDot(color, pulsing = active)
        Spacer(Modifier.width(7.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White)
    }
}

private fun driftLabel(prefix: String, drift: Double): String {
    val magnitude = abs(drift)
    if (magnitude < 0.1) return prefix
    val direction = if (drift < 0) "behind" else "ahead"
    return "$prefix · %.1fs %s".format(magnitude, direction)
}

@Composable
private fun PulseDot(color: Color, pulsing: Boolean) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val pulse by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "pulseAlpha",
    )
    Spacer(
        Modifier
            .size(8.dp)
            .alpha(if (pulsing) pulse else 1f)
            .clip(CircleShape)
            .background(color)
    )
}
