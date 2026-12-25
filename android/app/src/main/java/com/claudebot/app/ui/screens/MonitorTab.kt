package com.claudebot.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.claudebot.app.Monitor
import com.claudebot.app.MonitorController
import com.claudebot.app.MonitorState
import com.claudebot.app.ui.theme.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

@Composable
internal fun RefreshMonitors(controller: MonitorController, selected: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, controller, selected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            controller.refresh()
            while (selected) {
                delay(30_000)
                controller.refresh()
            }
        }
    }
}

private fun monitorTime(epoch: Long): String {
    val time = Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault())
    val format = if (time.toLocalDate() == LocalDate.now()) "HH:mm" else "MMM d, HH:mm"
    return time.format(DateTimeFormatter.ofPattern(format))
}

@Composable
internal fun MonitorTab(state: MonitorState, refresh: () -> Unit, change: (Monitor) -> Unit) {
    var confirming by remember { mutableStateOf<String?>(null) }
    val ready = !state.loading && state.changing == null
    val controls = ready && !state.stale
    val pending = state.items.find { it.id == confirming && it.active && it.kind == "pm2" }
    if (pending != null) {
        AlertDialog(
            containerColor = DarkSurfaceVariant,
            onDismissRequest = { confirming = null },
            title = { Text("Pause ${pending.name}?", color = BotText) },
            text = { Text("This stops the PM2 process and can interrupt a check. Resuming starts the process again.", color = BotText) },
            confirmButton = {
                TextButton(enabled = controls, onClick = { confirming = null; change(pending) }) {
                    Text("Pause monitor", color = AccentOrangeLight)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) { Text("Cancel", color = BotText) }
            }
        )
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val summary = when {
                state.stale -> "Status unconfirmed"
                state.items.isEmpty() && state.loading -> "Loading monitors…"
                state.items.isEmpty() -> "No monitors registered"
                else -> {
                    val active = state.items.count { it.active }
                    val paused = state.items.count { it.state == "paused" }
                    val other = state.items.size - active - paused
                    "$active active · $paused paused" + if (other > 0) " · $other need attention" else ""
                }
            }
            Text(summary, Modifier.weight(1f), color = BotText, fontSize = 13.sp)
            TextButton(onClick = refresh, enabled = ready) {
                Text(if (state.loading) "Checking…" else "Refresh", color = AccentOrangeLight)
            }
        }
        state.error?.let {
            Text(it, color = ReconnectingYellow, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        }
        LazyColumn(
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().testTag("monitor-list"),
        ) {
            items(state.items, key = { it.id }) { item ->
                MonitorCard(item, controls, state.changing == item.id) {
                    if (item.kind == "pm2" && item.active) confirming = item.id else change(item)
                }
            }
        }
    }
}

@Composable
private fun MonitorCard(item: Monitor, enabled: Boolean, changing: Boolean, change: () -> Unit) {
    val (label, tint) = when (item.state) {
        "active" -> (if (item.running) "Checking" else "Active") to ConnectedGreen
        "paused" -> "Paused" to ReconnectingYellow
        "failed" -> "Failed" to DisconnectedRed
        else -> "Unavailable" to DisconnectedRed
    }
    Surface(color = DarkSurfaceVariant, shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("monitor-${item.id}")) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = BotText)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(tint, CircleShape))
                        Text(label, Modifier.padding(start = 6.dp), color = tint, fontSize = 13.sp)
                        Text(if (item.kind == "timer") "  ·  Timer" else "  ·  PM2",
                            color = CodeBlockText, fontSize = 12.sp)
                    }
                }
                if (item.canControl) {
                    OutlinedButton(
                        onClick = change, enabled = enabled,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentOrangeLight),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier.testTag("monitor-action-${item.id}"),
                    ) {
                        Text(when {
                            changing -> "Updating…"
                            item.active -> "Pause"
                            else -> "Resume"
                        })
                    }
                }
            }
            val schedule = buildString {
                append(item.schedule)
                if (item.active) {
                    item.nextRun?.let { append("  ·  Next ${monitorTime(it)}") }
                    item.startedAt?.let { append("  ·  Online since ${monitorTime(it)}") }
                }
            }
            Text(schedule, color = CodeBlockText, fontSize = 13.sp)
            if (item.kind == "timer") {
                if (item.running && item.state == "paused") {
                    Text("Current check will finish.", color = ReconnectingYellow, fontSize = 13.sp)
                } else if (item.lastRun != null) {
                    val result = when (item.lastResult) {
                        "success" -> "  ·  Succeeded"
                        "failed" -> "  ·  Failed"
                        else -> ""
                    }
                    val prefix = if (item.running) "Started" else "Last check"
                    Text("$prefix ${monitorTime(item.lastRun)}$result", fontSize = 13.sp,
                        color = if (item.lastResult == "failed") DisconnectedRed else CodeBlockText)
                }
            }
        }
    }
}
