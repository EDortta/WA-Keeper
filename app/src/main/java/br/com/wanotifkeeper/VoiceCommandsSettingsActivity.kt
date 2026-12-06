package br.com.wanotifkeeper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import br.com.wanotifkeeper.databinding.ActivityVoiceCommandsSettingsBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VoiceCommandsSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityVoiceCommandsSettingsBinding
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val requestVoicePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshPermissionBanner() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceCommandsSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.swVoiceCommands.setOnCheckedChangeListener { _, checked ->
            Prefs.setVoiceCommandsEnabled(this, checked)
            if (checked && !hasVoicePermissions()) requestVoicePermissions.launch(voicePermissions())
            refreshPermissionBanner()
        }
        binding.rgVoiceAccount.setOnCheckedChangeListener { _, id ->
            Prefs.setVoiceDefaultAccountPkg(this, if (id == binding.rbVoiceBusiness.id) Prefs.PKG_BUSINESS else Prefs.PKG_WHATSAPP)
        }
        timerButtons().forEach { (button, minutes) -> button.setOnClickListener {
            Prefs.setManualListenUntil(this, System.currentTimeMillis() + minutes * 60_000L)
            Prefs.setManualDurationMinutes(this, minutes)
            refreshTimerStatus()
        } }
        binding.btnVoiceTimerStop.setOnClickListener {
            Prefs.setManualListenUntil(this, 0L); Prefs.setManualDurationMinutes(this, 0); refreshTimerStatus()
        }
        binding.tvVoicePermission.setOnClickListener { requestVoicePermissions.launch(voicePermissions()) }
        binding.tvVoiceSpeechPackMissing.setOnClickListener { runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } }
    }

    override fun onResume() { super.onResume(); refreshSection() }

    private fun refreshSection() {
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        binding.groupVoiceCommands.visibility = if (supported) View.VISIBLE else View.GONE
        binding.tvVoiceUnsupported.visibility = if (supported) View.GONE else View.VISIBLE
        if (!supported) return
        binding.swVoiceCommands.isChecked = Prefs.isVoiceCommandsEnabled(this)
        val account = if (Prefs.voiceDefaultAccountPkg(this) == Prefs.PKG_BUSINESS) binding.rbVoiceBusiness.id else binding.rbVoiceWhatsapp.id
        if (binding.rgVoiceAccount.checkedRadioButtonId != account) binding.rgVoiceAccount.check(account)
        refreshTimerStatus(); refreshPermissionBanner()
        binding.tvVoiceSpeechPackMissing.visibility = if (Prefs.isSpeechPackMissing(this)) View.VISIBLE else View.GONE
    }

    private fun timerButtons() = listOf(binding.btnTimer15m to 15, binding.btnTimer30m to 30, binding.btnTimer1h to 60, binding.btnTimer2h to 120, binding.btnTimer4h to 240, binding.btnTimer8h to 480)
    private fun refreshTimerStatus() {
        val until = Prefs.manualListenUntil(this); val active = until > System.currentTimeMillis()
        binding.tvVoiceTimerStatus.text = if (active) "Ouvindo até ${timeFmt.format(Date(until))}" else "Timer manual desligado"
        binding.btnVoiceTimerStop.visibility = if (active) View.VISIBLE else View.GONE
        val selectedMinutes = if (active) Prefs.manualDurationMinutes(this) else 0
        timerButtons().forEach { (button, minutes) ->
            val selected = minutes == selectedMinutes
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(if (selected) 0xFF25D366.toInt() else android.graphics.Color.TRANSPARENT)
            button.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFF25D366.toInt())
        }
    }
    private fun refreshPermissionBanner() {
        binding.tvVoicePermission.visibility = if (Prefs.isVoiceCommandsEnabled(this) && !hasVoicePermissions()) View.VISIBLE else View.GONE
    }
    private fun hasVoicePermissions() = voicePermissions().all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    private fun voicePermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS) else arrayOf(Manifest.permission.RECORD_AUDIO)
}
