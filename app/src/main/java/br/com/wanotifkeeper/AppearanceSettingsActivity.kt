package br.com.wanotifkeeper

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import br.com.wanotifkeeper.databinding.ActivityAppearanceSettingsBinding

class AppearanceSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAppearanceSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppearanceSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.rgTheme.check(when (Prefs.themeMode(this)) {
            Prefs.ThemeMode.DARK -> binding.rbThemeDark.id
            Prefs.ThemeMode.LIGHT -> binding.rbThemeLight.id
            Prefs.ThemeMode.AUTO -> binding.rbThemeAuto.id
        })
        binding.rgTheme.setOnCheckedChangeListener { _, id ->
            val mode = when (id) {
                binding.rbThemeLight.id -> Prefs.ThemeMode.LIGHT
                binding.rbThemeAuto.id -> Prefs.ThemeMode.AUTO
                else -> Prefs.ThemeMode.DARK
            }
            if (mode != Prefs.themeMode(this)) {
                Prefs.setThemeMode(this, mode)
                WaKeeperApplication.applyThemeMode(mode)
            }
        }
    }
}
