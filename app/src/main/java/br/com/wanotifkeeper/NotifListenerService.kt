package br.com.wanotifkeeper

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class NotifListenerService : NotificationListenerService() {

    // Sem o handler, uma exceção não tratada num filho de `launch` sobe para o handler de
    // thread padrão e derruba o app — SupervisorJob protege os irmãos, não o processo.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
    )

    companion object {
        private const val TAG = "WAK-ReplyAction"
        /** Dados de diagnóstico de reposts, sempre com identificadores e conteúdo em hash. */
        private const val TAG_NOTIFICATION_TRACE = "WAK-NotifTrace"
        private const val TAG_AUDIO_CAPTURE = "WAK-AudioCapture"
        private const val TAG_VOICE_GATE = "WAK-VoiceGate"
        private const val DEDUP_WINDOW_MS = 2000L

        /**
         * Quanto o repost que traz a imagem espera pelo rowId da primeira notificação.
         * O INSERT roda em coroutine, então a segunda notificação pode chegar antes de a
         * linha existir; sem espera, a imagem se perderia por uma corrida de milissegundos.
         */
        private const val REPOST_ROWID_WAIT_MS = 5000L

        /** Menor SDK em que SpeechRecognizer.createOnDeviceSpeechRecognizer existe. */
        private const val MIN_SDK_VOICE_COMMANDS = Build.VERSION_CODES.S // 31
        private const val VOICE_GATE_CHECK_MS = 7000L
        private const val VOICE_CHANNEL_ID = "voice_commands"
        private const val NOTIF_ID_VOICE_LISTENING = 42
        private const val AUDIO_CHANNEL_ID = "audio_playback"

        /** Distância máxima entre o horário da mensagem do MessagingStyle e o postTime. */
        private const val MESSAGE_TS_TOLERANCE_MS = 60_000L
    }

    private val watchedPackages = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b"
    )

    @Volatile private var lastPurge = 0L

    private val motion by lazy { MotionDetector(applicationContext) }
    private val callDetector by lazy {
        CallDetector(applicationContext) {
            flushPendingAfterCall()
            updateListeningState()
        }
    }
    // TTS e player agora são fachadas para o mesmo AudioArbiter; continuam lazy para manter
    // compatibilidade com os chamadores existentes sem manter objetos locais desnecessários.
    private var speaker: Speaker? = null
    private var audioPlayer: AudioPlayer? = null
    private var beeper: Beeper? = null
    private var audioForeground = false
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var voiceListening = false
    @Volatile private var directCommandArmedFor = 0L

    private val voicePrefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key == Prefs.KEY_VOICE_COMMANDS_ENABLED ||
                key == Prefs.KEY_DIRECT_COMMAND_UNTIL ||
                key == Prefs.KEY_BANK_MODE_ENABLED
            ) {
                android.util.Log.d(TAG_VOICE_GATE, "$key mudou — reavaliando na hora")
                scope.launch {
                    if (Prefs.isBankModeEnabled(applicationContext)) enterBankModePause()
                    else exitBankModePause()
                }
            }
        }

    private val voiceEngine: VoiceCommandEngine by lazy {
        VoiceCommandEngine(
            context = applicationContext,
            scope = scope,
            dao = NotifDatabase.get(applicationContext).dao(),
            say = { text -> sayPrompt(text) },
            announce = { sender, text -> speak(sender, text) },
            // Speaker delega ao arbiter global, portanto isto também enxerga áudio de arquivo.
            isSpeakerBusy = { speaker?.isBusy() ?: AudioArbiter.get(applicationContext).isBusy() },
            defaultAccountPkg = { Prefs.voiceDefaultAccountPkg(applicationContext) },
            onSpeechPackMissing = {
                Prefs.setSpeechPackMissing(applicationContext, true)
                android.util.Log.d(TAG_VOICE_GATE, "pacote de voz pt-BR indisponível — comandos desligados nesta sessão")
            },
            onRecognitionWorking = {
                if (Prefs.isSpeechPackMissing(applicationContext)) {
                    Prefs.setSpeechPackMissing(applicationContext, false)
                }
            },
            onDirectSessionEnded = {
                directCommandArmedFor = 0L
                Prefs.setDirectCommandUntil(applicationContext, 0L)
                scope.launch {
                    updateListeningState()
                    if (voiceListening) voiceEngine.resumeAfterDirect()
                }
            }
        )
    }

    private val pendingDuringCall = mutableListOf<PendingPlayback>()

    private sealed class PendingPlayback {
        data class Text(val sender: String, val text: String) : PendingPlayback()
        data class Prompt(val text: String) : PendingPlayback()
        data class Audio(val path: String) : PendingPlayback()
    }

    private val repostGuard = RepostGuard()
    private val announcementGuard = AnnouncementGuard()
    private val compactAnnouncementTracker = CompactAnnouncementTracker()

    private suspend fun imagePathFromNotification(
        picture: Bitmap?,
        messageImage: NotificationMedia?,
        postTime: Long
    ): String? {
        picture?.let { bmp -> savePicture(bmp, postTime)?.let { return it } }
        if (messageImage != null) {
            return MediaVault.captureImageUri(
                applicationContext,
                messageImage.uri,
                messageImage.mimeType,
                postTime
            )
        }
        return null
    }

    private suspend fun videoPathFromNotification(
        messageVideo: NotificationMedia?,
        postTime: Long
    ): String? = messageVideo?.let {
        MediaVault.captureVideoUri(applicationContext, it.uri, it.mimeType, postTime)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        AudioArbiter.get(applicationContext).setPlaybackStateListener { active ->
            mainHandler.post { updateAudioPlaybackForeground(active) }
        }
        Prefs.registerChangeListener(applicationContext, voicePrefsListener)
        if (Prefs.isBankModeEnabled(applicationContext)) {
            enterBankModePause()
        } else {
            motion.start()
            callDetector.start(scope)
            scope.launch {
                repairMissingVideos()
                runPurge()
            }
        }
        scope.launch { runVoiceGateLoop() }
    }

    override fun onListenerDisconnected() {
        AudioArbiter.get(applicationContext).setPlaybackStateListener(null)
        Prefs.unregisterChangeListener(applicationContext, voicePrefsListener)
        motion.stop()
        callDetector.stop()
        stopVoiceListening()
        speaker?.shutdown()
        speaker = null
        audioPlayer?.shutdown()
        audioPlayer = null
        beeper?.shutdown()
        beeper = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        AudioArbiter.get(applicationContext).setPlaybackStateListener(null)
        Prefs.unregisterChangeListener(applicationContext, voicePrefsListener)
        motion.stop()
        callDetector.stop()
        stopVoiceListening()
        speaker?.shutdown()
        speaker = null
        audioPlayer?.shutdown()
        audioPlayer = null
        beeper?.shutdown()
        beeper = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (Prefs.isBankModeEnabled(applicationContext)) return
        if (sbn.packageName !in watchedPackages) return

        if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = sbn.notification.extras ?: return
        val rawTitle = extras.getString(Notification.EXTRA_TITLE) ?: return
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: return

        val conversationTitle = extras
            .getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val title = ConversationIdentity.canonicalSender(
            conversationTitle ?: rawTitle,
            sbn.packageName
        )
        val conversationKey = ConversationIdentity.stableKey(sbn, title)

        if (NoiseFilter.isNoise(title, text)) return

        cacheReplyAction(sbn, title)

        val picture = runCatching {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_PICTURE) as? Bitmap
        }.getOrNull()

        val messageMedia = extractMessagingStyleMedia(sbn.notification, sbn.postTime)
        val messageImage = messageMedia?.takeIf { it.mimeType?.startsWith("image/", ignoreCase = true) == true }
        val messageVideo = messageMedia?.takeIf { it.mimeType?.startsWith("video/", ignoreCase = true) == true }
        val isGroup = extras.getBoolean("android.isGroupConversation", false)
        val isImage = picture != null || messageImage != null ||
            MediaVault.looksLikeImageMessage(text, isGroup)
        val isVideo = messageVideo != null || MediaHints.looksLikeVideoMessage(text, isGroup)
        val isVoice = MediaVault.looksLikeVoiceMessage(text)
        val messageTimestamp = lastMessageTimestamp(sbn.notification)
        val transientNotificationKey = transientProgressNotificationKey(sbn, messageTimestamp)

        val decision = repostGuard.classify(
            packageName = sbn.packageName,
            sender = title,
            text = text.trim(),
            messageTime = messageTimestamp,
            hasImageContent = picture != null || messageImage != null,
            hasVideoContent = messageVideo != null,
            now = System.currentTimeMillis(),
            transientNotificationKey = transientNotificationKey
        )
        traceNotificationRepost(
            sbn = sbn,
            sender = title,
            text = text.trim(),
            messageTimestamp = messageTimestamp,
            messageMedia = messageMedia,
            decision = decision
        )
        val record = when (decision) {
            is RepostGuard.Decision.Drop -> return
            is RepostGuard.Decision.AttachImage -> {
                scope.launch {
                    val rowId = withTimeoutOrNull(REPOST_ROWID_WAIT_MS) {
                        decision.record.rowId.await()
                    } ?: return@launch
                    val path = imagePathFromNotification(picture, messageImage, sbn.postTime)
                    val videoPath = videoPathFromNotification(messageVideo, sbn.postTime)
                    if (path != null) {
                        NotifDatabase.get(applicationContext).dao().setImagePath(rowId, path)
                    } else if (videoPath != null) {
                        NotifDatabase.get(applicationContext).dao().setVideoPath(rowId, videoPath)
                    } else if (messageVideo != null) {
                        captureVideo(rowId, sbn.packageName, sbn.postTime)
                    } else {
                        captureImage(rowId, sbn.packageName, sbn.postTime)
                    }
                }
                return
            }
            is RepostGuard.Decision.New -> decision.record
        }

        // O modo manual permite explicitamente a leitura automática mesmo parado; a preferência
        // por conta continua sendo respeitada. O botão PLAY individual não passa por esta regra.
        val playbackAllowed = TtsLocationPolicy.playbackAllowed(
            applicationContext,
            motion = motion.isInMotion(),
            manual = ManualReadMode.isEnabled()
        )
        if (!isVoice && Prefs.isTtsEnabled(applicationContext, sbn.packageName) && playbackAllowed) {
            val announce = announcementGuard.shouldAnnounce(
                packageName = sbn.packageName,
                sender = title,
                text = text.trim(),
                now = System.currentTimeMillis(),
                messageTimestamp = messageTimestamp
            )
            if (announce) {
                val mode = Prefs.ttsMessageMode(applicationContext, sbn.packageName, title)
                when (mode) {
                    Prefs.TtsMessageMode.FULL -> {
                        if (callDetector.isInCall()) {
                            synchronized(pendingDuringCall) {
                                pendingDuringCall.add(PendingPlayback.Text(title, text.trim()))
                            }
                            beeper().beep()
                        } else {
                            speak(title, text.trim())
                        }
                    }
                    Prefs.TtsMessageMode.NOTICE -> {
                        val phrase = compactAnnouncementTracker.phrase(
                            packageName = sbn.packageName,
                            sender = title,
                            now = System.currentTimeMillis()
                        )
                        if (callDetector.isInCall()) {
                            synchronized(pendingDuringCall) {
                                pendingDuringCall.add(PendingPlayback.Prompt(phrase))
                            }
                            beeper().beep()
                        } else {
                            sayPrompt(phrase)
                        }
                    }
                }
            }
        }

        scope.launch {
            val imagePath = imagePathFromNotification(picture, messageImage, sbn.postTime)
            val videoPath = videoPathFromNotification(messageVideo, sbn.postTime)

            val db = NotifDatabase.get(applicationContext)
            val rowId = db.dao().insert(
                NotifEntity(
                    sender = title,
                    text = text.trim(),
                    timestamp = sbn.postTime,
                    packageName = sbn.packageName,
                    imagePath = imagePath,
                    videoPath = videoPath,
                    conversationKey = conversationKey
                )
            )

            val candidatePhones = if (isGroup) {
                emptyList()
            } else {
                runCatching {
                    ContactPhone.candidatesForDisplayName(applicationContext, title)
                }.getOrDefault(emptyList())
            }
            runCatching {
                val bindings = db.conversationBindings()
                val existing = bindings.get(sbn.packageName, conversationKey)
                bindings.upsert(
                    ConversationBindingEntity(
                        packageName = sbn.packageName,
                        conversationKey = conversationKey,
                        sender = title,
                        isGroup = isGroup,
                        candidatePhones = candidatePhones.joinToString(","),
                        resolvedPhone = existing?.resolvedPhone,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }

            // Se o usuário já associou este contato do telefone a uma entidade,
            // conecta automaticamente a primeira conversa recebida desse contato.
            runCatching {
                MemoryRepository(applicationContext)
                    .maybeLinkIncomingConversation(sbn.packageName, title)
            }

            val shouldDriveBackup = runCatching {
                DriveBackupPolicy.effectiveEnabled(applicationContext, sbn.packageName, title)
            }.getOrDefault(false)

            record.rowId.complete(rowId)

            val imageJob = if (imagePath == null && isImage) {
                scope.launch { captureImage(rowId, sbn.packageName, sbn.postTime) }
            } else null
            val videoJob = if (videoPath == null && isVideo) {
                scope.launch { captureVideo(rowId, sbn.packageName, sbn.postTime) }
            } else null

            runCatching { ScheduledMessageTrigger.onIncoming(applicationContext, sbn, title) }

            if (isVoice &&
                (Prefs.isAudioCaptureEnabled(applicationContext, sbn.packageName) || shouldDriveBackup) &&
                !Prefs.isAudioBlocked(applicationContext, title)
            ) {
                captureAudio(rowId, sbn.packageName, title, sbn.postTime)
            }
            imageJob?.join()
            videoJob?.join()
            if (shouldDriveBackup) {
                runCatching { DriveBackupStore.backupMessage(applicationContext, rowId) }
            }
            runPurge()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName in watchedPackages) {
            repostGuard.forgetTransientNotification(sbn.packageName, sbn.key)
            ReplyActionRegistry.forget(sbn.key)
        }
    }

    private fun cacheReplyAction(sbn: StatusBarNotification, sender: String) {
        val resultKey = ReplyActionRegistry.remember(
            packageName = sbn.packageName,
            sender = sender,
            notificationKey = sbn.key,
            actions = sbn.notification.actions
        ) ?: return
        android.util.Log.d(TAG, "Reply action cached for ${sbn.packageName}|$sender (key=$resultKey)")
    }

    /**
     * Evidência sanitizada para comparar reposts reais no aparelho. Nunca escrever conteúdo,
     * nomes, URIs ou [StatusBarNotification.key] em claro: estes campos podem conter dados
     * privados. Os hashes curtos permitem correlacionar as atualizações no mesmo logcat.
     */
    private fun traceNotificationRepost(
        sbn: StatusBarNotification,
        sender: String,
        text: String,
        messageTimestamp: Long?,
        messageMedia: NotificationMedia?,
        decision: RepostGuard.Decision
    ) {
        val notification = sbn.notification
        val messageCount = runCatching {
            @Suppress("DEPRECATION")
            notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.size ?: 0
        }.getOrDefault(-1)
        val decisionName = when (decision) {
            is RepostGuard.Decision.New -> "new"
            is RepostGuard.Decision.Drop -> "drop"
            is RepostGuard.Decision.AttachImage -> "attach_media"
        }
        android.util.Log.i(
            TAG_NOTIFICATION_TRACE,
            "event=posted pkg=${sbn.packageName}" +
                " sbn=${traceHash(sbn.key)} id=${sbn.id} channel=${notification.channelId ?: "none"}" +
                " group=${traceHash(sbn.groupKey ?: "")}" +
                " post=${sbn.postTime} sender=${traceHash(sender)} text=${traceHash(text)}" +
                " messages=$messageCount lastMessageTs=${messageTimestamp ?: 0L}" +
                " mediaMime=${messageMedia?.mimeType ?: "none"}" +
                " mediaUri=${messageMedia?.uri?.toString()?.let(::traceHash) ?: "none"}" +
                " decision=$decisionName"
        )
    }

    private fun traceHash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        .take(12)

    /**
     * Progresso de envio não representa uma mensagem da conversa: no A15, o WhatsApp atualiza
     * a mesma notificação `sending_media` com rótulos localizados diferentes e sem
     * MessagingStyle. Só esse formato pode usar [StatusBarNotification.key] como identidade,
     * pois uma notificação de conversa reutiliza a chave para várias mensagens legítimas.
     */
    private fun transientProgressNotificationKey(
        sbn: StatusBarNotification,
        messageTimestamp: Long?
    ): String? {
        if (messageTimestamp != null) return null
        if (sbn.notification.category != Notification.CATEGORY_PROGRESS) return null
        return sbn.key.takeIf { it.isNotBlank() }
    }

    private fun lastMessageTimestamp(notification: Notification): Long? = runCatching {
        @Suppress("DEPRECATION")
        val bundles = notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            ?: return null
        Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)
            .lastOrNull()?.timestamp?.takeIf { it > 0L }
    }.getOrNull()

    private fun extractMessagingStyleMedia(notification: Notification, postTime: Long): NotificationMedia? = runCatching {
        @Suppress("DEPRECATION")
        val bundles = notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val last = Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)
            .lastOrNull() ?: return null
        val uri = last.dataUri ?: return null
        val mimeType = last.dataMimeType ?: return null
        if (!mimeType.startsWith("image/", ignoreCase = true) &&
            !mimeType.startsWith("video/", ignoreCase = true)
        ) return null
        if (last.timestamp > 0L && kotlin.math.abs(postTime - last.timestamp) > MESSAGE_TS_TOLERANCE_MS) {
            return null
        }
        NotificationMedia(uri, mimeType)
    }.getOrNull()

    private suspend fun captureImage(rowId: Long, pkg: String, postTime: Long) {
        for (wait in MediaVault.IMAGE_RETRY_DELAYS_MS) {
            delay(wait)
            val path = MediaVault.captureLatestImage(applicationContext, pkg, postTime) ?: continue
            NotifDatabase.get(applicationContext).dao().setImagePath(rowId, path)
            return
        }
    }

    private suspend fun captureVideo(rowId: Long, pkg: String, postTime: Long) {
        for (wait in MediaVault.IMAGE_RETRY_DELAYS_MS) {
            delay(wait)
            val path = MediaVault.captureLatestVideo(applicationContext, pkg, postTime) ?: continue
            NotifDatabase.get(applicationContext).dao().setVideoPath(rowId, path)
            return
        }
    }

    /** Recupera vídeos recebidos antes de o suporte a vídeo estar instalado. */
    private suspend fun repairMissingVideos() {
        val dao = NotifDatabase.get(applicationContext).dao()
        dao.getAll()
            .asSequence()
            .filter { it.videoPath == null && MediaHints.looksLikeVideoMessage(it.text) }
            .forEach { item ->
                captureVideo(item.id, item.packageName, item.timestamp)
            }
    }

    private suspend fun captureAudio(
        rowId: Long,
        pkg: String,
        sender: String,
        postTime: Long
    ) {
        for (wait in longArrayOf(300, 1200, 3000, 6000)) {
            delay(wait)
            val path = MediaVault.captureLatest(applicationContext, pkg, postTime) ?: continue
            android.util.Log.i(
                TAG_AUDIO_CAPTURE,
                "associated rowId=$rowId sender=${sender.replace("\n", " ")} pkg=$pkg postTime=$postTime file=${File(path).name}"
            )
            NotifDatabase.get(applicationContext).dao().setAudioPath(rowId, path)

            if (AudioTranscriptionManager.shouldAutoTranscribe(
                    applicationContext,
                    pkg,
                    sender
                )
            ) {
                scope.launch {
                    AudioTranscriptionManager.transcribe(
                        context = applicationContext,
                        notificationId = rowId
                    )
                }
            }

            val audioPlaybackAllowed = TtsLocationPolicy.playbackAllowed(
                applicationContext,
                motion = motion.isInMotion(),
                manual = ManualReadMode.isEnabled()
            )
            if (Prefs.isAudioPlayInMotion(applicationContext) && audioPlaybackAllowed) {
                if (callDetector.isInCall()) {
                    synchronized(pendingDuringCall) { pendingDuringCall.add(PendingPlayback.Audio(path)) }
                    beeper().beep()
                } else {
                    player().play(path)
                }
            }
            return
        }
    }

    private fun player(): AudioPlayer =
        audioPlayer ?: AudioPlayer(applicationContext).also { audioPlayer = it }

    private fun speak(sender: String, text: String) {
        val s = speaker ?: Speaker(applicationContext).also { speaker = it }
        s.announce(sender, text)
    }

    private fun sayPrompt(text: String) {
        val s = speaker ?: Speaker(applicationContext).also { speaker = it }
        s.say(text)
    }

    private fun beeper(): Beeper =
        beeper ?: Beeper().also { beeper = it }

    private fun flushPendingAfterCall() {
        val items = synchronized(pendingDuringCall) {
            val copy = pendingDuringCall.toList()
            pendingDuringCall.clear()
            copy
        }
        items.forEach { item ->
            when (item) {
                is PendingPlayback.Text -> speak(item.sender, item.text)
                is PendingPlayback.Prompt -> sayPrompt(item.text)
                is PendingPlayback.Audio -> player().play(item.path)
            }
        }
    }

    private fun enterBankModePause() {
        motion.stop()
        callDetector.stop()
        stopVoiceListening()
        directCommandArmedFor = 0L
        Prefs.setDirectCommandUntil(applicationContext, 0L)
        Prefs.setManualListenUntil(applicationContext, 0L)
        Prefs.setManualDurationMinutes(applicationContext, 0)
        ManualReadMode.disable()
        AudioArbiter.get(applicationContext).pauseAll()
    }

    private fun exitBankModePause() {
        motion.start()
        callDetector.start(scope)
        updateListeningState()
    }

    private suspend fun runVoiceGateLoop() {
        while (scope.isActive) {
            updateListeningState()
            delay(VOICE_GATE_CHECK_MS)
        }
    }

    private fun updateListeningState() {
        if (Prefs.isBankModeEnabled(applicationContext)) {
            if (voiceListening) stopVoiceListening()
            return
        }

        val masterEnabled = Prefs.isVoiceCommandsEnabled(applicationContext)
        val sdkSupported = Build.VERSION.SDK_INT >= MIN_SDK_VOICE_COMMANDS
        val hasRecordAudioPermission = ContextCompat.checkSelfPermission(
            applicationContext, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val inCall = callDetector.isInCall()

        val gateOpen = masterEnabled && sdkSupported && hasRecordAudioPermission && !inCall && voiceGateOpen()

        val shouldListen = VoiceGateDecision.shouldListen(
            masterEnabled = masterEnabled,
            sdkSupported = sdkSupported,
            hasRecordAudioPermission = hasRecordAudioPermission,
            inCall = inCall,
            gateOpen = gateOpen
        )

        val startedNow = shouldListen && !voiceListening
        if (startedNow) startVoiceListening()
        else if (!shouldListen && voiceListening) stopVoiceListening()

        val directUntil = Prefs.directCommandUntil(applicationContext)
        if (voiceListening && directUntil > System.currentTimeMillis() && directUntil != directCommandArmedFor) {
            directCommandArmedFor = directUntil
            voiceEngine.armDirectCommand(restart = !startedNow)
            android.util.Log.d(TAG_VOICE_GATE, "comando direto armado pelo botão de microfone")
        }
    }

    private fun voiceGateOpen(): Boolean {
        val motionOpen = motion.isInMotion()
        val now = System.currentTimeMillis()
        var manualOpen = Prefs.manualListenUntil(applicationContext) > now

        if (manualOpen) {
            if (motionOpen) {
                Prefs.setManualTimerMotionSeen(applicationContext, true)
            } else if (Prefs.manualTimerMotionSeen(applicationContext)) {
                Prefs.setManualListenUntil(applicationContext, 0L)
                manualOpen = false
            }
        }
        val directOpen = Prefs.directCommandUntil(applicationContext) > now

        return motionOpen || manualOpen || directOpen
    }

    private fun startVoiceListening() {
        voiceListening = true
        startForeground(NOTIF_ID_VOICE_LISTENING, buildListeningNotification())
        voiceEngine.start()
        android.util.Log.d(TAG_VOICE_GATE, "ON (motion=${motion.isInMotion()}, manualUntil=${Prefs.manualListenUntil(applicationContext)})")
    }

    private fun stopVoiceListening() {
        if (!voiceListening) return
        voiceListening = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        voiceEngine.stop()
        if (AudioArbiter.get(applicationContext).isBusy()) {
            updateAudioPlaybackForeground(true)
        }
        android.util.Log.d(TAG_VOICE_GATE, "OFF")
    }

    private fun updateAudioPlaybackForeground(active: Boolean) {
        if (active) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(AUDIO_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        AUDIO_CHANNEL_ID,
                        "Leitura em voz alta",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { setSound(null, null) }
                )
            }
            val channelId = if (voiceListening) VOICE_CHANNEL_ID else AUDIO_CHANNEL_ID
            val title = if (voiceListening) {
                "WA Keeper ouvindo comandos e lendo mensagens"
            } else {
                "WA Keeper lendo mensagens"
            }
            val notification = NotificationCompat.Builder(applicationContext, channelId)
                .setSmallIcon(if (voiceListening) android.R.drawable.ic_btn_speak_now else R.drawable.ic_play)
                .setContentTitle(title)
                .setOngoing(true)
                .setSilent(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    if (voiceListening) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                startForeground(NOTIF_ID_VOICE_LISTENING, notification, type)
            } else {
                startForeground(NOTIF_ID_VOICE_LISTENING, notification)
            }
            audioForeground = true
        } else if (audioForeground) {
            if (voiceListening) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIF_ID_VOICE_LISTENING,
                        buildListeningNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(NOTIF_ID_VOICE_LISTENING, buildListeningNotification())
                }
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                audioForeground = false
            }
        }
    }

    private fun buildListeningNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(VOICE_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(VOICE_CHANNEL_ID, "Comandos de voz", NotificationManager.IMPORTANCE_LOW)
                    .apply { setSound(null, null) }
            )
        }
        return NotificationCompat.Builder(applicationContext, VOICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("WA Keeper ouvindo comandos de voz")
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun savePicture(bmp: Bitmap, postTime: Long): String? = runCatching {
        val file = File(Retention.imageDir(applicationContext), "img-$postTime-${bmp.hashCode()}.jpg")
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        file.absolutePath
    }.getOrNull()

    private suspend fun runPurge() {
        val now = System.currentTimeMillis()
        if (now - lastPurge < RetentionPolicy.HOUR_MS) return
        lastPurge = now
        runCatching { Retention.purge(applicationContext, now) }
    }

    private data class NotificationMedia(
        val uri: Uri,
        val mimeType: String?
    )
}
