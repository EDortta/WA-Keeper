package br.com.wanotifkeeper

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import br.com.wanotifkeeper.databinding.ActivitySettingsBinding

/** Índice dos ajustes, organizado por assunto. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnAppearance.setOnClickListener { open(AppearanceSettingsActivity::class.java) }
        binding.btnTtsSettings.setOnClickListener { open(SpeechSettingsActivity::class.java) }
        binding.btnAudioSettings.setOnClickListener { open(AudioSettingsActivity::class.java) }
        binding.btnVoiceSettings.setOnClickListener { open(VoiceCommandsSettingsActivity::class.java) }
        binding.btnBankMode.setOnClickListener { open(BankModeActivity::class.java) }
        binding.btnDriveBackup.setOnClickListener { open(DriveBackupSettingsActivity::class.java) }
        binding.btnTranscriptionHistory.setOnClickListener { open(TranscriptionHistoryActivity::class.java) }
    }

    override fun onResume() {
        super.onResume()
        refreshBankModeStatus()
        refreshDriveBackupStatus()
    }

    private fun open(activity: Class<*>) = startActivity(Intent(this, activity))

    private fun refreshBankModeStatus() {
        binding.tvBankModeSummary.text = when (BankMode.status(this)) {
            BankModeStatus.NORMAL -> "Desligado · WA Keeper funcionando normalmente"
            BankModeStatus.WAITING_ACCESSIBILITY -> "Ativo · falta desligar Acessibilidade"
            BankModeStatus.WAITING_NOTIFICATION_ACCESS -> "Ativo · falta desligar Acesso a notificações"
            BankModeStatus.READY -> "Ativo · pronto para tentar abrir o banco"
            BankModeStatus.RESUME_NEEDS_ACCESSIBILITY -> "WA Keeper retomado · Acessibilidade ainda desligada"
            BankModeStatus.RESUME_NEEDS_NOTIFICATION_ACCESS -> "WA Keeper retomado · Acesso a notificações ainda desligado"
        }
    }

    private fun refreshDriveBackupStatus() {
        val uri = DriveBackupPolicy.rootUri(this)
        if (uri == null) {
            binding.tvDriveBackupStatus.text = "Google Drive não configurado"
            binding.btnDriveBackup.text = "Configurar backup no Google Drive"
            return
        }
        val folder = uri.lastPathSegment
            ?.replace("primary:", "")
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
        val global = if (DriveBackupPolicy.globalEnabled(this)) "ativo" else "seletivo"
        binding.tvDriveBackupStatus.text = buildString {
            append("Google Drive configurado")
            if (folder != null) append(" · ").append(folder)
            append(" · backup ").append(global)
        }
        binding.btnDriveBackup.text = "Gerenciar backup no Google Drive"
    }
}
