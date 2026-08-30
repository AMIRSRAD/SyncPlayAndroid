package com.syncplay.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.syncplay.android.ui.theme.PlayerScrim
import kotlinx.coroutines.flow.Flow
import kotlin.random.Random

/** The set offered by the picker. Kept small so the row fits on a phone in one line. */
val REACTION_EMOJI = listOf("😂", "❤️", "👍", "😮", "😢", "🔥")

private data class Floater(val id: Long, val emoji: String, val xFraction: Float)

/**
 * Floating emoji, mirroring the desktop build's reaction animation.
 *
 * Reactions arrive as an event stream rather than as state, so this collects them into a
 * short-lived list and drops each entry once its animation finishes. The list is capped:
 * a peer holding down an emoji should not be able to spawn unbounded composables.
 */
@Composable
fun ReactionOverlay(reactions: Flow<String>, modifier: Modifier = Modifier) {
    val active = remember { mutableStateListOf<Floater>() }

    LaunchedEffect(reactions) {
        var nextId = 0L
        reactions.collect { emoji ->
            if (active.size >= MAX_CONCURRENT) active.removeAt(0)
            active.add(Floater(nextId++, emoji, Random.nextFloat()))
        }
    }

    BoxWithConstraints(modifier) {
        val width = maxWidth
        val height = maxHeight
        active.forEach { item ->
            key(item.id) {
                Floating(
                    emoji = item.emoji,
                    // Inset from the edges so a floater never clips off the side.
                    x = width * (0.08f + item.xFraction * 0.84f),
                    travel = height * 0.55f,
                    onFinished = { active.remove(item) },
                    // Anchored to the bottom, because the whole gesture is "rises up the
                    // screen" — from the top there is nowhere to rise to.
                    modifier = Modifier.align(Alignment.BottomStart),
                )
            }
        }
    }
}

@Composable
private fun Floating(
    emoji: String,
    x: Dp,
    travel: Dp,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress = remember { Animatable(0f) }
    // A little lateral wobble, seeded per-floater, so a burst does not rise as one column.
    val drift = remember { Random.nextFloat() * 2f - 1f }

    LaunchedEffect(Unit) {
        progress.animateTo(1f, tween(RISE_MILLIS, easing = LinearEasing))
        onFinished()
    }

    val p = progress.value
    Box(
        modifier
            .offset(
                x = x + (drift * 26f * p).dp,
                y = -(travel * p),
            )
            // Fades only in the last third, so it stays readable for most of the rise.
            .alpha(((1f - p) / 0.34f).coerceIn(0f, 1f))
            .scale(0.7f + 0.3f * (p * 3f).coerceAtMost(1f)),
        contentAlignment = Alignment.BottomStart,
    ) {
        Text(emoji, fontSize = 30.sp)
    }
}

/** The tap-to-react row, shown above the transport bar. */
@Composable
fun ReactionPicker(
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .clip(CircleShape)
            .background(PlayerScrim.Pill)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        REACTION_EMOJI.forEach { emoji ->
            Text(
                emoji,
                fontSize = 22.sp,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { onPick(emoji) }
                    .padding(horizontal = 7.dp, vertical = 5.dp),
            )
        }
    }
}

private const val RISE_MILLIS = 2_600
private const val MAX_CONCURRENT = 24
