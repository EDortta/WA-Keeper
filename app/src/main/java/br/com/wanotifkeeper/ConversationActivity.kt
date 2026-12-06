package br.com.wanotifkeeper

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import com.google.android.material.button.MaterialButton
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import br.com.wanotifkeeper.databinding.ActivityConversationBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ConversationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConversationBinding
    private val audio by lazy { AudioArbiter.get(applicationContext) }
    private val conversationNaming: ConversationNaming = ConversationIdentity
    private val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityConversationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val sender = intent.getStringExtra(EXTRA_SENDER)?.takeIf { it.isNotBlank() }
        val pkg = intent.getStringExtra(EXTRA_PACKAGE)?.takeIf { it.isNotBlank() }
        val conversationKey = intent.getStringExtra(EXTRA_CONVERSATION_KEY)?.takeIf { it.isNotBlank() }
        if (sender == null || pkg == null) {
            finish()
            return
        }

        binding.toolbar.title = sender
        binding.toolbar.subtitle = if (pkg == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.swAutoTranscribe.isChecked =
            Prefs.isAutoTranscribeConversation(this, pkg, sender)
        binding.swAutoTranscribe.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoTranscribeConversation(this, pkg, sender, checked)
        }

        refreshDriveBackupButton(pkg, sender)
        binding.btnDriveBackup.setOnClickListener {
            if (DriveBackupPolicy.rootUri(this) == null) {
                Toast.makeText(this, "Escolha primeiro a pasta do Google Drive.", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, DriveBackupSettingsActivity::class.java))
            } else {
                val next = DriveBackupPolicy.next(DriveBackupPolicy.conversationMode(this, pkg, sender))
                DriveBackupPolicy.setConversationMode(this, pkg, sender, next)
                refreshDriveBackupButton(pkg, sender)
                if (next == DriveBackupMode.ENABLED) {
                    lifecycleScope.launch {
                        DriveBackupStore.backupConversation(this@ConversationActivity, pkg, sender)
                    }
                }
            }
        }

        binding.btnSchedule.setOnClickListener {
            startActivity(
                ScheduledMessagesActivity.intent(
                    ctx = this,
                    packageName = pkg,
                    sender = sender,
                    conversationKey = conversationKey
                )
            )
        }
        binding.btnRetention.setOnClickListener {
            startActivity(
                Intent(this, RetentionActivity::class.java)
                    .putExtra(RetentionActivity.EXTRA_SENDER, sender)
            )
        }

        refreshTtsModeButton(pkg, sender)
        binding.btnTtsMode.setOnClickListener {
            toggleTtsMode(pkg, sender)
        }

        val adapter = ConversationMessageAdapter(
            fmt = fmt,
            onOpen = { item ->
                startActivity(
                    Intent(this, DetailActivity::class.java)
                        .putExtra(DetailActivity.EXTRA_ID, item.id)
                )
            },
            onSpeak = { item -> audio.speakText(item.text) },
            onPlayAudio = { item -> item.audioPath?.let(audio::play) },
            onPauseAudio = { audio.pauseFile() },
            onStopAudio = { audio.stopFile() },
            onSeekAudio = { delta -> audio.seekFileBy(delta) },
            onTranscribe = { item ->
                lifecycleScope.launch {
                    val result = AudioTranscriptionManager.transcribe(
                        context = applicationContext,
                        notificationId = item.id,
                        force = true,
                        method = TranscriptionMethod.BASE_INT8
                    )
                    val message = if (result.isSuccess) {
                        "Transcrição concluída."
                    } else {
                        "Falha na transcrição."
                    }
                    Toast.makeText(this@ConversationActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
        )

        binding.recycler.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        binding.recycler.adapter = adapter
        binding.recycler.itemAnimator = null

        lifecycleScope.launch {
            NotifDatabase.get(this@ConversationActivity)
                .dao()
                .allFlow()
                .collectLatest { allMessages ->
                    val messages = allMessages
                        .asSequence()
                        .filter {
                            conversationNaming.sameConversation(
                                item = it,
                                packageName = pkg,
                                sender = sender,
                                conversationKey = conversationKey
                            )
                        }
                        .sortedBy { it.timestamp }
                        .toList()

                    adapter.submitList(messages) {
                        if (messages.isNotEmpty()) {
                            binding.recycler.scrollToPosition(messages.lastIndex)
                        }
                    }
                    binding.recycler.visibility = if (messages.isEmpty()) View.GONE else View.VISIBLE
                    binding.emptyState.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
                }
        }
    }

    private fun refreshDriveBackupButton(packageName: String, sender: String) {
        lifecycleScope.launch {
            val mode = DriveBackupPolicy.conversationMode(this@ConversationActivity, packageName, sender)
            val label = when (mode) {
                DriveBackupMode.INHERIT -> "herdar (" + DriveBackupPolicy.inheritedDescription(this@ConversationActivity, packageName, sender) + ")"
                DriveBackupMode.ENABLED -> "salvar"
                DriveBackupMode.DISABLED -> "não salvar"
            }
            binding.btnDriveBackup.text = "Google Drive: " + label
        }
    }

    private fun refreshTtsModeButton(packageName: String, sender: String) {
        when (Prefs.ttsMessageMode(this, packageName, sender)) {
            Prefs.TtsMessageMode.FULL -> {
                binding.btnTtsMode.setIconResource(R.drawable.ic_tts_full)
                binding.btnTtsMode.contentDescription =
                    "Leitura automática: ler a mensagem completa"
            }
            Prefs.TtsMessageMode.NOTICE -> {
                binding.btnTtsMode.setIconResource(R.drawable.ic_tts_notice)
                binding.btnTtsMode.contentDescription =
                    "Leitura automática: só avisar que chegou"
            }
        }
    }

    private fun toggleTtsMode(packageName: String, sender: String) {
        val next = when (Prefs.ttsMessageMode(this, packageName, sender)) {
            Prefs.TtsMessageMode.FULL -> Prefs.TtsMessageMode.NOTICE
            Prefs.TtsMessageMode.NOTICE -> Prefs.TtsMessageMode.FULL
        }
        Prefs.setTtsMessageMode(this, packageName, sender, next)
        refreshTtsModeButton(packageName, sender)

        val label = when (next) {
            Prefs.TtsMessageMode.FULL -> "Leitura automática: mensagem completa"
            Prefs.TtsMessageMode.NOTICE -> "Leitura automática: só avisar que chegou"
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_SENDER = "conversation_sender"
        private const val EXTRA_PACKAGE = "conversation_package"
        private const val EXTRA_CONVERSATION_KEY = "conversation_key"

        fun intent(
            context: Context,
            packageName: String,
            sender: String,
            conversationKey: String? = null
        ) =
            Intent(context, ConversationActivity::class.java)
                .putExtra(EXTRA_PACKAGE, packageName)
                .putExtra(EXTRA_SENDER, sender)
                .putExtra(EXTRA_CONVERSATION_KEY, conversationKey)
    }
}

private class ConversationMessageAdapter(
    private val fmt: SimpleDateFormat,
    private val onOpen: (NotifEntity) -> Unit,
    private val onSpeak: (NotifEntity) -> Unit,
    private val onPlayAudio: (NotifEntity) -> Unit,
    private val onPauseAudio: () -> Unit,
    private val onStopAudio: () -> Unit,
    private val onSeekAudio: (Int) -> Unit,
    private val onTranscribe: (NotifEntity) -> Unit
) : ListAdapter<NotifEntity, ConversationMessageAdapter.VH>(DIFF) {

    inner class VH(val card: CardView) : RecyclerView.ViewHolder(card) {
        val text: TextView = card.findViewById(R.id.tvText)
        val time: TextView = card.findViewById(R.id.tvTime)
        val image: ImageView = card.findViewById(R.id.imgAttachment)
        val video: VideoView = card.findViewById(R.id.videoAttachment)
        val transcribe: MaterialButton = card.findViewById(R.id.btnTranscribe)
        val play: ImageView = card.findViewById(R.id.btnPlay)
        val mediaControls: View = card.findViewById(R.id.mediaControls)
        val seekBack: View = card.findViewById(R.id.btnSeekBack)
        val mediaPlay: View = card.findViewById(R.id.btnMediaPlay)
        val mediaPause: View = card.findViewById(R.id.btnMediaPause)
        val mediaStop: View = card.findViewById(R.id.btnMediaStop)
        val seekForward: View = card.findViewById(R.id.btnSeekForward)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val card = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_conversation_message, parent, false) as CardView
        return VH(card)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.text.text = item.text
        holder.time.text = fmt.format(Date(item.timestamp))

        val imageFile = item.imagePath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val bitmap = imageFile?.let { BitmapFactory.decodeFile(it.absolutePath) }
        if (bitmap != null) {
            holder.image.setImageBitmap(bitmap)
            holder.image.visibility = View.VISIBLE
        } else {
            holder.image.setImageDrawable(null)
            holder.image.visibility = View.GONE
        }

        val videoFile = item.videoPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        if (videoFile != null) {
            holder.video.setMediaController(MediaController(holder.card.context))
            holder.video.setOnPreparedListener { player ->
                player.isLooping = false
                // VideoView só desenha um quadro depois de avançar o player; não iniciar
                // automaticamente, mas deixar o primeiro quadro visível no cartão.
                player.seekTo(1)
            }
            holder.video.setVideoPath(videoFile.absolutePath)
            holder.video.visibility = View.VISIBLE
        } else {
            holder.video.stopPlayback()
            holder.video.setOnPreparedListener(null)
            holder.video.visibility = View.GONE
        }

        val isAudio = item.audioPath?.let(::File)?.exists() == true
        holder.transcribe.visibility = if (isAudio) View.VISIBLE else View.GONE
        holder.transcribe.text = if (item.transcript.isNullOrBlank()) "Transcrever" else "Transcrever novamente"
        holder.transcribe.setOnClickListener {
            onTranscribe(item)
        }

        val isVideo = videoFile != null
        val isMedia = isAudio || isVideo
        holder.play.visibility = if (isMedia) View.GONE else View.VISIBLE
        holder.mediaControls.visibility = if (isMedia) View.VISIBLE else View.GONE
        holder.play.contentDescription = if (isAudio) "Tocar áudio" else "Ouvir mensagem"
        holder.play.setOnClickListener { onSpeak(item) }
        holder.seekBack.setOnClickListener {
            if (isAudio) onSeekAudio(-MEDIA_SEEK_MS)
            else holder.video.seekTo((holder.video.currentPosition - MEDIA_SEEK_MS).coerceAtLeast(0))
        }
        holder.mediaPlay.setOnClickListener {
            if (isAudio) onPlayAudio(item) else holder.video.start()
        }
        holder.mediaPause.setOnClickListener {
            if (isAudio) onPauseAudio() else holder.video.pause()
        }
        holder.mediaStop.setOnClickListener {
            if (isAudio) onStopAudio()
            else {
                holder.video.stopPlayback()
                holder.video.setVideoPath(videoFile!!.absolutePath)
            }
        }
        holder.seekForward.setOnClickListener {
            if (isAudio) onSeekAudio(MEDIA_SEEK_MS)
            else holder.video.seekTo(
                (holder.video.currentPosition + MEDIA_SEEK_MS)
                    .coerceAtMost(holder.video.duration)
            )
        }
        holder.card.setOnClickListener { onOpen(item) }
    }

    companion object {
        private const val MEDIA_SEEK_MS = 10_000

        val DIFF = object : DiffUtil.ItemCallback<NotifEntity>() {
            override fun areItemsTheSame(a: NotifEntity, b: NotifEntity) = a.id == b.id
            override fun areContentsTheSame(a: NotifEntity, b: NotifEntity) = a == b
        }
    }
}
