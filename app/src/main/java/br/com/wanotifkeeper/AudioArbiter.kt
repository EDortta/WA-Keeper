package br.com.wanotifkeeper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.io.File

/** Autoridade única de saída de áudio do WA-Keeper. */
class AudioArbiter private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private sealed class Output {
        data class Speech(
            val parts: List<SpeechPart>,
            val manualKey: String? = null,
            var recoveryAttempts: Int = 0
        ) : Output()
        data class FileAudio(val path: String) : Output()
    }

    private data class SpeechPart(val text: String, val volume: Float)

    private val queue = ArrayDeque<Output>()
    private var current: Output? = null
    private var currentSpeechPart = 0
    private var currentToken = 0L

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechSpeaking = false
    private var player: MediaPlayer? = null
    private var playerPrepared = false
    private var playerIsSpeech = false
    private var pendingSpeechFile: File? = null

    private var microphoneActive = false
    private var focusHeld = false
    private var lastManualKey: String? = null
    private var lastManualTapAt = 0L
    private var playbackStateListener: ((Boolean) -> Unit)? = null

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(audioAttributes)
        .setWillPauseWhenDucked(true)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener({ change -> onAudioFocusChange(change) }, main)
        .build()

    fun announce(sender: String, text: String) {
        val spokenText = SpeechSanitizer.forAutomaticSpeech(text)
        val parts = mutableListOf<SpeechPart>()
        val prefix = "$sender diz:"
        var first = true
        for (segment in UrlHints.segments(spokenText)) {
            when (segment) {
                is UrlHints.Segment.Text -> {
                    val phrase = if (first) "$prefix ${segment.text}" else segment.text
                    if (phrase.isNotBlank()) parts += SpeechPart(phrase, NORMAL_VOLUME)
                }
                is UrlHints.Segment.Link -> parts += SpeechPart("(${segment.label})", LINK_VOLUME)
            }
            first = false
        }
        if (parts.isEmpty()) parts += SpeechPart(prefix, NORMAL_VOLUME)
        enqueue(Output.Speech(parts))
    }

    /**
     * Reprodução solicitada pelo usuário. Diferente da leitura automática, não entra atrás da
     * fila existente: o toque mais recente vence. Um duplo toque na mesma mensagem é ignorado.
     */
    fun speakText(text: String) {
        if (text.isBlank()) return
        val key = text.trim()
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val playingSame = (current as? Output.Speech)?.manualKey == key
            val duplicateTap = lastManualKey == key && now - lastManualTapAt < MANUAL_DEBOUNCE_MS
            if (playingSame || duplicateTap) {
                android.util.Log.d("WAK-Audio", "manual TTS ignored duplicate")
                return
            }

            lastManualKey = key
            lastManualTapAt = now
            android.util.Log.i("WAK-Audio", "manual TTS requested chars=${text.length}")
            replaceWithManualSpeechLocked(Output.Speech(listOf(SpeechPart(text, NORMAL_VOLUME)), key))
        }
    }

    /** Aviso/pergunta do motor de voz: mantém semântica FIFO. */
    fun say(text: String) {
        if (text.isBlank()) return
        enqueue(Output.Speech(listOf(SpeechPart(text, NORMAL_VOLUME))))
    }

    fun play(path: String) {
        if (path.isBlank()) return
        enqueue(Output.FileAudio(path))
    }

    fun pauseFile(): Boolean = synchronized(lock) {
        if (current !is Output.FileAudio || player == null) return@synchronized false
        runCatching { player?.pause() }.isSuccess
    }

    fun resumeFile(): Boolean = synchronized(lock) {
        if (current !is Output.FileAudio || player == null || !playerPrepared) {
            return@synchronized false
        }
        if (!requestFocusLocked()) return@synchronized false
        runCatching { player?.start() }.isSuccess
    }

    fun stopFile(): Boolean = synchronized(lock) {
        if (current !is Output.FileAudio) return@synchronized false
        releasePlayerLocked()
        current = null
        currentSpeechPart = 0
        currentToken++
        abandonFocusLocked()
        notifyPlaybackStateLocked()
        true
    }

    fun seekFileBy(deltaMs: Int): Boolean = synchronized(lock) {
        if (current !is Output.FileAudio || player == null || !playerPrepared) {
            return@synchronized false
        }
        runCatching {
            val target = (player!!.currentPosition + deltaMs)
                .coerceIn(0, player!!.duration)
            player!!.seekTo(target)
        }.isSuccess
    }

    fun isBusy(): Boolean = synchronized(lock) { current != null || queue.isNotEmpty() }

    /** Informa ao serviço de notificações quando existe áudio que precisa de foreground. */
    fun setPlaybackStateListener(listener: ((Boolean) -> Unit)?) {
        synchronized(lock) {
            playbackStateListener = listener
            listener?.invoke(current != null || queue.isNotEmpty())
        }
    }

    fun pauseAll() {
        synchronized(lock) {
            queue.clear()
            currentToken++
            speechSpeaking = false
            runCatching { tts?.stop() }
            releasePlayerLocked()
            current = null
            currentSpeechPart = 0
            microphoneActive = false
            abandonFocusLocked()
            notifyPlaybackStateLocked()
        }
    }

    /**
     * Recreates the TTS binder after Android tears down and rebinds the accessibility service.
     * Some device security layers leave the process alive but invalidate the TTS engine during
     * that transition. File playback is intentionally left untouched.
     */
    fun resetTextToSpeech() {
        synchronized(lock) {
            val speech = current as? Output.Speech
            if (speech != null) {
                currentToken++
                speechSpeaking = false
                queue.addFirst(speech)
                current = null
                currentSpeechPart = 0
            }

            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady = false
            android.util.Log.i("WAK-Audio", "TTS reset after accessibility lifecycle transition")

            if (!microphoneActive) resumeLocked()
        }
    }

    fun isAudiblyBusy(): Boolean = synchronized(lock) { !microphoneActive && current != null }

    fun setMicrophoneActive(active: Boolean) {
        synchronized(lock) {
            if (microphoneActive == active) return
            microphoneActive = active
            if (active) {
                when (val now = current) {
                    is Output.Speech -> {
                        currentToken++
                        speechSpeaking = false
                        runCatching { tts?.stop() }
                        queue.addFirst(now)
                        current = null
                        currentSpeechPart = 0
                    }
                    is Output.FileAudio -> runCatching { player?.pause() }
                    null -> Unit
                }
                abandonFocusLocked()
            } else {
                main.postDelayed({
                    synchronized(lock) {
                        if (!microphoneActive) resumeLocked()
                    }
                }, RESUME_AFTER_MIC_MS)
            }
        }
    }

    private fun enqueue(output: Output) {
        synchronized(lock) {
            queue.addLast(output)
            resumeLocked()
            notifyPlaybackStateLocked()
        }
    }

    private fun replaceWithManualSpeechLocked(speech: Output.Speech) {
        queue.clear()
        currentToken++
        speechSpeaking = false
        speech.recoveryAttempts = 0
        runCatching { tts?.stop() }
        releasePlayerLocked()
        current = null
        currentSpeechPart = 0
        queue.addFirst(speech)
        resumeLocked()
        notifyPlaybackStateLocked()
    }

    private fun resumeLocked() {
        if (microphoneActive) return

        when (val now = current) {
            is Output.FileAudio -> {
                if (!requestFocusLocked()) return
                if (playerPrepared) runCatching { player?.start() }
                return
            }
            is Output.Speech -> {
                if (!requestFocusLocked() || speechSpeaking) return
                if (playerIsSpeech) {
                    if (playerPrepared) runCatching { player?.start() }
                    return
                }
                startSpeechPartLocked(now)
                return
            }
            null -> Unit
        }

        val next = queue.removeFirstOrNull()
        if (next == null) {
            abandonFocusLocked()
            notifyPlaybackStateLocked()
            return
        }
        if (!requestFocusLocked()) {
            queue.addFirst(next)
            main.postDelayed({ synchronized(lock) { resumeLocked() } }, FOCUS_RETRY_MS)
            return
        }

        current = next
        currentSpeechPart = 0
        speechSpeaking = false
        currentToken++
        when (next) {
            is Output.Speech -> startSpeechPartLocked(next)
            is Output.FileAudio -> startFileLocked(next)
        }
        notifyPlaybackStateLocked()
    }

    private fun ensureTtsLocked() {
        if (tts != null) return
        val configuredEngine = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.TTS_DEFAULT_SYNTH
        )?.trim()?.takeIf { it.isNotEmpty() }
        val engine = if (configuredEngine != null) {
            TextToSpeech(appContext, { status ->
                onTtsInitialized(status, configuredEngine)
            }, configuredEngine)
        } else {
            TextToSpeech(appContext) { status ->
                onTtsInitialized(status, null)
            }
        }
        tts = engine
    }

    private fun onTtsInitialized(status: Int, engineName: String?) {
            main.post {
                synchronized(lock) {
                    if (status != TextToSpeech.SUCCESS) {
                        android.util.Log.e(
                            "WAK-Audio",
                            "TTS init failed status=$status engine=${engineName ?: "default"}"
                        )
                        recoverSpeechLocked("init status=$status")
                        return@synchronized
                    }

                    val active = tts ?: return@synchronized
                    runCatching {
                        active.language = Locale.forLanguageTag("pt-BR")
                        active.setAudioAttributes(audioAttributes)
                        active.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                synchronized(lock) {
                                    (current as? Output.Speech)?.recoveryAttempts = 0
                                }
                            }

                            override fun onDone(utteranceId: String?) = onTtsPartFinished(utteranceId)

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                synchronized(lock) {
                                    val expected = current is Output.Speech &&
                                        utteranceId == "$currentToken:$currentSpeechPart"
                                    if (expected) recoverSpeechLocked("utterance error")
                                }
                            }
                        })
                    }.onFailure {
                        android.util.Log.e(
                            "WAK-Audio",
                            "TTS configuration failed engine=${engineName ?: "default"}",
                            it
                        )
                        recoverSpeechLocked("configuration failure")
                        return@synchronized
                    }
                    ttsReady = true
                    android.util.Log.i(
                        "WAK-Audio",
                        "TTS ready engine=${engineName ?: "default"}"
                    )
                    resumeLocked()
                }
            }
    }

    private fun startSpeechPartLocked(speech: Output.Speech) {
        ensureTtsLocked()
        if (!ttsReady || microphoneActive || speechSpeaking) return
        if (current !== speech) return

        if (currentSpeechPart >= speech.parts.size) {
            finishCurrentLocked()
            return
        }

        val part = speech.parts[currentSpeechPart]
        val id = "$currentToken:$currentSpeechPart"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, part.volume)
        }
        speechSpeaking = true
        val outputFile = File(appContext.cacheDir, "wak-tts-${currentToken}-${currentSpeechPart}.wav")
        outputFile.delete()
        pendingSpeechFile = outputFile
        val result = runCatching {
            tts?.synthesizeToFile(part.text, params, outputFile, id)
        }.getOrNull()
        android.util.Log.d("WAK-Audio", "TTS synthesize result=${result ?: "null"} part=${currentSpeechPart + 1}/${speech.parts.size}")
        if (result != TextToSpeech.SUCCESS) {
            speechSpeaking = false
            recoverSpeechLocked("speak result=${result ?: "null"}")
        }
    }

    private fun onTtsPartFinished(utteranceId: String?) {
        synchronized(lock) {
            val speech = current as? Output.Speech ?: return
            val expected = "$currentToken:$currentSpeechPart"
            if (utteranceId != expected) return
            val file = pendingSpeechFile ?: return recoverSpeechLocked("missing synthesized file")
            pendingSpeechFile = null
            startSpeechPlayerLocked(speech, file)
        }
    }

    private fun startSpeechPlayerLocked(speech: Output.Speech, file: File) {
        releasePlayerLocked()
        playerIsSpeech = true
        playerPrepared = false
        val mp = MediaPlayer()
        player = mp
        mp.setAudioAttributes(audioAttributes)
        mp.setOnCompletionListener {
            synchronized(lock) {
                if (player !== it || current !== speech) return@synchronized
                file.delete()
                releasePlayerLocked()
                playerIsSpeech = false
                speechSpeaking = false
                currentSpeechPart++
                if (currentSpeechPart < speech.parts.size) startSpeechPartLocked(speech)
                else finishCurrentLocked()
            }
        }
        mp.setOnErrorListener { mediaPlayer, _, _ ->
            synchronized(lock) {
                if (player === mediaPlayer) {
                    file.delete()
                    recoverSpeechLocked("synthesized playback error")
                }
            }
            true
        }
        mp.setOnPreparedListener {
            synchronized(lock) {
                if (player !== it || current !== speech) return@synchronized
                playerPrepared = true
                if (!microphoneActive && focusHeld) runCatching { it.start() }
            }
        }
        runCatching {
            mp.setDataSource(file.absolutePath)
            mp.prepareAsync()
        }.onFailure {
            file.delete()
            recoverSpeechLocked("synthesized file setup failure")
        }
    }

    private fun recoverSpeechLocked(reason: String) {
        speechSpeaking = false
        val speech = current as? Output.Speech
        if (speech == null) {
            resetTtsLocked(requeueCurrent = false)
            return
        }

        if (speech.recoveryAttempts >= MAX_TTS_RECOVERY_ATTEMPTS) {
            android.util.Log.e("WAK-Audio", "TTS giving up after ${speech.recoveryAttempts} retries: $reason")
            resetTtsLocked(requeueCurrent = false)
            finishCurrentLocked()
            return
        }

        speech.recoveryAttempts++
        android.util.Log.w(
            "WAK-Audio",
            "TTS recovery ${speech.recoveryAttempts}/$MAX_TTS_RECOVERY_ATTEMPTS: $reason"
        )
        resetTtsLocked(requeueCurrent = true)
        main.postDelayed({ synchronized(lock) { if (!microphoneActive) resumeLocked() } }, TTS_RETRY_DELAY_MS)
    }

    private fun resetTtsLocked(requeueCurrent: Boolean) {
        if (requeueCurrent) {
            val speech = current as? Output.Speech
            if (speech != null) {
                currentToken++
                speechSpeaking = false
                queue.addFirst(speech)
                current = null
                currentSpeechPart = 0
            }
        }
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    private fun startFileLocked(file: Output.FileAudio) {
        releasePlayerLocked()
        playerPrepared = false
        val mp = MediaPlayer()
        player = mp
        mp.setAudioAttributes(audioAttributes)
        mp.setOnCompletionListener {
            synchronized(lock) {
                if (player === it) finishCurrentLocked()
            }
        }
        mp.setOnErrorListener { mediaPlayer, _, _ ->
            synchronized(lock) {
                if (player === mediaPlayer) finishCurrentLocked()
            }
            true
        }
        mp.setOnPreparedListener {
            synchronized(lock) {
                if (player !== it || current !== file) return@synchronized
                playerPrepared = true
                if (!microphoneActive && focusHeld) runCatching { it.start() }
            }
        }
        runCatching {
            mp.setDataSource(file.path)
            mp.prepareAsync()
        }.onFailure {
            finishCurrentLocked()
        }
    }

    private fun finishCurrentLocked() {
        releasePlayerLocked()
        current = null
        currentSpeechPart = 0
        speechSpeaking = false
        currentToken++
        resumeLocked()
        notifyPlaybackStateLocked()
    }

    private fun releasePlayerLocked() {
        runCatching { player?.release() }
        player = null
        playerPrepared = false
        playerIsSpeech = false
    }

    private fun notifyPlaybackStateLocked() {
        playbackStateListener?.invoke(current != null || queue.isNotEmpty())
    }

    private fun requestFocusLocked(): Boolean {
        if (focusHeld) return true
        focusHeld = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return focusHeld
    }

    private fun abandonFocusLocked() {
        if (!focusHeld) return
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
        focusHeld = false
    }

    private fun onAudioFocusChange(change: Int) {
        synchronized(lock) {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusHeld = true
                    if (!microphoneActive) {
                        resumeLocked()
                    }
                    Unit
                }
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focusHeld = false
                    when (val now = current) {
                        is Output.Speech -> {
                            currentToken++
                            speechSpeaking = false
                            runCatching { tts?.stop() }
                            queue.addFirst(now)
                            current = null
                            currentSpeechPart = 0
                        }
                        is Output.FileAudio -> runCatching { player?.pause() }
                        null -> Unit
                    }
                }
                else -> Unit
            }
        }
    }

    companion object {
        private const val NORMAL_VOLUME = 1f
        private const val LINK_VOLUME = 0.5f
        private const val RESUME_AFTER_MIC_MS = 2_000L
        private const val FOCUS_RETRY_MS = 1_000L
        private const val TTS_RETRY_DELAY_MS = 500L
        private const val MAX_TTS_RECOVERY_ATTEMPTS = 3
        private const val MANUAL_DEBOUNCE_MS = 750L

        @Volatile private var instance: AudioArbiter? = null

        fun get(context: Context): AudioArbiter =
            instance ?: synchronized(this) {
                instance ?: AudioArbiter(context.applicationContext).also { instance = it }
            }
    }
}

object ManualReadMode {
    @Volatile private var value = false

    fun isEnabled(): Boolean = value

    @Synchronized
    fun toggle(): Boolean {
        value = !value
        return value
    }

    @Synchronized
    fun disable() {
        value = false
    }
}
