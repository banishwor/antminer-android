package com.example.antminerconnectiontest.ui.components

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.antminerconnectiontest.domain.diagnosis.DiagnosisEvent
import com.example.antminerconnectiontest.domain.diagnosis.DiagnosisGuardUiState
import com.example.antminerconnectiontest.domain.diagnosis.DiagnosisSeverity

/**
 * Compact honest guard status strip, persistent unacknowledged diagnosis
 * banner, expandable event history list, runtime POST_NOTIFICATIONS prompt,
 * and modal popup card on Home.
 */
@Composable
fun DiagnosisGuardSection(
    guardState: DiagnosisGuardUiState,
    onAcknowledge: (String) -> Unit,
    onDismissPopup: () -> Unit,
    onNotificationPermissionChanged: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var historyExpanded by remember { mutableStateOf(false) }
    var promptedNotifPermission by rememberSaveable { mutableStateOf(false) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        onNotificationPermissionChanged()
    }

    // Prompt once automatically on Android 13+ when the guard first becomes active.
    LaunchedEffect(guardState.isActive, guardState.notificationsAllowed) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            guardState.isActive &&
            !guardState.notificationsAllowed &&
            !promptedNotifPermission
        ) {
            promptedNotifPermission = true
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Honest guard status indicator (Active on Wi-Fi vs Paused vs Notifications off)
        Surface(
            color = when {
                guardState.isActive && !guardState.notificationsAllowed ->
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
                guardState.isActive ->
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                else ->
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
            },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = guardState.history.isNotEmpty()) {
                    historyExpanded = !historyExpanded
                }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = guardState.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = if (guardState.isActive && !guardState.notificationsAllowed) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
                if (!guardState.notificationsAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    TextButton(
                        onClick = { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "Enable",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                if (guardState.history.isNotEmpty()) {
                    Text(
                        text = if (historyExpanded) "Hide log (${guardState.history.size})" else "Events (${guardState.history.size})",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Persistent banners until acknowledged
        val unacked = guardState.activeEvents.filter { !it.acknowledged }
        unacked.forEach { event ->
            val isCrit = event.severity == DiagnosisSeverity.CRITICAL
            Surface(
                color = if (isCrit) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${event.cause.label} • ${event.severity.name} (${event.confidence.name})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (isCrit) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { onAcknowledge(event.id) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Acknowledge", fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        text = event.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isCrit) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Text(
                        text = "Action: ${event.suggestedAction}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isCrit) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
        }

        // Expandable per-miner diagnosis event history
        AnimatedVisibility(visible = historyExpanded && guardState.history.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Recent diagnosis events",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                    guardState.history.take(10).forEach { ev ->
                        val statusTag = if (ev.recovered) "RECOVERED" else ev.severity.name
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${timeFmt.format(Date(ev.firstSeenMs))} · ${ev.cause.label} [$statusTag]",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = ev.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (ev.evidenceLines.isNotEmpty()) {
                                Text(
                                    text = ev.evidenceLines.take(2).joinToString(" | "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }
            }
        }
    }

    // Popup card on Home when a new/escalated diagnosis fires
    val popup = guardState.popupEvent
    if (popup != null) {
        DiagnosisPopupDialog(
            event = popup,
            timeText = timeFmt.format(Date(popup.firstSeenMs)),
            onAcknowledge = { onAcknowledge(popup.id) },
            onDismiss = onDismissPopup
        )
    }
}

@Composable
private fun DiagnosisPopupDialog(
    event: DiagnosisEvent,
    timeText: String,
    onAcknowledge: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "${event.workerDisplay}: ${event.title}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "${event.cause.label} · ${event.severity.name} · Confidence: ${event.confidence.name} · First seen $timeText",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(text = event.summary, style = MaterialTheme.typography.bodyMedium)
                if (event.evidenceLines.isNotEmpty()) {
                    Text(
                        text = "Evidence:\n" + event.evidenceLines.joinToString("\n") { "• $it" },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    text = "Suggested action: ${event.suggestedAction}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        confirmButton = {
            Button(onClick = onAcknowledge) {
                Text("Acknowledge")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
