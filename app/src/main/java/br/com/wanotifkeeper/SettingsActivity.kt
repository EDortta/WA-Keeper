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

    private fun open(activity: Class<*>) = startActivity(Intent(this, activity))
}
