package com.example.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.data.local.EmotionState
import com.example.data.repository.EmochiRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * 10/10 2-Tier Emotional Neural + Enhanced Device TTS Engine for Emochi.
 *
 * - Layer 1 (Default, Free, 0 MB APK bloat): Microsoft Edge Neural TTS via [EdgeNeuralTtsClient]
 *   with live [EmotionState] & literary dialogue/narration SSML prosody ([EmotionalTtsProsodyEngine]),
 *   15 MB LRU MP3 disk cache, and seamless multi-batch [MediaPlayer] playback.
 * - Layer 2 (Offline / Silent Automatic Fallback): High-quality Android [TextToSpeech] voices
 *   (`QUALITY_VERY_HIGH`, `tr-tr-x-*-network`, `tr-tr-x-ama-local` prioritized) with per-segment
 *   dynamic rate/pitch and `playSilentUtterance` breath pauses.
 * - Cold-start safety: requests arriving before `TextToSpeech.onInit` finishes are queued in
 *   [pendingSpeakRequest] and played automatically on ready.
 * - Zero stuck equalizer guarantee: done/error/stop/audio-focus-loss/onStop always resets
 *   [speakingMessageId], [isSpeaking], releases [MediaPlayer], and abandons audio focus.
 * - Bidirectional [BookAudioController] deconfliction.
 */
class ChatTtsManager(context: Context) {

    data class TtsVoiceOption(
        val name: String,
        val displayName: String,
        val localeTag: String,
        val isTurkish: Boolean,
        val isNetwork: Boolean,
        val qualityScore: Int
    )

    data class TtsPlaybackState(
        val isPlaying: Boolean = false,
        val isPaused: Boolean = false,
        val messageId: String? = null,
        val currentSegmentIndex: Int = 0,
        val totalSegments: Int = 0,
        val speechRate: Float = 1.0f,
        val engineLabel: String = ""
    ) {
        val isActive: Boolean get() = messageId != null && (isPlaying || isPaused)
        val progressFraction: Float
            get() = if (totalSegments <= 0) 0f
            else ((currentSegmentIndex + 1).toFloat() / totalSegments.toFloat()).coerceIn(0f, 1f)
    }

    private data class ActiveDeviceResumeContext(
        val messageId: String?,
        val rawText: String,
        val speed: Float,
        val pitch: Float,
        val voiceName: String,
        val languageTag: String,
        val readActions: Boolean,
        val emotionState: EmotionState?,
        val allSegments: List<EmotionalTtsProsodyEngine.ProsodySegment>
    )

    private data class PendingSpeakRequest(
        val messageId: String?,
        val rawText: String,
        val speed: Float,
        val pitch: Float,
        val voiceName: String,
        val languageTag: String,
        val readActions: Boolean,
        val emotionState: EmotionState?,
        val precomputedSegments: List<EmotionalTtsProsodyEngine.ProsodySegment>? = null
    )

    private val appContext: Context = context.applicationContext
    private val quickPrefs = appContext.getSharedPreferences(QUICK_PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val ttsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var tts: TextToSpeech? = null
    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    private val mediaPlayerLock = Any()
    private var activeNeuralJob: Job? = null

    @Volatile
    private var isInitialized: Boolean = false
    @Volatile
    private var activeSessionId: String? = null
    @Volatile
    private var activeFinalUtteranceId: String? = null
    @Volatile
    private var pendingSpeakRequest: PendingSpeakRequest? = null

    @Volatile
    private var isPausedFlag: Boolean = false
    @Volatile
    private var quickSpeechRate: Float = loadPersistedQuickRate()
    @Volatile
    private var activeDeviceResumeContext: ActiveDeviceResumeContext? = null
    @Volatile
    private var activeDeviceBaseOffset: Int = 0
    @Volatile
    private var activeDeviceCurrentIndex: Int = 0

    @Volatile
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusLock = Any()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    private val _playbackState = MutableStateFlow(TtsPlaybackState(speechRate = quickSpeechRate))
    val playbackState: StateFlow<TtsPlaybackState> = _playbackState.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<TtsVoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<TtsVoiceOption>> = _availableVoices.asStateFlow()

    private val _isTurkishVoiceMissing = MutableStateFlow(false)
    val isTurkishVoiceMissing: StateFlow<Boolean> = _isTurkishVoiceMissing.asStateFlow()

    /** Diagnostic/test indicator of which layer served the most recent utterance ("neural" | "device" | "none"). */
    @Volatile
    var lastActiveTier: String = "none"
        private set

    /** Optional test hook to play synthesized MP3 files without real Android MediaPlayer hardware. */
    @Volatile
    internal var playNeuralFileOverride: (suspend (File) -> Boolean)? = null

    /** Optional test hook to bypass Android TextToSpeech binder calls in isolated unit tests. */
    @Volatile
    internal var deviceSpeakOverride: ((List<EmotionalTtsProsodyEngine.ProsodySegment>, String) -> Boolean)? = null

    private fun loadPersistedQuickRate(): Float {
        return try {
            val saved = quickPrefs.getFloat(KEY_QUICK_RATE, 1.0f)
            if (saved in QUICK_RATE_STEPS) saved else 1.0f
        } catch (_: Exception) {
            1.0f
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> stop()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (_isSpeaking.value) pause()
            }
        }
    }

    private val bookPlaybackListener: () -> Unit = {
        if (_isSpeaking.value || isPausedFlag) {
            stop()
        }
    }

    init {
        BookAudioController.onPlaybackStarted = bookPlaybackListener
        try {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    isInitialized = true
                    configureEngine()
                    flushPendingSpeakRequest()
                } else {
                    isInitialized = false
                    pendingSpeakRequest = null
                    ttsScope.launch { clearSpeakingState() }
                }
            }
        } catch (_: Exception) {
            isInitialized = false
            pendingSpeakRequest = null
            ttsScope.launch { clearSpeakingState() }
        }
    }

    private fun configureEngine() {
        val engine = tts ?: return
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val result = engine.setLanguage(Locale.forLanguageTag("tr-TR"))
            val trMissing = result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED
            _isTurkishVoiceMissing.value = trMissing
            if (trMissing) {
                engine.setLanguage(Locale.getDefault())
            }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    val session = activeSessionId
                    if (utteranceId != null && session != null && utteranceId.startsWith(session)) {
                        _isSpeaking.value = true
                        val suffix = utteranceId.removePrefix("${session}_")
                        val localIdx = suffix.toIntOrNull()
                        if (localIdx != null) {
                            val globalIdx = activeDeviceBaseOffset + localIdx
                            activeDeviceCurrentIndex = globalIdx
                            val current = _playbackState.value
                            _playbackState.value = current.copy(
                                isPlaying = true,
                                isPaused = false,
                                currentSegmentIndex = globalIdx.coerceAtLeast(0)
                            )
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null && utteranceId == activeFinalUtteranceId) {
                        ttsScope.launch { clearSpeakingState() }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val session = activeSessionId
                    if (utteranceId == null || (session != null && utteranceId.startsWith(session))) {
                        ttsScope.launch { clearSpeakingState() }
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    val session = activeSessionId
                    if (utteranceId == null || (session != null && utteranceId.startsWith(session))) {
                        ttsScope.launch { clearSpeakingState() }
                    }
                }
            })
            refreshVoices()
        } catch (_: Exception) {
        }
    }

    private fun flushPendingSpeakRequest() {
        val req = pendingSpeakRequest ?: return
        pendingSpeakRequest = null
        speakWithDeviceEngine(
            messageId = req.messageId,
            rawText = req.rawText,
            speed = req.speed,
            pitch = req.pitch,
            voiceName = req.voiceName,
            languageTag = req.languageTag,
            readActions = req.readActions,
            emotionState = req.emotionState,
            precomputedSegments = req.precomputedSegments
        )
    }

    /** Test helper to simulate `TextToSpeech.OnInitListener(SUCCESS)` firing after cold-start. */
    internal fun simulateInitCompleteForTest() {
        isInitialized = true
        flushPendingSpeakRequest()
    }

    /** Test helper to simulate `UtteranceProgressListener.onError(...)` and verify equalizer resets. */
    internal fun simulateUtteranceErrorForTest() {
        clearSpeakingState()
    }

    fun refreshVoices() {
        val engine = tts ?: return
        if (!isInitialized) return
        try {
            val rawVoices: Set<Voice> = engine.voices ?: emptySet()
            val filtered = rawVoices
                .filter { v ->
                    val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                    lang == "tr" || lang == "en"
                }
                .mapIndexed { idx, v ->
                    val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                    val isTr = lang == "tr"
                    val isNet = v.isNetworkConnectionRequired
                    val country = v.locale?.country?.uppercase(Locale.ROOT).orEmpty()
                    val langLabel = if (isTr) "Türkçe" else "İngilizce"
                    val regionSuffix = if (country.isNotBlank() && country != "TR") " ($country)" else ""
                    val qualityTag = when {
                        v.quality >= Voice.QUALITY_VERY_HIGH -> "HD+"
                        v.quality >= Voice.QUALITY_HIGH -> "HD"
                        else -> ""
                    }
                    val shortCode = v.name
                        .substringAfterLast('#')
                        .substringAfterLast('-')
                        .replace("-local", "")
                        .replace("-network", "")
                        .take(10)
                        .ifBlank { "${idx + 1}" }
                    val label = buildString {
                        append(langLabel)
                        append(regionSuffix)
                        append(" • ")
                        append(shortCode.uppercase(Locale.ROOT))
                        if (qualityTag.isNotBlank()) {
                            append(" ")
                            append(qualityTag)
                        }
                    }
                    TtsVoiceOption(
                        name = v.name,
                        displayName = label,
                        localeTag = v.locale?.toLanguageTag().orEmpty(),
                        isTurkish = isTr,
                        isNetwork = isNet,
                        qualityScore = computeEnhancedVoiceScore(v.name, v.quality, isTr, isNet)
                    )
                }
                .sortedWith(
                    compareByDescending<TtsVoiceOption> { it.isTurkish }
                        .thenByDescending { it.qualityScore }
                        .thenBy { it.name }
                )
            _availableVoices.value = filtered
            if (filtered.none { it.isTurkish }) {
                val avail = try { engine.isLanguageAvailable(Locale.forLanguageTag("tr-TR")) } catch (_: Exception) { TextToSpeech.LANG_AVAILABLE }
                _isTurkishVoiceMissing.value = avail == TextToSpeech.LANG_MISSING_DATA || avail == TextToSpeech.LANG_NOT_SUPPORTED
            } else {
                _isTurkishVoiceMissing.value = false
            }
        } catch (_: Exception) {
        }
    }

    fun speakMessage(
        messageId: String?,
        rawText: String,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
        voiceName: String = "",
        languageTag: String = "tr",
        readActions: Boolean = AppFeatureFlags.isTtsReadActionsEnabled,
        emotionState: EmotionState? = null,
        overrideNeuralVoiceId: String? = null
    ): Boolean {
        val segments = EmotionalTtsProsodyEngine.buildProsodySegments(
            rawText = rawText,
            emotionState = emotionState,
            baseSpeed = speed,
            basePitch = pitch,
            readActions = readActions,
            emotionalProsodyEnabled = AppFeatureFlags.isTtsEmotionalProsodyEnabled,
            maxChunkChars = DEFAULT_MAX_CHUNK_CHARS
        )
        if (segments.isEmpty()) {
            stop()
            return false
        }

        // Prevent clash with BookReaderView chapter soundtrack
        BookAudioController.pauseIfPlaying()

        // Cancel any previous playback before starting the new message
        cancelActivePlaybackOnly()

        val useNeural = AppFeatureFlags.getTtsEngineMode() == AppFeatureFlags.TTS_ENGINE_NEURAL
        if (useNeural) {
            startNeuralPlaybackWithSilentFallback(
                messageId = messageId,
                rawText = rawText,
                segments = segments,
                speed = speed,
                pitch = pitch,
                deviceVoiceName = voiceName,
                languageTag = languageTag,
                readActions = readActions,
                emotionState = emotionState,
                overrideNeuralVoiceId = overrideNeuralVoiceId
            )
            return true
        }

        return speakWithDeviceEngine(
            messageId = messageId,
            rawText = rawText,
            speed = speed,
            pitch = pitch,
            voiceName = voiceName,
            languageTag = languageTag,
            readActions = readActions,
            emotionState = emotionState,
            precomputedSegments = segments
        )
    }

    private fun startNeuralPlaybackWithSilentFallback(
        messageId: String?,
        rawText: String,
        segments: List<EmotionalTtsProsodyEngine.ProsodySegment>,
        speed: Float,
        pitch: Float,
        deviceVoiceName: String,
        languageTag: String,
        readActions: Boolean,
        emotionState: EmotionState?,
        overrideNeuralVoiceId: String? = null
    ) {
        val sessionId = "emochi_neural_${UUID.randomUUID().toString().take(8)}"
        activeSessionId = sessionId
        activeFinalUtteranceId = null
        pendingSpeakRequest = null
        isPausedFlag = false
        activeDeviceResumeContext = null
        _speakingMessageId.value = messageId
        _isSpeaking.value = true
        requestAudioFocus()

        val preferredNeuralVoice = overrideNeuralVoiceId?.takeIf { it.isNotBlank() }
            ?: resolveNeuralVoiceId(languageTag)
        val xmlLang = if (preferredNeuralVoice.startsWith("en-", ignoreCase = true)) "en-US" else "tr-TR"
        val batches = EmotionalTtsProsodyEngine.batchSegmentsForNeural(segments)
        _playbackState.value = TtsPlaybackState(
            isPlaying = true,
            isPaused = false,
            messageId = messageId,
            currentSegmentIndex = 0,
            totalSegments = batches.size.coerceAtLeast(1),
            speechRate = quickSpeechRate,
            engineLabel = "Nöral Ses"
        )

        activeNeuralJob = ttsScope.launch {
            var currentBatchIdx = 0
            var prefetchedNext: Deferred<File?>? = null

            fun handoffRemainingToDevice(startBatchIdx: Int) {
                prefetchedNext?.cancel()
                prefetchedNext = null
                if (activeSessionId != sessionId) return
                val remainingSegments = if (startBatchIdx <= 0) {
                    segments
                } else {
                    batches.subList(startBatchIdx.coerceAtMost(batches.size), batches.size).flatten()
                }
                if (remainingSegments.isNotEmpty()) {
                    speakWithDeviceEngine(
                        messageId = messageId,
                        rawText = rawText,
                        speed = speed,
                        pitch = pitch,
                        voiceName = deviceVoiceName,
                        languageTag = languageTag,
                        readActions = readActions,
                        emotionState = emotionState,
                        precomputedSegments = remainingSegments
                    )
                } else {
                    clearSpeakingState()
                }
            }

            try {
                for (idx in batches.indices) {
                    currentBatchIdx = idx
                    if (activeSessionId != sessionId) {
                        prefetchedNext?.cancel()
                        return@launch
                    }
                    val mp3File: File? = if (prefetchedNext != null) {
                        val deferred = prefetchedNext
                        prefetchedNext = null
                        deferred?.await()
                    } else {
                        val ssml = EmotionalTtsProsodyEngine.buildSsml(
                            voiceName = preferredNeuralVoice,
                            segments = batches[idx],
                            xmlLang = xmlLang
                        )
                        EdgeNeuralTtsClient.synthesizeToCachedMp3(
                            context = appContext,
                            voiceId = preferredNeuralVoice,
                            ssml = ssml
                        )
                    }
                    if (activeSessionId != sessionId) {
                        prefetchedNext?.cancel()
                        return@launch
                    }

                    if (mp3File == null) {
                        // Zero-interruption silent fallback to Layer 2 (Enhanced Device TTS + Prosody):
                        // finishes ALL segments if batch 0 failed, or remaining batches [idx..last] if mid-message!
                        handoffRemainingToDevice(idx)
                        return@launch
                    }

                    // Prefetch batch N+1 asynchronously while batch N plays so there is zero gap!
                    if (idx + 1 < batches.size) {
                        val nextBatch = batches[idx + 1]
                        prefetchedNext = async(Dispatchers.IO) {
                            val nextSsml = EmotionalTtsProsodyEngine.buildSsml(
                                voiceName = preferredNeuralVoice,
                                segments = nextBatch,
                                xmlLang = xmlLang
                            )
                            EdgeNeuralTtsClient.synthesizeToCachedMp3(
                                context = appContext,
                                voiceId = preferredNeuralVoice,
                                ssml = nextSsml
                            )
                        }
                    }

                    lastActiveTier = "neural"
                    _playbackState.value = _playbackState.value.copy(
                        isPlaying = !isPausedFlag,
                        isPaused = isPausedFlag,
                        currentSegmentIndex = idx,
                        totalSegments = batches.size.coerceAtLeast(1),
                        speechRate = quickSpeechRate,
                        engineLabel = "Nöral Ses"
                    )
                    val playedOk = playMp3FileBlocking(mp3File, sessionId)
                    if (!playedOk) {
                        if (activeSessionId == sessionId) {
                            handoffRemainingToDevice(idx)
                        } else {
                            prefetchedNext?.cancel()
                        }
                        return@launch
                    }
                }
                if (activeSessionId == sessionId) {
                    clearSpeakingState()
                }
            } catch (ce: CancellationException) {
                prefetchedNext?.cancel()
                throw ce
            } catch (_: Exception) {
                if (activeSessionId == sessionId) {
                    handoffRemainingToDevice(currentBatchIdx)
                } else {
                    prefetchedNext?.cancel()
                }
            }
        }
    }

    private suspend fun playMp3FileBlocking(file: File, sessionId: String): Boolean {
        val overridePlayer = playNeuralFileOverride
        if (overridePlayer != null) {
            return try {
                overridePlayer(file)
            } catch (_: Exception) {
                false
            }
        }
        if (!file.exists() || file.length() == 0L) return false
        return withContext(Dispatchers.Main.immediate) {
            if (activeSessionId != sessionId) return@withContext false
            suspendCancellableCoroutine { cont ->
                releaseMediaPlayer()
                val player = MediaPlayer()
                val installed = synchronized(mediaPlayerLock) {
                    if (activeSessionId == sessionId && cont.isActive) {
                        mediaPlayer = player
                        true
                    } else {
                        false
                    }
                }
                if (!installed) {
                    safeReleasePlayer(player)
                    if (cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                try {
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    player.setDataSource(file.absolutePath)
                    player.setOnCompletionListener {
                        releaseMediaPlayer(expected = player)
                        if (cont.isActive) cont.resume(true)
                    }
                    player.setOnErrorListener { _, _, _ ->
                        releaseMediaPlayer(expected = player)
                        if (cont.isActive) cont.resume(false)
                        true
                    }
                    player.setOnPreparedListener { mp ->
                        val stillActive = synchronized(mediaPlayerLock) {
                            mediaPlayer === player && activeSessionId == sessionId && cont.isActive
                        }
                        if (stillActive) {
                            try {
                                applyMediaPlayerSpeed(mp, quickSpeechRate)
                                if (!isPausedFlag) {
                                    mp.start()
                                }
                            } catch (_: Exception) {
                                releaseMediaPlayer(expected = player)
                                if (cont.isActive) cont.resume(false)
                            }
                        } else {
                            releaseMediaPlayer(expected = player)
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    cont.invokeOnCancellation {
                        releaseMediaPlayer(expected = player)
                    }
                    player.prepareAsync()
                } catch (_: Exception) {
                    releaseMediaPlayer(expected = player)
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
    }

    private fun speakWithDeviceEngine(
        messageId: String?,
        rawText: String,
        speed: Float,
        pitch: Float,
        voiceName: String,
        languageTag: String,
        readActions: Boolean,
        emotionState: EmotionState?,
        precomputedSegments: List<EmotionalTtsProsodyEngine.ProsodySegment>? = null,
        startSegmentOffset: Int = 0
    ): Boolean {
        val allSegments = precomputedSegments ?: EmotionalTtsProsodyEngine.buildProsodySegments(
            rawText = rawText,
            emotionState = emotionState,
            baseSpeed = speed,
            basePitch = pitch,
            readActions = readActions,
            emotionalProsodyEnabled = AppFeatureFlags.isTtsEmotionalProsodyEnabled,
            maxChunkChars = DEFAULT_MAX_CHUNK_CHARS
        )
        if (allSegments.isEmpty()) {
            clearSpeakingState()
            return false
        }
        val safeOffset = startSegmentOffset.coerceIn(0, allSegments.lastIndex)
        val segments = if (safeOffset == 0) allSegments else allSegments.subList(safeOffset, allSegments.size)

        activeDeviceResumeContext = ActiveDeviceResumeContext(
            messageId = messageId,
            rawText = rawText,
            speed = speed,
            pitch = pitch,
            voiceName = voiceName,
            languageTag = languageTag,
            readActions = readActions,
            emotionState = emotionState,
            allSegments = allSegments
        )
        activeDeviceBaseOffset = safeOffset
        activeDeviceCurrentIndex = safeOffset
        isPausedFlag = false

        // Cold-start race protection: queue until onInit(SUCCESS) completes
        if (!isInitialized) {
            pendingSpeakRequest = PendingSpeakRequest(
                messageId = messageId,
                rawText = rawText,
                speed = speed,
                pitch = pitch,
                voiceName = voiceName,
                languageTag = languageTag,
                readActions = readActions,
                emotionState = emotionState,
                precomputedSegments = segments
            )
            _speakingMessageId.value = messageId
            _isSpeaking.value = true
            _playbackState.value = TtsPlaybackState(
                isPlaying = true,
                isPaused = false,
                messageId = messageId,
                currentSegmentIndex = safeOffset,
                totalSegments = allSegments.size,
                speechRate = quickSpeechRate,
                engineLabel = "Cihaz Sesi"
            )
            return true
        }

        val sessionId = "emochi_tts_${UUID.randomUUID().toString().take(8)}"
        activeSessionId = sessionId
        activeFinalUtteranceId = "${sessionId}_${segments.lastIndex}"
        _speakingMessageId.value = messageId
        _isSpeaking.value = true
        lastActiveTier = "device"
        _playbackState.value = TtsPlaybackState(
            isPlaying = true,
            isPaused = false,
            messageId = messageId,
            currentSegmentIndex = safeOffset,
            totalSegments = allSegments.size,
            speechRate = quickSpeechRate,
            engineLabel = "Cihaz Sesi"
        )
        requestAudioFocus()

        val testOverride = deviceSpeakOverride
        if (testOverride != null) {
            val ok = testOverride(segments, sessionId)
            if (!ok) clearSpeakingState()
            return ok
        }

        val engine = tts
        if (engine == null) {
            clearSpeakingState()
            return false
        }

        applyBaseVoiceSelection(engine, voiceName, languageTag)
        val rateMult = quickSpeechRate.coerceIn(0.6f, 1.8f)

        segments.forEachIndexed { idx, seg ->
            val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val utteranceId = "${sessionId}_$idx"
            try {
                engine.setSpeechRate((seg.effectiveAndroidRate * rateMult).coerceIn(0.5f, 2.0f))
                engine.setPitch(seg.effectiveAndroidPitch)
                engine.speak(seg.text, queueMode, null, utteranceId)
                if (idx < segments.lastIndex && seg.pauseAfterMs > 0L) {
                    engine.playSilentUtterance(
                        seg.pauseAfterMs,
                        TextToSpeech.QUEUE_ADD,
                        "${sessionId}_pause_$idx"
                    )
                }
            } catch (_: Exception) {
                clearSpeakingState()
                return false
            }
        }
        return true
    }

    fun previewVoice(
        voiceName: String,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
        languageTag: String = "tr",
        emotionState: EmotionState? = null,
        neuralVoiceId: String? = null
    ): Boolean {
        // Do NOT silently overwrite the user's persisted neural voice preference during preview!
        val sampleText = if (languageTag.lowercase(Locale.ROOT).startsWith("en")) {
            "*She leans closer by the violet window...* \"Hello! This is how Emochi reads stories with real emotion.\""
        } else {
            DEFAULT_PREVIEW_SAMPLE_TR
        }
        return speakMessage(
            messageId = PREVIEW_MESSAGE_ID,
            rawText = sampleText,
            speed = speed,
            pitch = pitch,
            voiceName = voiceName,
            languageTag = languageTag,
            readActions = true,
            emotionState = emotionState ?: EmotionState(
                primaryEmotions = com.example.data.local.PrimaryEmotions(joy = 60, trust = 75),
                relationshipAxes = com.example.data.local.RelationshipAxes(affectionScore = 82),
                dominantEmotion = "romantik"
            ),
            overrideNeuralVoiceId = neuralVoiceId
        )
    }

    private fun applyMediaPlayerSpeed(mp: MediaPlayer, rate: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val safeRate = rate.coerceIn(0.6f, 1.8f)
                val params = mp.playbackParams
                params.speed = safeRate
                mp.playbackParams = params
            } catch (_: Exception) {
            }
        }
    }

    fun getQuickSpeechRate(): Float = quickSpeechRate

    fun setQuickSpeechRate(rate: Float) {
        val snapped = QUICK_RATE_STEPS.minByOrNull { kotlin.math.abs(it - rate) } ?: 1.0f
        quickSpeechRate = snapped
        try {
            quickPrefs.edit().putFloat(KEY_QUICK_RATE, snapped).apply()
        } catch (_: Exception) {
        }
        val state = _playbackState.value
        _playbackState.value = state.copy(speechRate = snapped)

        // Live-apply on active Edge Neural MediaPlayer without interrupting playback
        val neuralApplied = synchronized(mediaPlayerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    val wasPlaying = mp.isPlaying
                    applyMediaPlayerSpeed(mp, snapped)
                    if (!wasPlaying && isPausedFlag && mp.isPlaying) {
                        mp.pause()
                    }
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }

        // If actively speaking on Android Device TTS, seamlessly restart current segment at the new speed
        if (!neuralApplied && _isSpeaking.value && !isPausedFlag) {
            val ctx = activeDeviceResumeContext
            if (ctx != null) {
                activeSessionId = "emochi_tts_rate_switch_${UUID.randomUUID().toString().take(6)}"
                try { tts?.stop() } catch (_: Exception) {}
                speakWithDeviceEngine(
                    messageId = ctx.messageId,
                    rawText = ctx.rawText,
                    speed = ctx.speed,
                    pitch = ctx.pitch,
                    voiceName = ctx.voiceName,
                    languageTag = ctx.languageTag,
                    readActions = ctx.readActions,
                    emotionState = ctx.emotionState,
                    precomputedSegments = ctx.allSegments,
                    startSegmentOffset = activeDeviceCurrentIndex
                )
            }
        }
    }

    fun cycleSpeechRate(): Float {
        val idx = QUICK_RATE_STEPS.indexOfFirst { kotlin.math.abs(it - quickSpeechRate) < 0.02f }
        val next = QUICK_RATE_STEPS[(idx + 1).mod(QUICK_RATE_STEPS.size)]
        setQuickSpeechRate(next)
        return next
    }

    fun pause() {
        val current = _playbackState.value
        if (!current.isActive || current.isPaused) return
        isPausedFlag = true
        val pausedNeural = synchronized(mediaPlayerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    if (mp.isPlaying) mp.pause()
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }
        if (!pausedNeural && activeDeviceResumeContext != null) {
            // Rotate sessionId so stop() callback does not wipe paused state
            activeSessionId = "emochi_tts_paused_${UUID.randomUUID().toString().take(6)}"
            activeFinalUtteranceId = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
        }
        _isSpeaking.value = false
        _playbackState.value = current.copy(isPlaying = false, isPaused = true)
    }

    fun resume() {
        val current = _playbackState.value
        if (!current.isActive || !current.isPaused) return
        isPausedFlag = false
        requestAudioFocus()

        val resumedNeural = synchronized(mediaPlayerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    applyMediaPlayerSpeed(mp, quickSpeechRate)
                    mp.start()
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }
        if (resumedNeural) {
            _isSpeaking.value = true
            _playbackState.value = current.copy(isPlaying = true, isPaused = false, speechRate = quickSpeechRate)
            return
        }

        val ctx = activeDeviceResumeContext
        if (ctx != null) {
            speakWithDeviceEngine(
                messageId = ctx.messageId,
                rawText = ctx.rawText,
                speed = ctx.speed,
                pitch = ctx.pitch,
                voiceName = ctx.voiceName,
                languageTag = ctx.languageTag,
                readActions = ctx.readActions,
                emotionState = ctx.emotionState,
                precomputedSegments = ctx.allSegments,
                startSegmentOffset = activeDeviceCurrentIndex
            )
        } else {
            clearSpeakingState()
        }
    }

    fun togglePauseResume() {
        val state = _playbackState.value
        if (!state.isActive) return
        if (state.isPaused) resume() else pause()
    }

    fun stop() {
        cancelActivePlaybackOnly()
        clearSpeakingState()
    }

    fun shutdown() {
        stop()
        if (BookAudioController.onPlaybackStarted === bookPlaybackListener) {
            BookAudioController.onPlaybackStarted = null
        }
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        isInitialized = false
        try {
            ttsScope.cancel()
        } catch (_: Exception) {
        }
    }

    private fun cancelActivePlaybackOnly() {
        pendingSpeakRequest = null
        activeNeuralJob?.cancel()
        activeNeuralJob = null
        releaseMediaPlayer()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    private fun releaseMediaPlayer(expected: MediaPlayer? = null) {
        val mp: MediaPlayer = synchronized(mediaPlayerLock) {
            val current = mediaPlayer ?: return
            if (expected != null && current !== expected) return
            mediaPlayer = null
            current
        }
        safeReleasePlayer(mp)
    }

    private fun safeReleasePlayer(mp: MediaPlayer) {
        try {
            if (mp.isPlaying) mp.stop()
        } catch (_: Exception) {
        }
        try {
            mp.reset()
        } catch (_: Exception) {
        }
        try {
            mp.release()
        } catch (_: Exception) {
        }
    }

    private fun resolveNeuralVoiceId(languageTag: String): String {
        val selected = AppFeatureFlags.getTtsNeuralVoice()
        if (selected.isNotBlank()) return selected
        return if (languageTag.lowercase(Locale.ROOT).startsWith("en")) {
            "en-US-AvaMultilingualNeural"
        } else {
            AppFeatureFlags.DEFAULT_NEURAL_VOICE
        }
    }

    private fun applyBaseVoiceSelection(
        engine: TextToSpeech,
        voiceName: String,
        languageTag: String = "tr"
    ) {
        try {
            val allVoices = engine.voices ?: emptySet()
            if (voiceName.isNotBlank()) {
                val chosen = allVoices.firstOrNull { it.name == voiceName }
                if (chosen != null) {
                    engine.voice = chosen
                    return
                }
            }
            val wantEnglish = languageTag.lowercase(Locale.ROOT).startsWith("en")
            val targetLang = if (wantEnglish) "en" else "tr"
            val bestInstalled = allVoices
                .filter { it.locale?.language?.lowercase(Locale.ROOT) == targetLang }
                .maxByOrNull { v ->
                    computeEnhancedVoiceScore(
                        name = v.name,
                        quality = v.quality,
                        isTurkish = targetLang == "tr",
                        isNetwork = v.isNetworkConnectionRequired
                    )
                }
            if (bestInstalled != null) {
                engine.voice = bestInstalled
                return
            }
            val preferredLocale = if (wantEnglish) Locale.US else Locale.forLanguageTag("tr-TR")
            val result = engine.setLanguage(preferredLocale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.getDefault())
            }
        } catch (_: Exception) {
        }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        synchronized(audioFocusLock) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setOnAudioFocusChangeListener(focusChangeListener)
                        .setWillPauseWhenDucked(false)
                        .build()
                    audioFocusRequest = req
                    am.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(
                        focusChangeListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        synchronized(audioFocusLock) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                    audioFocusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(focusChangeListener)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun clearSpeakingState() {
        activeSessionId = null
        activeFinalUtteranceId = null
        pendingSpeakRequest = null
        isPausedFlag = false
        activeDeviceResumeContext = null
        activeDeviceBaseOffset = 0
        activeDeviceCurrentIndex = 0
        _isSpeaking.value = false
        _speakingMessageId.value = null
        _playbackState.value = TtsPlaybackState(speechRate = quickSpeechRate)
        abandonAudioFocus()
    }

    companion object {
        private const val QUICK_PREFS_NAME = "asroda_tts_quick_prefs"
        private const val KEY_QUICK_RATE = "quick_rate"
        val QUICK_RATE_STEPS = listOf(0.85f, 1.0f, 1.15f, 1.3f)

        const val DEFAULT_MAX_CHUNK_CHARS = 350
        const val PREVIEW_MESSAGE_ID = "__tts_voice_preview__"
        const val DEFAULT_PREVIEW_SAMPLE_TR =
            "*Gece rüzgârı mor salkımların arasından usulca süzülür...* \"Beni burada beklediğini biliyordum! Hikâyemiz tam şimdi başlıyor.\""

        private val MULTILINE_ACTION_REGEX = Regex("\\*.*?\\*", RegexOption.DOT_MATCHES_ALL)
        private val MARKDOWN_SYMBOL_REGEX = Regex("[#`~_>]+")
        private val EMOJI_AND_SYMBOL_REGEX = Regex("[\\p{So}\\p{Cs}\\uFE0F\\u200D]+")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SENTENCE_BOUNDARY_REGEX = Regex("""(?<=[.!?…])\s+""")

        /**
         * Ranks Android device voices so Google's high-quality network/modern Turkish voices
         * (`QUALITY_VERY_HIGH`, `tr-tr-x-*-network`, `tr-tr-x-ama-local`) always beat legacy robotic voices.
         */
        fun computeEnhancedVoiceScore(
            name: String,
            quality: Int,
            isTurkish: Boolean,
            isNetwork: Boolean
        ): Int {
            val lower = name.lowercase(Locale.ROOT)
            var score = quality
            if (quality >= Voice.QUALITY_VERY_HIGH) score += 250
            if (isTurkish) {
                if (lower.contains("tr-tr-x-") && lower.contains("network")) score += 400
                if (lower.contains("tr-tr-x-ama-local") || lower.contains("tr-tr-x-efu")) score += 320
                if (lower.contains("tr-tr-x-")) score += 180
            } else {
                if (lower.contains("-network")) score += 160
            }
            if (isNetwork && quality >= Voice.QUALITY_HIGH) score += 100
            return score
        }

        /**
         * Strips technical tags via [EmochiRepository.cleanEmotionTags], handles `*action*` blocks
         * (including multi-line action blocks via DOT_MATCHES_ALL), and removes markdown/emojis.
         */
        fun prepareTtsText(rawText: String, readActions: Boolean = false): String {
            if (rawText.isBlank()) return ""
            var cleaned = EmochiRepository.cleanEmotionTags(rawText)
            cleaned = if (readActions) {
                cleaned.replace("*", "")
            } else {
                cleaned.replace(MULTILINE_ACTION_REGEX, " ")
            }
            cleaned = cleaned
                .replace(MARKDOWN_SYMBOL_REGEX, " ")
                .replace(EMOJI_AND_SYMBOL_REGEX, " ")
                .replace("“", "\"")
                .replace("”", "\"")
                .replace(WHITESPACE_REGEX, " ")
                .trim()

            if (cleaned.isBlank() && !readActions) {
                val fallback = EmochiRepository.cleanEmotionTags(rawText)
                    .replace("*", "")
                    .replace(MARKDOWN_SYMBOL_REGEX, " ")
                    .replace(EMOJI_AND_SYMBOL_REGEX, " ")
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                return fallback
            }
            return cleaned
        }

        /**
         * Splits cleaned narrative text at sentence boundaries into chunks of at most [maxChunkChars]
         * so Android TextToSpeech never clips long paragraphs.
         */
        fun splitForTts(cleanText: String, maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS): List<String> {
            val normalized = cleanText.trim()
            if (normalized.isEmpty()) return emptyList()
            val limit = maxChunkChars.coerceAtLeast(40)
            val sentences = normalized.split(SENTENCE_BOUNDARY_REGEX).filter { it.isNotBlank() }
            val chunks = mutableListOf<String>()
            val current = StringBuilder()

            fun flushCurrent() {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
            }

            for (sentence in sentences) {
                val trimmed = sentence.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.length > limit) {
                    flushCurrent()
                    var remaining = trimmed
                    while (remaining.length > limit) {
                        var cut = remaining.lastIndexOf(' ', limit)
                        if (cut <= limit / 3) cut = limit
                        chunks.add(remaining.substring(0, cut).trim())
                        remaining = remaining.substring(cut).trimStart()
                    }
                    if (remaining.isNotEmpty()) {
                        current.append(remaining)
                    }
                } else {
                    if (current.isNotEmpty() && current.length + 1 + trimmed.length > limit) {
                        flushCurrent()
                    }
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(trimmed)
                }
            }
            flushCurrent()
            return chunks
        }
    }
}
