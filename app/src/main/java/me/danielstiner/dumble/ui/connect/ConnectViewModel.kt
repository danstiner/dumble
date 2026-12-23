package me.danielstiner.dumble.ui.connect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.util.escapeHTML
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.danielstiner.dumble.data.ServerConfigStore
import me.danielstiner.dumble.data.ServerProfile
import me.danielstiner.dumble.mumble.channeltree.ChannelTree
import me.danielstiner.dumble.mumble.chat.ChatMessage
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.net.VoicePath
import me.danielstiner.dumble.mumble.protocol.DeafenState
import me.danielstiner.dumble.mumble.protocol.UserStats
import me.danielstiner.dumble.mumble.voice.AudioRoutes
import me.danielstiner.dumble.mumble.voice.CaptureStats
import me.danielstiner.dumble.mumble.voice.PlayoutStats
import me.danielstiner.dumble.mumble.voice.TransmitMode
import me.danielstiner.dumble.session.AppState
import me.danielstiner.dumble.session.ErrorKind
import me.danielstiner.dumble.session.SessionStatus
import me.danielstiner.dumble.session.connectedSince
import me.danielstiner.dumble.session.mySession
import javax.inject.Inject

sealed interface PortInput {
    data class Ok(val port: Int) : PortInput
    data class Invalid(val reason: String) : PortInput
}

/** Blank → default; otherwise must be a 1..65535 integer. */
fun parsePort(text: String): PortInput {
    if (text.isBlank()) return PortInput.Ok(MumbleEndpoint.DEFAULT_PORT)
    val n = text.trim().toIntOrNull() ?: return PortInput.Invalid("not a number")
    return if (n in 1..65535) PortInput.Ok(n) else PortInput.Invalid("out of range")
}

/**
 * Overlay screens, orthogonal to the session status — Settings is reachable both before and during
 * a session. [Main] means no overlay: show whatever that status dictates.
 */
enum class Route { Main, Settings, About }

data class ConnectUiState(
    val draft: ServerProfile = ServerProfile("", MumbleEndpoint.DEFAULT_PORT, ""),
    /** The server last connected to, for the call's title: [draft] can be edited while connecting. */
    val server: String = "",
    val portText: String = "",
    val password: String = "",
    val portError: String? = null,
    val hostError: String? = null,
    val status: SessionStatus = SessionStatus.Idle,
    /**
     * Whether the block now showing has been asked about; each connect resets it. Held here because
     * the error outlives the screen, which would forget and ask again when the user comes back, and
     * Android stops asking after two denials.
     */
    val localNetworkAsked: Boolean = false,
    /** Whether the form no longer holds what the rejection showing was about, which retires it. */
    val editedSinceConnect: Boolean = false,
    val roundTripTime: Duration? = null,
    val voicePath: VoicePath.State = VoicePath.State(),
    val lastServerReplyAt: ComparableTimeMark? = null,
    val channelTree: ChannelTree = ChannelTree(),
    val messages: List<ChatMessage> = emptyList(),
    val showChat: Boolean = false,
    val route: Route = Route.Main,
    val unread: Int = 0,
    val chatDraft: String = "",
    val speakingSessions: Set<Int> = emptySet(),
    // Both are the ask held by the session, not the server's echo: see [DeafenState].
    val deafened: Boolean = false,
    val muted: Boolean = false,
    // An admin mute or channel suppress: self-unmute stays legal but nobody hears us. Something
    // the Mute control says, not a reason to disable it.
    val inaudible: Boolean = false,
    val talkBlock: TalkBlock? = null,
    val transmitMode: TransmitMode = TransmitMode.VoiceActivity,
    // The platform's answer, not the last tap.
    val audioRoutes: AudioRoutes = AudioRoutes(),
    // Read from the system, not remembered from a dialog: the foreground service keeps the process
    // alive after the task is swiped away, so a fresh ViewModel can open over a live session.
    val microphoneGranted: Boolean = false,
    // A mark on [BootTimeSource], so the elapsed time can only be read against that clock.
    val connectedSince: ComparableTimeMark? = null,
    // Whose detail sheet is open.
    val selectedSession: Int? = null,
    val playoutStats: PlayoutStats? = null,
    // Our own send path's counters; null without a capture session.
    val captureStats: CaptureStats? = null,
    // Another call — the phone's or another app's — has the microphone.
    val callHeld: Boolean = false,
    // The selected user's ping, or null. Already matched against [selectedSession]: a late reply
    // for the user whose sheet just closed must not be read under the one now open.
    val userStats: UserStats? = null,
) {
    /**
     * True once for each connect Android blocks. Tracked with a flag, not by watching the status
     * change: a new block can land within one frame, and the screen then reads blocked before and
     * after the connect, with no change to see.
     */
    val askLocalNetwork: Boolean
        get() = (status as? SessionStatus.Error)?.kind == ErrorKind.LOCAL_NETWORK_BLOCKED && !localNetworkAsked
}

private data class SessionSnapshot(
    val status: SessionStatus,
    val channelTree: ChannelTree,
    val messages: List<ChatMessage>,
    val audioRoutes: AudioRoutes,
    val self: SelfSnapshot,
)

/** The call's own two, paired so [SessionSnapshot] stays inside combine's arity cap. */
private data class SelfSnapshot(val callHeld: Boolean, val selfState: DeafenState)

/** Both audio engines' counters, paired so [HealthSnapshot] stays inside combine's arity cap. */
private data class AudioSnapshot(val playoutStats: PlayoutStats?, val captureStats: CaptureStats?)

/** How the connection is carrying the session, as opposed to what is on it. */
private data class HealthSnapshot(
    val roundTripTime: Duration?,
    val lastServerReplyAt: ComparableTimeMark?,
    val audio: AudioSnapshot,
    val userStats: UserStats?,
    val voicePath: VoicePath.State,
)

@HiltViewModel
class ConnectViewModel internal constructor(
    private val appState: AppState,
    private val configStore: ServerConfigStore,
    // Seam: the real check needs a Context and the JVM tests have none.
    private val microphoneHeld: () -> Boolean = { false },
) : ViewModel() {
    @Inject constructor(
        @ApplicationContext context: Context,
        appState: AppState,
        configStore: ServerConfigStore,
    ) : this(appState, configStore, {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    })

    private val form = MutableStateFlow(
        ConnectUiState(
            microphoneGranted = microphoneHeld(),
            // The status outlives this view model, so an error already showing is not new: the one
            // before asked, or, if none was open when it landed, the next Connect will. Nor is it
            // about this form, whose password starts blank whatever was sent.
            localNetworkAsked = appState.status.value is SessionStatus.Error,
            editedSinceConnect = appState.status.value is SessionStatus.Error,
        ),
    )

    // Typed combine() takes at most 5 flows, so the app state's flows nest into snapshots.
    private val selfSnapshot = combine(appState.callHeld, appState.selfState) { held, self ->
        SelfSnapshot(held, self)
    }

    private val sessionSnapshot = combine(
        appState.status, appState.channelTree, appState.messages, appState.audioRoutes,
        selfSnapshot,
    ) { status, tree, msgs, routes, self -> SessionSnapshot(status, tree, msgs, routes, self) }

    private val audioSnapshot = combine(appState.playoutStats, appState.captureStats) { p, c ->
        AudioSnapshot(p, c)
    }

    private val healthSnapshot = combine(
        appState.roundTripTime, appState.lastServerReplyAt, audioSnapshot,
        appState.userStats, appState.voicePath,
    ) { rtt, replyAt, audio, ping, path -> HealthSnapshot(rtt, replyAt, audio, ping, path) }

    val uiState: StateFlow<ConnectUiState> =
        combine(
            form, sessionSnapshot, healthSnapshot, appState.speakingSessions, appState.selfSpeaking,
        ) { f, c, health, speaking, selfSpeaking ->
            val status = c.status
            val session = status.mySession
            val me = session?.let { c.channelTree.users[it] }
            // Nothing past the reconnect to cover: the swap publishes the replacement's tree before
            // its Connected, so our row is there to read.
            val reconnecting = status is SessionStatus.Reconnecting
            val block = talkBlock(me, c.self.selfState, f.microphoneGranted, reconnecting)
            // Still gated on the block: the packets are real, but the server discards a muted or
            // suppressed talker's audio, and showing yourself speaking then would be a lie.
            val speakingMe = session?.takeIf { selfSpeaking && block == null }
            // Dropped when its subject leaves — including at disconnect, which empties the tree.
            // The sheet renders from the tree, so a selection that outlived its user would leave
            // it with a name it cannot look up.
            val selected = f.selectedSession?.takeIf { it in c.channelTree.users }
            f.copy(
                status = status, connectedSince = status.connectedSince,
                roundTripTime = health.roundTripTime, voicePath = health.voicePath,
                lastServerReplyAt = health.lastServerReplyAt,
                playoutStats = health.audio.playoutStats, captureStats = health.audio.captureStats,
                channelTree = c.channelTree, messages = c.messages,
                speakingSessions = if (speakingMe != null) speaking + speakingMe else speaking,
                deafened = c.self.selfState.deafened,
                muted = c.self.selfState.muted,
                inaudible = me?.mute == true || me?.suppress == true,
                talkBlock = block,
                audioRoutes = c.audioRoutes,
                selectedSession = selected,
                userStats = health.userStats?.takeIf { it.session == selected },
                callHeld = c.self.callHeld,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ConnectUiState())

    // The newest message present when chat was last open, or null. The instance, not an index: the
    // log is capped, and a new session clears it. One that is gone counts every message unread.
    private var lastReadMarker: ChatMessage? = appState.messages.value.lastOrNull()

    init {
        viewModelScope.launch {
            configStore.lastUsed()?.let { p ->
                form.value = form.value.copy(
                    draft = p, portText = p.port.toString(),
                    // The saved profile is the last one connected, so it titles a call this
                    // view model did not start.
                    server = runCatching { p.endpoint.label }.getOrDefault(""),
                )
            }
            val mode = configStore.transmitMode()
            form.value = form.value.copy(transmitMode = mode)
            appState.setTransmitMode(mode)
        }
        viewModelScope.launch {
            appState.messages.collect { msgs ->
                if (form.value.showChat) {
                    // Reading now: hold the marker at the tail so unread stays 0.
                    lastReadMarker = msgs.lastOrNull()
                    form.value = form.value.copy(unread = 0)
                } else {
                    form.value = form.value.copy(unread = unreadAfter(msgs))
                }
            }
        }
    }

    private fun unreadAfter(msgs: List<ChatMessage>): Int {
        val marker = lastReadMarker ?: return msgs.size
        return msgs.size - (msgs.indexOfLast { it === marker } + 1)
    }

    fun onHostChange(v: String) { edit { it.copy(draft = it.draft.copy(host = v), hostError = null) } }
    fun onUsernameChange(v: String) { edit { it.copy(draft = it.draft.copy(username = v)) } }
    fun onPasswordChange(v: String) { edit { it.copy(password = v) } }
    fun onPortChange(v: String) { edit { it.copy(portText = v, portError = null) } }
    // Only an edit made with the rejection on screen retires it. One made while the connect is
    // still in flight would hide the answer before it arrives.
    private fun edit(change: (ConnectUiState) -> ConnectUiState) {
        val retires = form.value.editedSinceConnect || appState.status.value is SessionStatus.Error
        form.value = change(form.value).copy(editedSinceConnect = retires)
    }
    fun onChatDraftChange(v: String) { form.value = form.value.copy(chatDraft = v) }
    fun openChat() { lastReadMarker = appState.messages.value.lastOrNull(); form.value = form.value.copy(showChat = true, unread = 0) }
    fun closeChat() { form.value = form.value.copy(showChat = false) }
    fun openUserDetail(session: Int) { form.value = form.value.copy(selectedSession = session) }
    fun closeUserDetail() { form.value = form.value.copy(selectedSession = null) }
    fun openSettings() { form.value = form.value.copy(route = Route.Settings) }
    fun openAbout() { form.value = form.value.copy(route = Route.About) }
    /** About is nested under Settings, so backing out of it lands there, not on the form. */
    fun back() {
        form.value = form.value.copy(
            route = if (form.value.route == Route.About) Route.Settings else Route.Main,
        )
    }
    fun sendMessage() {
        // Trim and HTML-escape here, at the input boundary — the app state sends the body verbatim.
        val body = form.value.chatDraft.trim()
        if (body.isEmpty()) return
        if (appState.sendText(body.escapeHTML())) form.value = form.value.copy(chatDraft = "")
    }

    fun onConnect() {
        val f = form.value
        when (val p = parsePort(f.portText)) {
            is PortInput.Invalid -> { form.value = f.copy(portError = p.reason); return }
            is PortInput.Ok -> {
                val profile = f.draft.copy(port = p.port)
                val endpoint = runCatching { profile.endpoint }.getOrElse { e ->
                    form.value = f.copy(draft = profile, portError = null, hostError = e.message ?: "invalid server address")
                    return
                }
                form.value = f.copy(
                    draft = profile, portError = null, hostError = null, server = endpoint.label,
                )
                viewModelScope.launch { configStore.saveLastUsed(profile) }
                appState.connect(endpoint, profile.username, f.password.ifBlank { null })
                // Only after connect() has replaced the status: any sooner, the old block would be
                // asked about again, or the old rejection shown under its field again.
                form.value = form.value.copy(localNetworkAsked = false, editedSinceConnect = false)
            }
        }
    }

    fun onLocalNetworkAsked() { form.value = form.value.copy(localNetworkAsked = true) }

    fun onTrust() = appState.trustAndConnect()
    fun onCancelTrust() = appState.cancelTrust()
    fun onDisconnect() = appState.disconnect()

    fun onMicrophonePermissionResult(granted: Boolean) {
        form.value = form.value.copy(microphoneGranted = granted)
    }

    /** A grant made in Settings comes with no callback, so every return re-reads it. */
    fun onResume() { form.value = form.value.copy(microphoneGranted = microphoneHeld()) }

    /** The call screen is up with the microphone granted. Every connection needs its own ask: the
     *  grant outlives the connection it was given for. */
    fun onMicrophoneReady() = appState.requestCapture()

    fun onToggleMute() = appState.setMuted(!uiState.value.muted)

    fun onSelectTransmitMode(mode: TransmitMode) {
        form.value = form.value.copy(transmitMode = mode)
        viewModelScope.launch { configStore.saveTransmitMode(mode) }
        appState.setTransmitMode(mode)
    }

    fun onTransmitting(active: Boolean) = appState.setTransmitting(active)

    fun onToggleDeafen() = appState.setSelfDeaf(!uiState.value.deafened)

    /** The platform's answer arrives through [ConnectUiState.audioRoutes]. */
    fun onSelectRoute(routeId: String) = appState.requestAudioRoute(routeId)

    /** Called by the open detail sheet, so polling lasts only while someone is looking. */
    fun refreshUserStats(session: Int) = appState.requestUserStats(session)
}
