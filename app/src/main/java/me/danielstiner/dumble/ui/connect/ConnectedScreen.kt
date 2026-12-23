package me.danielstiner.dumble.ui.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.HeadsetMic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import kotlin.time.Duration
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.danielstiner.dumble.mumble.voice.PlayoutDelay
import me.danielstiner.dumble.mumble.voice.SendDelay
import me.danielstiner.dumble.session.SessionStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectedScreen(
    state: ConnectUiState,
    sessionId: Int,
    onUserClick: (Int) -> Unit,
    onRefreshUserStats: (Int) -> Unit,
    onDismissUserDetail: () -> Unit,
    onOpenChat: () -> Unit,
    onDisconnect: () -> Unit,
    onSettings: () -> Unit,
    onMicrophoneReady: () -> Unit,
    onTransmitting: (Boolean) -> Unit,
    onToggleDeafen: () -> Unit,
    onToggleMute: () -> Unit,
    onSelectRoute: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Keyed on the answer, and driving capture from the *state* rather than from the permission
    // callback, which is raised on the connect screen before this composable exists. The answer
    // outlives the connection it was given for, since it sits in the ViewModel: starting capture
    // from the callback meant the second and later connections in a process never started capture
    // at all, because nothing asked again once the answer was known.
    //
    // Idempotent: a Chat/Connected remount re-runs this, and requestCapture ignores a session that
    // already has a sender.
    LaunchedEffect(state.microphoneGranted) {
        if (state.microphoneGranted) onMicrophoneReady()
    }

    // Ticks once a second while connected. Keyed on the anchor so a reconnect restarts it, and the
    // loop ends with the composition rather than running against a stale anchor.
    //
    // Both values are an instant plus the passage of time, so one loop produces both rather than
    // the ping silence being pushed from the session at the ping interval: that would publish a
    // duration already stale when written, and quantise the readout to five seconds when the user
    // is looking at a one-second clock.
    val connectedSince = state.connectedSince
    val lastServerReplyAt = state.lastServerReplyAt
    var elapsedSeconds by remember(connectedSince) { mutableStateOf<Long?>(null) }
    var pingAge by remember(connectedSince) { mutableStateOf(Duration.ZERO) }
    LaunchedEffect(connectedSince, lastServerReplyAt) {
        if (connectedSince == null) return@LaunchedEffect
        while (true) {
            // elapsedNow() reads the clock each mark came from, so neither can drift onto another —
            // see BootTimeSource for why it has to be the one that counts sleep.
            elapsedSeconds = connectedSince.elapsedNow().inWholeSeconds
            // null means no ping has gone out yet, which is silence nobody can be blamed for.
            pingAge = lastServerReplyAt?.elapsedNow() ?: Duration.ZERO
            delay(1000)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    // 24dp glyph in a 40dp circle, matching Settings' back button. The padding is
                    // both sides on purpose: TopAppBar adds 4dp of its own and then starts the
                    // title at this slot's full measured width, so a filled circle — which has no
                    // inset of its own, unlike the 24dp glyph inside a stock 48dp icon button —
                    // leaves the title 6dp away unless the slot is padded to stand in for it.
                    Box(
                        Modifier.padding(horizontal = 12.dp).size(40.dp).clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.HeadsetMic, null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                },
                // Style and colour for both lines come from the slot's own tokens.
                title = {
                    Text(
                        state.server, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        // Roboto's digits are tabular, so `1` — the narrowest of them — carries the
                        // font's largest left side bearing: 4.8px at 22sp against 1.9px for the
                        // subtitle's `C`, which reads as the status line hanging left of the host.
                        // Proportional digits cut it to 2.5px. Title only, so the elapsed timer
                        // below keeps tabular digits and does not jitter as it counts.
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "pnum"),
                    )
                },
                subtitle = {
                    Text(
                        statusLine(
                            elapsedSeconds, state.roundTripTime, state.voicePath, pingAge,
                            reconnecting = state.status is SessionStatus.Reconnecting,
                        ),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    IconButton(onClick = onOpenChat) {
                        BadgedBox(badge = { if (state.unread > 0) Badge { Text("${state.unread}") } }) {
                            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Chat")
                        }
                    }
                    IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings") }
                },
            )
        },
        bottomBar = {
            // In the bottom bar, above the controls: the banner explains why the mic button is
            // inert, near the thumb.
            Column {
                if (state.callHeld) HeldBanner()
                CallControls(
                    talkBlock = state.talkBlock,
                    deafened = state.deafened,
                    audioRoutes = state.audioRoutes,
                    onTransmitting = onTransmitting,
                    onToggleDeafen = onToggleDeafen,
                    onSelectRoute = onSelectRoute,
                    onHangUp = onDisconnect,
                    transmitMode = state.transmitMode,
                    muted = state.muted,
                    inaudible = state.inaudible,
                    onToggleMute = onToggleMute,
                )
            }
        },
    ) { padding ->
        ChannelTreeView(
            state.channelTree,
            mySession = sessionId,
            speaking = state.speakingSessions,
            onUserClick = onUserClick,
            modifier = Modifier.fillMaxSize().padding(padding),
        )
    }
    state.selectedSession?.let { state.channelTree.users[it] }?.let { u ->
        if (u.session == sessionId) {
            SelfDetailSheet(
                name = u.name,
                delay = SendDelay.of(state.captureStats, state.voicePath, state.roundTripTime),
                capture = state.captureStats,
                stats = state.userStats,
                onRefresh = { onRefreshUserStats(u.session) },
                onDismiss = onDismissUserDetail,
            )
        } else {
            UserDetailSheet(
                session = u.session,
                name = u.name,
                delay = PlayoutDelay.of(
                    u.session, state.playoutStats, state.userStats, state.roundTripTime,
                ),
                stats = state.userStats,
                onRefresh = onRefreshUserStats,
                onDismiss = onDismissUserDetail,
            )
        }
    }
}

/** Shown while another call — the phone's or another app's — has the microphone. */
@Composable
private fun HeldBanner() {
    Surface(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.MicOff, null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(20.dp),
            )
            Text(
                "Microphone paused for another call.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
}
