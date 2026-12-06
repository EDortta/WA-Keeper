package br.com.wanotifkeeper

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import br.com.wanotifkeeper.databinding.ActivityAudioSettingsBinding

class AudioSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAudioSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudioSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.swAudioWhatsapp.isChecked = Prefs.isAudioCaptureEnabled(this, Prefs.PKG_WHATSAPP)
        binding.swAudioBusiness.isChecked = Prefs.isAudioCaptureEnabled(this, Prefs.PKG_BUSINESS)
        binding.swAudioMotion.isChecked = Prefs.isAudioPlayInMotion(this)
        val onCaptureToggle = { pkg: String, checked: Boolean ->
            Prefs.setAudioCaptureEnabled(this, pkg, checked)
            if (checked && !MediaVault.hasAllFilesAccess()) requestAllFilesAccess()
            refreshPermissionBanner()
        }
        binding.swAudioWhatsapp.setOnCheckedChangeListener { _, checked -> onCaptureToggle(Prefs.PKG_WHATSAPP, checked) }
        binding.swAudioBusiness.setOnCheckedChangeListener { _, checked -> onCaptureToggle(Prefs.PKG_BUSINESS, checked) }
        binding.swAudioMotion.setOnCheckedChangeListener { _, checked -> Prefs.setAudioPlayInMotion(this, checked) }
        binding.tvAudioPermission.setOnClickListener { requestAllFilesAccess() }
    }

    override fun onResume() { super.onResume(); refreshPermissionBanner() }

    private fun refreshPermissionBanner() {
        binding.tvAudioPermission.visibility = if (Prefs.anyAudioCaptureEnabled(this) && !MediaVault.hasAllFilesAccess()) View.VISIBLE else View.GONE
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val intent = runCatching { Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")) }
            .getOrElse { Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) }
        runCatching { startActivity(intent) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
    }
}
