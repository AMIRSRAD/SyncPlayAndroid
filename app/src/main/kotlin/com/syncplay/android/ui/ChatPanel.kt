package com.syncplay.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.syncplay.android.session.ChatEntry
import com.syncplay.android.session.ChatTimestamps
import kotlin.math.absoluteValue

/**
 * Session chat.
 *
 * Timestamps written in messages ("watch at 1:23:10") render as tappable links that seek
 * the whole session, matching the desktop build.
 */
@Composable
fun ChatPanel(
    messages: List<ChatEntry>,
    canSend: Boolean,
    onSend: (String) -> Unit,
    onSeekTo: (Double) -> Unit,
    modifier: Modifier = Modifier,
    /** Supplied when the panel is docked beside the video and needs its own dismiss. */
    onClose: (() -> Unit)? = null,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Column(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Chat", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            if (messages.isNotEmpty()) {
                Text(
                    "${messages.count { !it.isSystem }} messages",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            onClose?.let {
                Spacer(Modifier.size(6.dp))
                IconButton(onClick = it, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.Close,
                        "Close chat",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (messages.isEmpty()) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "No messages yet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Type a time like 1:23:10 to seek everyone there.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                items(messages, key = { it.id }) { entry ->
                    if (entry.isSystem) SystemLine(entry) else Bubble(entry, onSeekTo)
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            TextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text(if (canSend) "Message" else "Join a session to chat") },
                enabled = canSend,
                maxLines = 4,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(22.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (draft.isNotBlank()) {
                        onSend(draft)
                        draft = ""
                    }
                }),
            )
            Spacer(Modifier.size(8.dp))
            FilledIconButton(
                onClick = {
                    onSend(draft)
                    draft = ""
                },
                enabled = canSend && draft.isNotBlank(),
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
            }
        }
    }
}

@Composable
private fun SystemLine(entry: ChatEntry) {
    Box(Modifier.fillMaxWidth().padding(vertical = 5.dp), contentAlignment = Alignment.Center) {
        Text(
            entry.text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun Bubble(entry: ChatEntry, onSeekTo: (Double) -> Unit) {
    val mine = entry.isMine
    val sender = if (mine) "You" else entry.sender.ifEmpty { "Guest" }

    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (!mine) {
            Avatar(sender)
            Spacer(Modifier.size(8.dp))
        }
        Column(
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            if (!mine) {
                Text(
                    sender,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = senderColor(sender),
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
            Box(
                Modifier
                    .clip(
                        // A flattened corner on the sender's side is what makes the two
                        // directions readable at a glance without needing a label.
                        RoundedCornerShape(
                            topStart = 16.dp,
                            topEnd = 16.dp,
                            bottomStart = if (mine) 16.dp else 4.dp,
                            bottomEnd = if (mine) 4.dp else 16.dp,
                        )
                    )
                    .background(
                        if (mine) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                    .padding(horizontal = 13.dp, vertical = 9.dp)
            ) {
                MessageText(
                    entry = entry,
                    onSeekTo = onSeekTo,
                    contentColor = if (mine) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                    linkColor = if (mine) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun MessageText(
    entry: ChatEntry,
    onSeekTo: (Double) -> Unit,
    contentColor: Color,
    linkColor: Color,
) {
    val hits = remember(entry.text) { ChatTimestamps.find(entry.text) }

    if (hits.isEmpty()) {
        Text(entry.text, style = MaterialTheme.typography.bodyMedium, color = contentColor)
        return
    }

    // Real link annotations rather than the older click-offset lookup: these carry
    // accessibility semantics and survive bidirectional text, which matters when the
    // message mixes an RTL script with a left-to-right timestamp.
    val linkStyles = TextLinkStyles(
        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
    )
    val annotated = buildAnnotatedString {
        var cursor = 0
        hits.forEach { hit ->
            if (hit.range.first > cursor) append(entry.text.substring(cursor, hit.range.first))
            withLink(
                LinkAnnotation.Clickable(tag = "seek", styles = linkStyles) { onSeekTo(hit.seconds) }
            ) { append(hit.text) }
            cursor = hit.range.last + 1
        }
        if (cursor < entry.text.length) append(entry.text.substring(cursor))
    }
    Text(annotated, style = MaterialTheme.typography.bodyMedium, color = contentColor)
}

@Composable
private fun Avatar(name: String) {
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(senderColor(name).copy(alpha = 0.22f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().firstOrNull()?.uppercase() ?: "?",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = senderColor(name),
        )
    }
}

/** Stable per-name colour, so the same peer keeps the same tint everywhere it appears. */
internal fun senderColor(name: String): Color {
    val palette = listOf(
        Color(0xFF7C8CFF), Color(0xFF4FD1C5), Color(0xFFF6AD55),
        Color(0xFFF687B3), Color(0xFF9AE6B4), Color(0xFFB794F4),
    )
    return palette[(name.hashCode().absoluteValue) % palette.size]
}
