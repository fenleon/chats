package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import android.media.MediaRecorder
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fenleon.chats.ChatClient
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.PermissionRequestLauncher
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightPlaybackState
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.getOrNull
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import java.io.File
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The "record a voice note" screen — the scan-legal LightScreen port of dev's
 * VoiceNoteActivity (activities can't exist in the scanned tool module, so
 * recording lives in the ViewModel and the mic permission goes through the
 * SDK's server-routed launcher instead of ActivityResultContracts).
 *
 * Recording starts as soon as the panel opens — Opus in an ogg container (the
 * MSC3245 canonical voice-message format, ~2-3× smaller than AAC/m4a at
 * speech bitrates); LINE rooms record AAC in an m4a container instead, the
 * only format LINE accepts without a bridge-side transcode. Tap to stop; the
 * take plays back; SEND uploads it as an m.audio message in [roomId]. A mic
 * denial shows why, with a retry — never a silent drop.
 */
class RecordVoiceNoteScreen(
    private val sealedActivity: SealedLightActivity,
    private val roomId: String,
    private val network: String? = null,
) : LightScreen<Boolean, RecordVoiceNoteViewModel>(sealedActivity) {

    override val viewModelClass: Class<RecordVoiceNoteViewModel>
        get() = RecordVoiceNoteViewModel::class.java

    override fun createViewModel(): RecordVoiceNoteViewModel =
        RecordVoiceNoteViewModel(
            roomId,
            lightContext,
            DefaultLightAudio(sealedActivity),
            lineRoomHint = network?.trim().equals("line", ignoreCase = true),
        )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val micLauncher = rememberPermissionRequestLauncher(
            "android.permission.RECORD_AUDIO",
        )
        LaunchedEffect(Unit) { viewModel.begin(micLauncher) }
        // m:ss ticker while recording (MediaRecorder has no position query —
        // the elapsed time comes from the wall clock) and while the pre-send
        // preview plays (feedback 2026-08-27). The VM state is Compose
        // MutableState — reading .value here subscribes the composition.
        val recording = viewModel.recording.value
        val playing = viewModel.playing.value
        val elapsedSeconds = viewModel.elapsedSeconds.value
        val finalDurationSeconds = viewModel.finalDurationSeconds.value
        val previewing = viewModel.previewing.value
        val sending = viewModel.sending.value
        val micDenied = viewModel.micDenied.value
        val sendFailed = viewModel.sendFailed.value
        LaunchedEffect(recording, playing) {
            while (recording || playing) {
                viewModel.tick()
                delay(1000)
            }
        }

        LightTheme(colors = themeColors) {
            // Height of the timer slot under the icon — also reserved above
            // it, so the ICON (not the icon+timer block) sits on the panel's
            // vertical center with the timer hanging below.
            val timerSlotHeight = 3f.gridUnitsAsDp()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(modifier = Modifier.height(timerSlotHeight))
                        // Record → tap to stop → play the take back → SEND in
                        // the bottom bar (RETRY, X, SEND).
                        Box(
                            modifier = Modifier
                                .size(96.dp)
                                .lightClickable(
                                    enabled = !sending,
                                    onClick = { viewModel.onCenterTap() },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightIcon(
                                icon = when {
                                    recording -> LightIcons.STOP
                                    previewing && playing -> LightIcons.PAUSE
                                    previewing -> LightIcons.PLAY
                                    else -> LightIcons.MICROPHONE
                                },
                                size = 3f,
                                contentDescription = when {
                                    micDenied -> "Allow microphone"
                                    recording -> "Stop recording"
                                    previewing -> if (playing) "Pause preview" else "Play preview"
                                    else -> "Record voice note"
                                },
                            )
                        }
                        // Only the states that NEED words show any: the mic
                        // denial and the send progress. Control states are
                        // purely icon + timer.
                        when {
                            micDenied -> LightText(
                                text = "Microphone permission is needed to record.",
                                variant = LightTextVariant.Copy,
                                modifier = Modifier.padding(top = 2f.gridUnitsAsDp()),
                            )
                            sending -> LightText(
                                text = "Sending…",
                                variant = LightTextVariant.Copy,
                                modifier = Modifier.padding(top = 2f.gridUnitsAsDp()),
                            )
                        }
                        Box(
                            modifier = Modifier.height(timerSlotHeight),
                            contentAlignment = Alignment.Center,
                        ) {
                            val timerText = when {
                                recording -> DateUtils.formatElapsedTime(elapsedSeconds.toLong())
                                previewing && playing ->
                                    DateUtils.formatElapsedTime(elapsedSeconds.toLong())
                                previewing ->
                                    DateUtils.formatElapsedTime(finalDurationSeconds.toLong())
                                else -> null
                            }
                            if (timerText != null) {
                                LightText(
                                    text = timerText,
                                    variant = LightTextVariant.Fine,
                                )
                            }
                        }
                        if (sendFailed) {
                            LightText(
                                text = "Couldn't send — tap SEND to retry.",
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                            )
                        }
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = listOf(
                        if ((previewing || sendFailed) && !sending) {
                            LightBarButton.Text(
                                text = "RETRY",
                                onClick = { viewModel.retryRecording() },
                            )
                        } else {
                            null
                        },
                        // X in the middle dismisses — no top-bar back. A
                        // recorded take is discarded on hide (onScreenHide).
                        LightBarButton.LightIcon(
                            icon = LightIcons.CLOSE,
                            onClick = { goBack() },
                            contentDescription = "Discard voice note",
                        ),
                        if ((previewing || sendFailed) && !sending) {
                            LightBarButton.Text(
                                text = "SEND",
                                onClick = { viewModel.sendCurrent { goBack(true) } },
                            )
                        } else {
                            null
                        },
                    ),
                )
            }
        }
    }
}

class RecordVoiceNoteViewModel(
    private val roomId: String,
    private val lightContext: SealedLightContext,
    private val audio: LightAudio,
    private val lineRoomHint: Boolean = false,
) : LightViewModel<Boolean>() {

    val recording = mutableStateOf(false)
    val previewing = mutableStateOf(false)
    val playing = mutableStateOf(false)
    val sending = mutableStateOf(false)
    val micDenied = mutableStateOf(false)
    val sendFailed = mutableStateOf(false)
    val elapsedSeconds = mutableStateOf(0)
    val finalDurationSeconds = mutableStateOf(0)

    private var recordingStartedAt: Long? = null
    private var finalDurationMs: Long = 0L
    /** Waveform bars (0..255, 64 bins) sent as org.matrix.msc1767.audio.waveform
     *  so WhatsApp renders the voice-note waveform. */
    private var finalWaveform: List<Int> = emptyList()
    private val amplitudeSamples = mutableListOf<Int>()
    private var waveformJob: Job? = null
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    /** SDK player for the pre-send preview (speech usage → media volume,
     *  the system volume panel controls it). */
    private var previewPlayer: LightAudioPlayer? = null
    /** True between a fired permission launch and the screen's return. */
    private var awaitingMicPermission = false
    private var micLauncher: PermissionRequestLauncher? = null

    override fun onScreenShow(screen: SimpleLightScreen<Boolean>) {
        super.onScreenShow(screen)
        if (!awaitingMicPermission) return
        awaitingMicPermission = false
        // Back from the permission panel — re-check through the server, then
        // start (or show the denial).
        checkMicThenStart()
    }

    /**
     * First composition: start the take immediately (the idle mic icon must
     * not flash) when the grant exists; otherwise fire the permission launch
     * (the re-check lands in [onScreenShow]). No launcher seam = broken SDK —
     * show the denial instead of a silent drop.
     */
    fun begin(launcher: PermissionRequestLauncher?) {
        micLauncher = launcher
        checkMicThenStart()
    }

    private fun checkMicThenStart() {
        viewModelScope.launch {
            val granted = checkPermission(PERMISSION).getOrNull()
                ?.permissionResult == LightServiceMethod.GetPermission.Result.Granted
            if (granted) {
                startRecording()
            } else if (micLauncher != null) {
                micLauncher?.launch()
                awaitingMicPermission = true
            } else {
                micDenied.value = true
            }
        }
    }

    /** Shared center-tap handler (the icon AND the label — feedback 2026-08-27). */
    fun onCenterTap() {
        when {
            micDenied.value -> {
                micDenied.value = false
                checkMicThenStart()
            }
            recording.value -> stopRecording()
            previewing.value -> togglePreviewPlayback()
            else -> checkMicThenStart()
        }
    }

    private suspend fun startRecording() {
        // The UI network label lags for fresh rooms (network map TTL); the
        // server's m.bridge state is authoritative.
        val lineRoom = lineRoomHint || withContext(Dispatchers.IO) { ChatClient.isLineRoom(roomId) }
        val cacheDir = File(lightContext.filesDir, "cache").apply { mkdirs() }
        val ext = if (lineRoom) "m4a" else "ogg"
        val file = File(cacheDir, "voice_${System.currentTimeMillis()}.$ext")
        val r = runCatching {
            // No-arg constructor (deprecated on API 31+): avoids needing a
            // Context — the SDK only exposes filesDir/dataStore to tools.
            MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                if (lineRoom) {
                    // LINE audio is m4a/AAC; the LINE bridge sends audio/mp4
                    // untouched and transcodes everything else via ffmpeg.
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(64_000)
                    setAudioSamplingRate(48_000)
                } else {
                    // Opus in an ogg container (MSC3245 voice messages). Opus
                    // native sample rates are 8/12/16/24/48 kHz; 48 kHz is the
                    // default. 32 kbps is transparent for speech.
                    setOutputFormat(MediaRecorder.OutputFormat.OGG)
                    setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                    setAudioEncodingBitRate(32_000)
                    setAudioSamplingRate(48_000)
                }
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
        }.getOrElse { e ->
            android.util.Log.w(TAG, "startRecording failed", e)
            micDenied.value = false
            sendFailed.value = true
            return
        }
        recorder = r
        outputFile = file
        finalWaveform = emptyList()
        synchronized(amplitudeSamples) { amplitudeSamples.clear() }
        waveformJob?.cancel()
        waveformJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(WAVEFORM_SAMPLE_MS)
                val amplitude = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                synchronized(amplitudeSamples) { amplitudeSamples.add(amplitude) }
            }
        }
        recordingStartedAt = SystemClock.elapsedRealtime()
        elapsedSeconds.value = 0
        recording.value = true
    }

    /** Stops + releases the recorder (idempotent). */
    private fun releaseRecorder() {
        waveformJob?.cancel()
        waveformJob = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
    }

    private fun stopRecording() {
        val startedAt = recordingStartedAt
        releaseRecorder()
        recordingStartedAt = null
        // Exact wall-clock length for the event's info.duration (the bridge
        // forwards it as LINE's DURATION/AUDLEN); the timer only has 1 s
        // resolution.
        finalDurationMs = startedAt
            ?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(1L) }
            ?: (finalDurationSeconds.value * 1000L)
        finalWaveform = synchronized(amplitudeSamples) { buildWaveform(amplitudeSamples.toList()) }
        // Keep the recorded length in the timer slot (feedback 2026-08-27:
        // "show you the final length where it was counting").
        finalDurationSeconds.value = (finalDurationMs / 1000L).toInt()
        recording.value = false
        // Only enter the preview state if there's a take to preview.
        previewing.value = outputFile != null
    }

    /** Peak amplitude samples → fixed 64-bar waveform in WhatsApp's 0..255 range. */
    private fun buildWaveform(samples: List<Int>): List<Int> {
        if (samples.isEmpty()) return emptyList()
        return List(WAVEFORM_BINS) { i ->
            val from = (i * samples.size / WAVEFORM_BINS).coerceAtMost(samples.size - 1)
            val to = maxOf(from + 1, (i + 1) * samples.size / WAVEFORM_BINS).coerceAtMost(samples.size)
            val peak = samples.subList(from, to).maxOrNull() ?: 0
            (peak * 255L / 32767L).toInt().coerceIn(0, 255)
        }
    }

    /** Toggles playback of the recorded take before it's sent. */
    private fun togglePreviewPlayback() {
        val player = previewPlayer
        when {
            player != null && player.isPlaying.value -> {
                player.pause()
                playing.value = false
            }
            player != null -> {
                player.seekTo(0)
                player.play()
                playing.value = true
            }
            else -> {
                val file = outputFile ?: return
                val created = newPreviewPlayer() ?: return
                runCatching {
                    created.setSource(file)
                    created.play()
                    playing.value = true
                }.onFailure { playing.value = false }
            }
        }
    }

    private fun newPreviewPlayer(): LightAudioPlayer? {
        if (previewPlayer != null) return previewPlayer
        val player = runCatching {
            audio.newPlayer(
                LightPlayerSpec(
                    usage = LightAudioUsage.Speech,
                    playback = com.thelightphone.sdk.audio.LightAudioPlayback.Detached,
                ),
            )
        }.getOrNull() ?: return null
        previewPlayer = player
        viewModelScope.launch {
            player.playbackState.collect { state ->
                if (state == LightPlaybackState.Ended) playing.value = false
            }
        }
        viewModelScope.launch {
            player.error.collect { error ->
                if (error != null) playing.value = false
            }
        }
        return player
    }

    private fun stopPreviewPlayer() {
        runCatching { previewPlayer?.stop() }
        runCatching { previewPlayer?.release() }
        previewPlayer = null
        playing.value = false
    }

    override fun onCleared() {
        stopPreviewPlayer()
        super.onCleared()
    }

    /**
     * RETRY: deletes the take and starts a fresh recording — there is no
     * idle "tap to record" step, so the new take begins immediately.
     */
    fun retryRecording() {
        stopPreviewPlayer()
        outputFile?.delete()
        outputFile = null
        previewing.value = false
        playing.value = false
        sendFailed.value = false
        finalDurationSeconds.value = 0
        finalDurationMs = 0L
        finalWaveform = emptyList()
        checkMicThenStart()
    }

    /** Once-per-second UI tick (recording wall clock / preview position). */
    fun tick() {
        elapsedSeconds.value = when {
            recording.value -> recordingStartedAt
                ?.let { ((SystemClock.elapsedRealtime() - it) / 1000).toInt() } ?: 0
            playing.value -> (previewPlayer?.positionMs?.value?.let { (it / 1000).toInt() }
                ?: finalDurationSeconds.value).coerceAtMost(finalDurationSeconds.value)
            else -> elapsedSeconds.value
        }
    }

    /** SEND: uploads the take; a failure keeps it + SEND for a retry
     *  (feedback 2026-08-19: a failed send must not vanish silently). */
    fun sendCurrent(onDone: () -> Unit) {
        val file = outputFile ?: run { onDone(); return }
        previewing.value = false
        sendFailed.value = false
        sending.value = true
        stopPreviewPlayer()
        if (file.length() <= 0) {
            file.delete()
            sending.value = false
            onDone()
            return
        }
        viewModelScope.launch {
            val sent = withContext(Dispatchers.IO) {
                ChatClient.sendVoiceNote(roomId, file, finalDurationMs, finalWaveform)
            }
            if (sent) {
                file.delete()
                onDone()
            } else {
                android.util.Log.w(TAG, "VoiceNote: failed to send to room $roomId")
                outputFile = file
                sending.value = false
                previewing.value = true
                sendFailed.value = true
            }
        }
    }

    /** Leaving the screen mid-recording discards the take (dev's onStop rule). */
    override fun onScreenHide(screen: SimpleLightScreen<Boolean>) {
        super.onScreenHide(screen)
        discardRecording()
    }

    private fun discardRecording() {
        releaseRecorder()
        stopPreviewPlayer()
        outputFile?.delete()
        outputFile = null
        recordingStartedAt = null
        finalDurationMs = 0L
        finalWaveform = emptyList()
        synchronized(amplitudeSamples) { amplitudeSamples.clear() }
        elapsedSeconds.value = 0
        finalDurationSeconds.value = 0
        recording.value = false
        previewing.value = false
        playing.value = false
        sending.value = false
        sendFailed.value = false
    }

    companion object {
        private const val TAG = "RecordVoiceNote"
        private const val PERMISSION = "android.permission.RECORD_AUDIO"
        private const val WAVEFORM_SAMPLE_MS = 100L
        private const val WAVEFORM_BINS = 64
    }
}
