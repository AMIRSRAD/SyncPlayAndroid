package com.syncplay.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.syncplay.android.session.ChatEntry
import com.syncplay.android.ui.theme.PlayerScrim
import kotlinx.coroutines.delay

/**
 * Chat you can follow without opening anything.
 *
 * New messages surface over the video for a few seconds and fade out on their own, so
 * someone watching sees the conversation happening without giving up the picture or
 * touching a control. Opening the docked panel is only needed to *reply*.
 *
 * History is deliberately not replayed: on first composition everything already in the
 * list is treated as seen, otherwise joining a busy session would dump a wall of old
 * messages over the film.
 */
@Composable
fun AmbientChat(
    messages: List<ChatEntry>,
    modifier: Modifier = Modifier,
) {
    val live = remember { mutableStateListOf<ChatEntry>() }
    var seenCount by remember { mutableIntStateOf(messages.size) }

    LaunchedEffect(messages.size) {
        if (messages.size < seenCount) {
            // The list was cleared — a new session. Start clean.
            seenCount = messages.size
            live.clear()
            return@LaunchedEffect
        }
        if (messages.size > seenCount) {
            messages.subList(seenCount, messages.size).forEach { live.add(it) }
            seenCount = messages.size
            // Cap the column so a burst cannot cover the frame.
            while (live.size > MAX_VISIBLE) live.removeAt(0)
        }
    }

    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        live.forEach { entry ->
            key(entry.id) {
                AmbientLine(entry) { live.remove(entry) }
            }
        }
    }
}

@Composable
private fun AmbientLine(entry: ChatEntry, onExpired: () -> Unit) {
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(entry.id) {
        visible = true
        delay(VISIBLE_MILLIS)
        visible = false
        // Let the fade finish before the row leaves the list, or it vanishes abruptly.
        delay(FADE_MILLIS)
        onExpired()
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(160)) + slideInVertically(tween(200)) { it / 2 },
        exit = fadeOut(tween(FADE_MILLIS.toInt())),
    ) {
        Row(
            Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PlayerScrim.Pill)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (entry.isSystem) {
                Text(
                    entry.text,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.75f),
                )
            } else {
                Spacer(
                    Modifier
                        .padding(top = 5.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(chatAccent(entry))
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        if (entry.isMine) "You" else entry.sender.ifEmpty { "Guest" },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = chatAccent(entry),
                    )
                    Text(
                        entry.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun chatAccent(entry: ChatEntry): Color =
    if (entry.isMine) MaterialTheme.colorScheme.primary
    else senderColor(entry.sender.ifEmpty { "Guest" })

private const val VISIBLE_MILLIS = 6_000L
private const val FADE_MILLIS = 320L
private const val MAX_VISIBLE = 4
