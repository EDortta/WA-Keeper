package br.com.wanotifkeeper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import br.com.wanotifkeeper.databinding.ActivitySettingsBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.widget.EditText
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Ajustes do app: leitura em voz alta em movimento, guarda de áudios recebidos e comandos de voz. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val requestVoicePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshVoicePermissionBanner()
        }

    private val requestLocationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshTtsLocationSection()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        setupTheme()

        binding.btnBankMode.setOnClickListener {
            startActivity(Intent(this, BankModeActivity::class.java))
        }
        binding.btnDriveBackup.setOnClickListener {
            startActivity(Intent(this, DriveBackupSettingsActivity::class.java))
        }
        binding.btnTranscriptionHistory.setOnClickListener {
            startActivity(Intent(this, TranscriptionHistoryActivity::class.java))
        }

        // --- Leitura em voz alta (TTS) por conta ---
        binding.swWhatsapp.isChecked = Prefs.isTtsEnabled(this, Prefs.PKG_WHATSAPP)
        binding.swBusiness.isChecked = Prefs.isTtsEnabled(this, Prefs.PKG_BUSINESS)
        binding.swWhatsapp.setOnCheckedChangeListener { _, checked ->
            Prefs.setTtsEnabled(this, Prefs.PKG_WHATSAPP, checked)
        }
        binding.swBusiness.setOnCheckedChangeListener { _, checked ->
            Prefs.setTtsEnabled(this, Prefs.PKG_BUSINESS, checked)
        }
        setupTtsLocations()

        // --- Guarda de áudios recebidos, por conta ---
        binding.swAudioWhatsapp.isChecked = Prefs.isAudioCaptureEnabled(this, Prefs.PKG_WHATSAPP)
        binding.swAudioBusiness.isChecked = Prefs.isAudioCaptureEnabled(this, Prefs.PKG_BUSINESS)
        binding.swAudioMotion.isChecked = Prefs.isAudioPlayInMotion(this)

        val onCaptureToggle = { pkg: String, checked: Boolean ->
            Prefs.setAudioCaptureEnabled(this, pkg, checked)
            if (checked && !MediaVault.hasAllFilesAccess()) requestAllFilesAccess()
            refreshAudioPermissionBanner()
        }
        binding.swAudioWhatsapp.setOnCheckedChangeListener { _, checked -> onCaptureToggle(Prefs.PKG_WHATSAPP, checked) }
        binding.swAudioBusiness.setOnCheckedChangeListener { _, checked -> onCaptureToggle(Prefs.PKG_BUSINESS, checked) }
        binding.swAudioMotion.setOnCheckedChangeListener { _, checked ->
            Prefs.setAudioPlayInMotion(this, checked)
        }

        binding.tvAudioPermission.setOnClickListener { requestAllFilesAccess() }

        setupVoiceCommands()
    }

    private fun setupTheme() {
        val selectedId = when (Prefs.themeMode(this)) {
            Prefs.ThemeMode.DARK -> binding.rbThemeDark.id
            Prefs.ThemeMode.LIGHT -> binding.rbThemeLight.id
            Prefs.ThemeMode.AUTO -> binding.rbThemeAuto.id
        }
        binding.rgTheme.check(selectedId)
        binding.rgTheme.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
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

    override fun onResume() {
        super.onResume()
        refreshBankModeStatus()
        refreshDriveBackupStatus()
        refreshAudioPermissionBanner()
        refreshVoiceSection()
        refreshTtsLocationSection()
    }

    private fun setupTtsLocations() {
        binding.btnAddTtsLocation.setOnClickListener {
            if (!hasLocationPermission()) {
                requestLocationPermission.launch(arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ))
                return@setOnClickListener
            }
            val location = TtsLocationPolicy.lastKnownLocation(this)
            val inside = location?.let { current ->
                Prefs.ttsLocationPlaces(this).firstOrNull { place ->
                    TtsLocationPolicy.distanceMeters(
                        current.latitude, current.longitude,
                        place.latitude, place.longitude
                    ) <= place.radiusMeters
                }
            }
            if (inside != null) {
                android.widget.Toast.makeText(
                    this,
                    "Você já está dentro de \"${inside.name}\". Edite esse lugar ou escolha um ponto no mapa.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } else if (location == null) {
                android.widget.Toast.makeText(this, "Ainda não há uma localização disponível. Ative o GPS e tente novamente.", android.widget.Toast.LENGTH_LONG).show()
            } else {
                showTtsLocationEditor(null, location.latitude, location.longitude)
            }
        }
        binding.btnAddTtsMapLocation.setOnClickListener {
            val location = TtsLocationPolicy.lastKnownLocation(this)
            showTtsLocationEditor(null, location?.latitude ?: -23.55052, location?.longitude ?: -46.63331)
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun refreshTtsLocationSection() {
        if (!BuildConfig.WA_FEATURE_TTS_LOCATION) {
            binding.groupTtsLocations.visibility = View.GONE
            return
        }
        binding.groupTtsLocations.visibility = View.VISIBLE
        binding.tvTtsLocationPermission.visibility = if (hasLocationPermission()) View.GONE else View.VISIBLE
        val current = TtsLocationPolicy.lastKnownLocation(this)
        val currentPlace = current?.let { location ->
            Prefs.ttsLocationPlaces(this).firstOrNull { place ->
                TtsLocationPolicy.distanceMeters(
                    location.latitude, location.longitude,
                    place.latitude, place.longitude
                ) <= place.radiusMeters
            }
        }
        binding.btnAddTtsLocation.isEnabled = currentPlace == null
        binding.btnAddTtsLocation.text = if (currentPlace == null) {
            "Adicionar localização atual"
        } else {
            "Já está dentro de \"${currentPlace.name}\""
        }
        binding.locationPlacesContainer.removeAllViews()
        Prefs.ttsLocationPlaces(this).forEach { place ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 12)
            }
            val label = TextView(this).apply {
                text = "${place.name} · ${place.mode.label()}\nRaio ${place.radiusMeters.toInt()} m · ${"%.5f".format(Locale.US, place.latitude)}, ${"%.5f".format(Locale.US, place.longitude)}"
                setTextColor(getColor(br.com.wanotifkeeper.R.color.wa_text_primary))
            }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val edit = com.google.android.material.button.MaterialButton(this).apply {
                text = "Editar"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    showTtsLocationEditor(place, place.latitude, place.longitude)
                }
            }
            val delete = com.google.android.material.button.MaterialButton(this).apply {
                text = "Excluir"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    Prefs.setTtsLocationPlaces(this@SettingsActivity, Prefs.ttsLocationPlaces(this@SettingsActivity).filterNot { it.id == place.id })
                    refreshTtsLocationSection()
                }
            }
            actions.addView(edit)
            actions.addView(delete)
            row.addView(label)
            row.addView(actions)
            binding.locationPlacesContainer.addView(row)
        }
    }

    private fun showTtsLocationEditor(existing: Prefs.TtsLocationPlace?, initialLat: Double, initialLon: Double) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        val name = EditText(this).apply {
            hint = "Nome do lugar"
            setText(existing?.name.orEmpty())
        }
        root.addView(name, LinearLayout.LayoutParams(-1, dp(52)))

        var selectedLat = existing?.latitude ?: initialLat
        var selectedLon = existing?.longitude ?: initialLon
        val pointSummary = TextView(this).apply { setTextColor(getColor(R.color.wa_text_secondary)) }
        fun updatePointSummary() {
            pointSummary.text = "Ponto escolhido: ${"%.5f".format(Locale.US, selectedLat)}, ${"%.5f".format(Locale.US, selectedLon)}"
        }
        updatePointSummary()
        root.addView(pointSummary, LinearLayout.LayoutParams(-1, dp(36)))

        val map = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            addJavascriptInterface(object {
                @JavascriptInterface
                fun select(lat: Double, lon: Double) = runOnUiThread {
                    selectedLat = lat
                    selectedLon = lon
                    updatePointSummary()
                }
            }, "WaKeeper")
            loadDataWithBaseURL(
                "https://localhost/",
                mapHtml(selectedLat, selectedLon, existing?.radiusMeters ?: 150f),
                "text/html",
                "UTF-8",
                null
            )
        }
        root.addView(map, LinearLayout.LayoutParams(-1, dp(90)))

        val radiusLabel = TextView(this).apply { setTextColor(getColor(R.color.wa_text_primary)) }
        val radius = SeekBar(this).apply {
            max = 975
            progress = ((existing?.radiusMeters ?: 150f) - 25f).toInt().coerceIn(0, max)
        }
        fun updateRadiusLabel() { radiusLabel.text = "Raio: ${radius.progress + 25} m" }
        radius.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateRadiusLabel()
                map.evaluateJavascript("window.setRadius(${progress + 25});", null)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        updateRadiusLabel()
        root.addView(radiusLabel, LinearLayout.LayoutParams(-1, dp(28)))
        root.addView(radius, LinearLayout.LayoutParams(-1, dp(40)))

        val modes = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        listOf(
            Prefs.TtsLocationMode.ALWAYS to "Ler sempre",
            Prefs.TtsLocationMode.SILENT to "Silencioso",
            Prefs.TtsLocationMode.SELECTED to "Somente especiais (em breve)"
        ).forEach { (mode, label) ->
            modes.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                tag = mode
                isEnabled = mode != Prefs.TtsLocationMode.SELECTED
                textSize = 16f
                gravity = android.view.Gravity.CENTER_VERTICAL
                setTextColor(getColor(R.color.wa_text_primary))
                layoutParams = RadioGroup.LayoutParams(-1, dp(40))
                if (mode == (existing?.mode ?: Prefs.TtsLocationMode.SILENT)) isChecked = true
            })
        }
        root.addView(modes, LinearLayout.LayoutParams(-1, dp(120)))

        val scroll = ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "Novo lugar" else "Editar lugar")
            .setView(scroll)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Salvar", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val place = Prefs.TtsLocationPlace(
                    id = existing?.id ?: System.currentTimeMillis(),
                    name = name.text.toString().trim().ifBlank { "Lugar ${Prefs.ttsLocationPlaces(this).size + 1}" },
                    latitude = selectedLat,
                    longitude = selectedLon,
                    radiusMeters = (radius.progress + 25).toFloat(),
                    mode = modes.findViewById<RadioButton>(modes.checkedRadioButtonId)?.tag as?
                        Prefs.TtsLocationMode ?: existing?.mode ?: Prefs.TtsLocationMode.SILENT
                )
                val places = Prefs.ttsLocationPlaces(this)
                Prefs.setTtsLocationPlaces(this, if (existing == null) places + place else places.map { if (it.id == existing.id) place else it })
                refreshTtsLocationSection()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun mapHtml(latitude: Double, longitude: Double, radiusMeters: Float): String = """
        <!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>
        <link rel='stylesheet' href='https://unpkg.com/leaflet@1.9.4/dist/leaflet.css'/>
        <script src='https://unpkg.com/leaflet@1.9.4/dist/leaflet.js'></script>
        <style>html,body,#map{height:100%;margin:0;background:#152536}.hint{position:absolute;z-index:500;top:8px;right:8px;background:#ffffffdd;padding:6px;border-radius:8px;font:12px sans-serif}</style>
        </head><body><div id='map'></div><div class='hint'>Toque para escolher</div>
        <script>const map=L.map('map').setView([$latitude,$longitude],16);L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'© OpenStreetMap'}).addTo(map);let marker=L.marker([$latitude,$longitude]).addTo(map);let circle=L.circle([$latitude,$longitude],{radius:$radiusMeters,color:'#1976ff',fillColor:'#1976ff',fillOpacity:0.18}).addTo(map);window.setRadius=r=>{circle.setRadius(r);map.fitBounds(circle.getBounds(),{padding:[12,12]});};map.on('click',e=>{marker.setLatLng(e.latlng);circle.setLatLng(e.latlng);map.fitBounds(circle.getBounds(),{padding:[12,12]});WaKeeper.select(e.latlng.lat,e.latlng.lng);});</script></body></html>
    """.trimIndent()

    private fun Prefs.TtsLocationMode.label() = when (this) {
        Prefs.TtsLocationMode.AUTO -> "modo geral"
        Prefs.TtsLocationMode.SILENT -> "silencioso"
        Prefs.TtsLocationMode.ALWAYS -> "sempre ler"
        Prefs.TtsLocationMode.SELECTED -> "apenas selecionados"
    }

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
            if (folder != null) {
                append(" · ")
                append(folder)
            }
            append(" · backup ")
            append(global)
        }
        binding.btnDriveBackup.text = "Gerenciar backup no Google Drive"
    }

    /** O aviso aparece só quando a guarda está ligada mas a permissão ainda falta. */
    private fun refreshAudioPermissionBanner() {
        val needed = Prefs.anyAudioCaptureEnabled(this) && !MediaVault.hasAllFilesAccess()
        binding.tvAudioPermission.visibility = if (needed) View.VISIBLE else View.GONE
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val intent = runCatching {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
        }.getOrElse { Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) }
        runCatching { startActivity(intent) }
            .onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
    }

    // --- Comandos de voz ---

    private fun setupVoiceCommands() {
        binding.swVoiceCommands.setOnCheckedChangeListener { _, checked ->
            Prefs.setVoiceCommandsEnabled(this, checked)
            if (checked && !hasVoicePermissions()) requestVoicePermissions.launch(voicePermissions())
            refreshVoicePermissionBanner()
        }

        binding.rgVoiceAccount.setOnCheckedChangeListener { _, checkedId ->
            val pkg = if (checkedId == binding.rbVoiceBusiness.id) Prefs.PKG_BUSINESS else Prefs.PKG_WHATSAPP
            Prefs.setVoiceDefaultAccountPkg(this, pkg)
        }

        voiceTimerButtons().forEach { (button, minutes) ->
            button.setOnClickListener {
                Prefs.setManualListenUntil(this, System.currentTimeMillis() + minutes * 60_000L)
                Prefs.setManualDurationMinutes(this, minutes)
                refreshVoiceTimerStatus()
            }
        }
        binding.btnVoiceTimerStop.setOnClickListener {
            Prefs.setManualListenUntil(this, 0L)
            Prefs.setManualDurationMinutes(this, 0)
            refreshVoiceTimerStatus()
        }

        binding.tvVoicePermission.setOnClickListener {
            requestVoicePermissions.launch(voicePermissions())
        }

        binding.tvVoiceSpeechPackMissing.setOnClickListener { openVoiceInputSettings() }
    }

    /** Abaixo da API 31 não existe reconhecimento on-device garantido — a seção some, sem meio-termo. */
    private fun refreshVoiceSection() {
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        binding.groupVoiceCommands.visibility = if (supported) View.VISIBLE else View.GONE
        binding.tvVoiceUnsupported.visibility = if (supported) View.GONE else View.VISIBLE
        if (!supported) return

        binding.swVoiceCommands.isChecked = Prefs.isVoiceCommandsEnabled(this)
        val targetId = if (Prefs.voiceDefaultAccountPkg(this) == Prefs.PKG_BUSINESS)
            binding.rbVoiceBusiness.id else binding.rbVoiceWhatsapp.id
        if (binding.rgVoiceAccount.checkedRadioButtonId != targetId) {
            binding.rgVoiceAccount.check(targetId)
        }
        refreshVoiceTimerStatus()
        refreshVoicePermissionBanner()
        binding.tvVoiceSpeechPackMissing.visibility =
            if (Prefs.isSpeechPackMissing(this)) View.VISIBLE else View.GONE
    }

    private fun openVoiceInputSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
    }

    private fun voiceTimerButtons() = listOf(
        binding.btnTimer15m to 15,
        binding.btnTimer30m to 30,
        binding.btnTimer1h to 60,
        binding.btnTimer2h to 120,
        binding.btnTimer4h to 240,
        binding.btnTimer8h to 480
    )

    private fun refreshVoiceTimerStatus() {
        val until = Prefs.manualListenUntil(this)
        val active = until > System.currentTimeMillis()
        binding.tvVoiceTimerStatus.text =
            if (active) "Ouvindo até ${timeFmt.format(Date(until))}" else "Timer manual desligado"
        binding.btnVoiceTimerStop.visibility = if (active) View.VISIBLE else View.GONE

        val selectedMinutes = if (active) Prefs.manualDurationMinutes(this) else 0
        voiceTimerButtons().forEach { (button, minutes) ->
            val selected = minutes == selectedMinutes
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (selected) 0xFF25D366.toInt() else android.graphics.Color.TRANSPARENT
            )
            button.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFF25D366.toInt())
        }
    }

    /** O aviso aparece só quando os comandos estão ligados mas falta microfone/notificação. */
    private fun refreshVoicePermissionBanner() {
        val needed = Prefs.isVoiceCommandsEnabled(this) && !hasVoicePermissions()
        binding.tvVoicePermission.visibility = if (needed) View.VISIBLE else View.GONE
    }

    private fun hasVoicePermissions(): Boolean = voicePermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun voicePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else
            arrayOf(Manifest.permission.RECORD_AUDIO)
}
