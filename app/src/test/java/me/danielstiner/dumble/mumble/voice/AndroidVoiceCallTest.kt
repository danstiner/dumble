package me.danielstiner.dumble.mumble.voice

import android.app.Application
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.voice.AudioRoute.Type
import me.danielstiner.dumble.service.VoiceService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AndroidVoiceCallTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val shadow = shadowOf(audio)
    private val application = shadowOf(context as Application)
    private val earpiece = audioDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, 2, "Pixel 7a")
    private val speaker = audioDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 3, "Pixel 7a")
    private val headset = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 7, "WH-1000XM5")
    private val call = AndroidVoiceCall(context, captureSession = OURS)
    /** What each call was told through onHeld, in order. */
    private val held = mutableMapOf<Int, MutableList<Boolean>>()
    /** The last routes each call was given. */
    private val routes = mutableMapOf<Int, AudioRoutes>()

    @Before fun builtIns() {
        shadow.addAvailableCommunicationDevice(earpiece, false)
        shadow.addAvailableCommunicationDevice(speaker, false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Ends the call most recently started. */
    private var lastEnd: () -> Unit = {}

    private fun start(id: Int, host: String = "host"): () -> Unit {
        lastEnd = call.start(
            id, MumbleEndpoint.parse(host),
            onHeld = { held.getOrPut(id) { mutableListOf() } += it },
            onRoutes = { routes[id] = it },
        )
        idle()
        return lastEnd
    }

    private fun end() {
        lastEnd()
        idle()
    }

    private fun pick(routeId: String) {
        call.requestRoute(routeId)
        idle()
    }

    /** Robolectric's setCommunicationDevice does not call its own listener; the platform's does. */
    private fun platformConfirmsRoute() {
        shadow.callOnCommunicationDeviceChangedListeners(audio.communicationDevice)
        idle()
    }

    private fun otherAppCaptures(vararg sessions: Int) {
        shadow.setActiveRecordingConfigurations(
            sessions.map { shadow.createActiveRecordingConfiguration(it, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "") },
            true,
        )
        idle()
    }

    /** The phone setting its own mode; Robolectric's setMode dispatches the mode listeners. */
    private fun phone(mode: Int) {
        audio.mode = mode
        idle()
    }

    @Test fun startTakesAHeadsetThenTheMode() {
        shadow.addAvailableCommunicationDevice(headset, false)
        start(1)
        assertEquals(headset.id, audio.communicationDevice?.id)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals("7", routes[1]?.current?.id)
    }

    @Test fun withNoHeadsetStartTakesTheEarpieceNeverTheSpeaker() {
        start(1)
        assertEquals(earpiece.id, audio.communicationDevice?.id)
    }

    @Test fun theRoutesAreSorted() {
        shadow.addAvailableCommunicationDevice(headset, false)
        start(1)
        assertEquals(listOf(Type.BLUETOOTH, Type.SPEAKER, Type.EARPIECE), routes[1]?.available?.map { it.type })
    }

    @Test fun aPickIsApplied() {
        start(1)
        pick("3")
        assertEquals(speaker.id, audio.communicationDevice?.id)
        platformConfirmsRoute()
        assertEquals("3", routes[1]?.current?.id)
    }

    @Test fun aPickAfterTheEndIsDropped() {
        start(1)
        end()
        pick("3")
        assertNull(audio.communicationDevice)
    }

    /** The headset leaves unannounced, as it can between the menu rendering and the tap. */
    @Test fun aPickOfAVanishedRouteIsDropped() {
        shadow.addAvailableCommunicationDevice(headset, false)
        start(1)
        shadow.removeAvailableCommunicationDevice(headset, false)
        val before = audio.communicationDevice?.id
        pick("7")
        assertEquals(before, audio.communicationDevice?.id)
    }

    /** As for a phone call, even from a speaker the user picked. */
    @Test fun anArrivingHeadsetTakesTheRoute() {
        start(1)
        pick("3")
        shadow.addAvailableCommunicationDevice(headset, true)
        idle()
        assertEquals(headset.id, audio.communicationDevice?.id)
        assertEquals(listOf("7", "3", "2"), routes[1]?.available?.map { it.id })
    }

    @Test fun aDepartingHeadsetIsRepublished() {
        shadow.addAvailableCommunicationDevice(headset, false)
        start(1)
        shadow.removeAvailableCommunicationDevice(headset, true)
        idle()
        assertEquals(listOf("3", "2"), routes[1]?.available?.map { it.id })
    }

    /** A headset already seen doesn't arrive again and undo the user's pick. */
    @Test fun theArrivalDiffRemembers() {
        start(1)
        shadow.addAvailableCommunicationDevice(headset, true)
        idle()
        pick("3")
        platformConfirmsRoute()
        assertEquals(speaker.id, audio.communicationDevice?.id)
    }

    @Test fun aSupersedeKeepsTheRouteAndMode() {
        start(1)
        pick("3")
        var modeChanges = 0
        audio.addOnModeChangedListener(Runnable::run) { modeChanges++ }
        start(2)
        assertEquals(0, modeChanges)
        assertEquals(speaker.id, audio.communicationDevice?.id)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals("3", routes[2]?.current?.id)
    }

    @Test fun resetRouteDropsTheSpeakerAFreshStartWouldNotTake() {
        start(1)
        pick("3")
        start(2)
        call.resetRoute()
        idle()
        assertEquals(earpiece.id, audio.communicationDevice?.id)
        assertEquals("2", routes[2]?.current?.id)
    }

    @Test fun routeLandsBeforeMode() {
        shadow.addAvailableCommunicationDevice(headset, false)
        var deviceWhenModeChanged: Int? = null
        audio.addOnModeChangedListener(Runnable::run) { deviceWhenModeChanged = audio.communicationDevice?.id }
        start(1)
        assertEquals(headset.id, deviceWhenModeChanged)
    }

    @Test fun endReleasesTheModeAndRoute() {
        start(1)
        end()
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertNull(audio.communicationDevice)
    }

    /** The app state sends an end right behind its start; the end must queue behind it, not find no call. */
    @Test fun anEndSentBeforeItsStartAppliesStillEndsIt() {
        call.start(1, MumbleEndpoint.parse("host"), onHeld = {}, onRoutes = {})()
        idle()
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertNull(audio.communicationDevice)
        assertEquals("host", application.nextStartedService?.getStringExtra(VoiceService.EXTRA_SERVER))
        assertEquals(VoiceService.ACTION_STOP, application.nextStartedService?.action)
    }

    @Test fun aSecondEndOfTheSameCallDoesNothing() {
        start(1)
        end()
        end()
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    /** A session can end its call after a newer connect has superseded it; that end must leave
     *  the newer call up. */
    @Test fun anEndForASupersededCallLeavesTheLiveOne() {
        val endFirst = start(1)
        start(2)
        endFirst()
        idle()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        phone(AudioManager.MODE_IN_CALL)
        assertEquals(listOf(true), held[2])
    }

    @Test fun afterEndNothingIsPublished() {
        start(1)
        end()
        val last = routes[1]
        shadow.addAvailableCommunicationDevice(headset, true)
        idle()
        assertEquals(last, routes[1])
    }

    /** A start after an end sets everything up afresh; only a supersede skips that. */
    @Test fun aCallStartsAgainAfterAnEnd() {
        start(1)
        pick("3")
        end()
        start(2)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(earpiece.id, audio.communicationDevice?.id)
        shadow.addAvailableCommunicationDevice(headset, true)
        idle()
        assertTrue(routes[2]?.available?.any { it.id == "7" } == true)
    }

    @Test fun theMicrophoneServiceFollowsTheCall() {
        start(1, "alpha")
        val started = application.nextStartedService
        assertEquals(VoiceService::class.java.name, started?.component?.className)
        assertEquals("alpha", started?.getStringExtra(VoiceService.EXTRA_SERVER))

        start(2, "beta")
        val supersedeStart = application.nextStartedService
        assertEquals(VoiceService::class.java.name, supersedeStart?.component?.className)
        assertEquals("beta", supersedeStart?.getStringExtra(VoiceService.EXTRA_SERVER))

        end()
        val stopped = application.nextStartedService
        // VoiceService.stop is a startService carrying a stop action, not a stopService call.
        assertEquals(VoiceService::class.java.name, stopped?.component?.className)
        assertEquals(VoiceService.ACTION_STOP, stopped?.action)
    }

    @Test fun aCellularCallHoldsAndItsEndResumes() {
        start(1)
        phone(AudioManager.MODE_RINGTONE)
        phone(AudioManager.MODE_IN_CALL)
        phone(AudioManager.MODE_NORMAL)
        assertEquals(listOf(true, false), held[1])
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
    }

    @Test fun anotherAppsVoiceCaptureHoldsAndItsEndResumes() {
        start(1)
        otherAppCaptures(99)
        otherAppCaptures()
        assertEquals(listOf(true, false), held[1])
    }

    @Test fun ourOwnCaptureDoesNotHold() {
        start(1)
        otherAppCaptures(OURS)
        assertNull(held[1])
    }

    /**
     * The newest MODE_IN_COMMUNICATION setter can win the microphone, so taking the mode would
     * seize the other call.
     */
    @Test fun connectingDuringAnotherAppsCallStartsHeldAndTakesNothing() {
        otherAppCaptures(99)
        start(1)
        assertEquals(listOf(true), held[1])
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertNull(audio.communicationDevice)
        otherAppCaptures()
        assertEquals(listOf(true, false), held[1])
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(earpiece.id, audio.communicationDevice?.id)
    }

    @Test fun connectingDuringACellularCallStartsHeld() {
        phone(AudioManager.MODE_IN_CALL)
        start(1)
        assertEquals(listOf(true), held[1])
        assertNull(audio.communicationDevice)
    }

    @Test fun aSupersedeDuringAHoldTellsTheSuccessor() {
        start(1)
        phone(AudioManager.MODE_IN_CALL)
        start(2)
        assertEquals(listOf(true), held[2])
        phone(AudioManager.MODE_NORMAL)
        assertEquals(listOf(true, false), held[2])
    }

    @Test fun aSuccessorThatIsNotHeldIsToldNothing() {
        start(1)
        start(2)
        assertNull(held[2])
    }

    @Test fun aHeadsetArrivingDuringAHoldIsTheRouteOnResume() {
        start(1)
        phone(AudioManager.MODE_IN_CALL)
        shadow.addAvailableCommunicationDevice(headset, true)
        idle()
        phone(AudioManager.MODE_NORMAL)
        assertEquals(headset.id, audio.communicationDevice?.id)
    }

    /** The resume's own pick would prefer the Bluetooth headset that was already there. */
    @Test fun aHeadsetArrivingDuringAHoldKeepsTheRouteOnResumeWhenTheCallStartedHeld() {
        shadow.addAvailableCommunicationDevice(headset, false)
        phone(AudioManager.MODE_IN_CALL)
        start(1)
        val wired = audioDevice(AudioDeviceInfo.TYPE_WIRED_HEADSET, 4)
        shadow.addAvailableCommunicationDevice(wired, true)
        idle()
        phone(AudioManager.MODE_NORMAL)
        assertEquals(wired.id, audio.communicationDevice?.id)
    }

    /** The resume's own pick doesn't overwrite it. */
    @Test fun aPickDuringAHoldIsTheRouteOnResume() {
        phone(AudioManager.MODE_IN_CALL)
        start(1)
        pick("3")
        phone(AudioManager.MODE_NORMAL)
        assertEquals(speaker.id, audio.communicationDevice?.id)
    }

    /** One route is gone before the lookup; the other leaves between the lookup and the set. */
    @Test fun aPickThatFailsDuringAHoldLeavesTheResumeItsOwnPick() {
        phone(AudioManager.MODE_IN_CALL)
        start(1)
        pick("7")
        shadow.lockCommunicationDevice(true)
        pick("3")
        shadow.lockCommunicationDevice(false)
        phone(AudioManager.MODE_NORMAL)
        assertEquals(earpiece.id, audio.communicationDevice?.id)
    }

    @Test fun afterEndAHoldIsNotReported() {
        start(1)
        end()
        phone(AudioManager.MODE_IN_CALL)
        assertNull(held[1])
    }

    @Test
    @Config(shadows = [CountingModeAudioManagerShadow::class])
    fun aResumeSetsTheModeAgainEvenThoughItAlreadyReadsInCommunication() {
        val modeCalls = Shadow.extract<CountingModeAudioManagerShadow>(audio)
        start(1)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        otherAppCaptures(99)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        val callsWhileHeld = modeCalls.setModeCalls
        otherAppCaptures()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(callsWhileHeld + 1, modeCalls.setModeCalls)
    }

    /** Setting NORMAL here stands in for AudioService dropping an idle owner's mode. */
    @Test
    @Config(shadows = [CountingModeAudioManagerShadow::class])
    fun anIdleOwnersDroppedModeIsLeftToThePlatform() {
        val modeCalls = Shadow.extract<CountingModeAudioManagerShadow>(audio)
        start(1)
        audio.mode = AudioManager.MODE_NORMAL
        val callsAfterTheDrop = modeCalls.setModeCalls
        idle()
        assertEquals(callsAfterTheDrop, modeCalls.setModeCalls)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertNull(held[1])
    }

    private companion object {
        const val OURS = 41
    }
}
