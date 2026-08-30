package com.syncplay.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.syncplay.android.session.SessionController

private val SPEEDS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeedSheet(
    current: Double,
    onDismiss: () -> Unit,
    onPick: (Double) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.padding(bottom = 28.dp)) {
            SheetTitle("Playback speed", "Applies to everyone in the session")
            SPEEDS.forEach { speed ->
                OptionRow(
                    label = if (speed == 1.0) "Normal" else "${trimSpeed(speed)}×",
                    // Generous tolerance on purpose: `current` is the live rate, which
                    // carries the sync engine's ±3% drift correction. A tight comparison
                    // matches nothing while synced, leaving no option ticked at all.
                    selected = kotlin.math.abs(speed - current) < 0.05,
                    onClick = { onPick(speed) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TracksSheet(
    controller: SessionController,
    onDismiss: () -> Unit,
    onPickExternal: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    val textTracks = remember { controller.textTracks() }
    val audioTracks = remember { controller.audioTracks() }
    val anySubtitleOn = textTracks.any { it.isSelected }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            SheetTitle("Subtitles", "Only on your device — not shared")

            OptionRow(
                label = "Off",
                selected = !anySubtitleOn,
                onClick = {
                    controller.disableSubtitles()
                    onDismiss()
                },
            )
            textTracks.forEach { track ->
                OptionRow(
                    label = track.label,
                    selected = track.isSelected,
                    onClick = {
                        controller.selectTrack(track)
                        onDismiss()
                    },
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onPickExternal)
                    .padding(horizontal = 22.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Default.FileOpen,
                    null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(
                        "Load subtitle file…",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        "SRT, ASS, SSA, VTT",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (audioTracks.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                SheetTitle("Audio", null)
                audioTracks.forEach { track ->
                    OptionRow(
                        label = track.label,
                        selected = track.isSelected,
                        onClick = {
                            controller.selectTrack(track)
                            onDismiss()
                        },
                    )
                }
            }

            if (textTracks.isEmpty() && audioTracks.isEmpty()) {
                Text(
                    "This file has no embedded subtitle or audio tracks.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun SheetTitle(title: String, subtitle: String?) {
    Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        subtitle?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun OptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
        )
        if (selected) {
            Box(
                Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Check,
                    null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

/** `1.5` rather than `1.50`, `0.75` kept intact. */
private fun trimSpeed(speed: Double): String =
    if (speed % 1.0 == 0.0) speed.toInt().toString()
    else speed.toString().trimEnd('0').trimEnd('.')
