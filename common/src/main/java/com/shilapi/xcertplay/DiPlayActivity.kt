// SPDX-License-Identifier: AGPL-3.0-only
// UI copy and visual language adapted from DiAuto. See docs/THIRD_PARTY_NOTICES.md.
package com.shilapi.xcertplay

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.hud.BydAdbAccess
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.CarHotspotController
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.EvChargingConnectors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** DiAuto's visual language, with a connection flow for an independent CarPlay receiver. */
class DiPlayActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var page = "home"
    private var setupStep = 1
    private var pendingCarHotspotSetup = false
    private var setupError: String? = null
    private var status: TextView? = null
    private var connectButton: Button? = null
    private var disconnectButton: Button? = null
    private var lastRunning: Boolean? = null
    private var pendingWireless = false
    private var initialLaunch = true
    private var notificationTransport = true
    private var exportInProgress = false
    private var navigationStreamType = 14
    private var testToneTrack: AudioTrack? = null
    private var toneStop: Runnable? = null
    private var exportButton: Button? = null
    private var adbStatus: TextView? = null
    private var adbCheckGeneration = 0
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        connect(notificationTransport)
    }
    private val tick = object : Runnable {
        override fun run() { refreshStatus(); handler.postDelayed(this, 1000) }
    }
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) choosePhone() else permissionHelp(getString(R.string.nearby_devices), getString(R.string.allow_nearby_devices_so_diplay_can_connect_to_your_paired))
    }
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPreciseLocation()) return@registerForActivityResult reconnectForLocation()
        AirPlayPersistence.saveLocationReportingEnabled(this, false)
        render()
        permissionHelp(getString(R.string.location), getString(R.string.allow_precise_location_for_diplay_in_the_head_unit_s_app_p))
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) exportDiagnostics(uri)
    }

    private var languagePreferenceAtCreate = AppLocale.SYSTEM

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashRecorder.install(this)
        languagePreferenceAtCreate = AppLocale.preference(this)
        com.shilapi.xcertplay.vehicle.VehicleIntegration.onAppOpened(applicationContext)
        startStartupRadioAssist()
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = BG; window.navigationBarColor = BG
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            hide(WindowInsetsCompat.Type.statusBars())
        }
        setupError = runCatching { DiPlayBootstrap.ensure(this) }.exceptionOrNull()?.let {
            android.util.Log.e("DiPlaySetup", "CarPlay authentication could not be loaded", it)
            getString(R.string.setup_error_auth)
        }
        pendingCarHotspotSetup = savedInstanceState?.getBoolean("pending_car_hotspot") ?: false
        setupStep = savedInstanceState?.getInt("setup_step") ?: 1
        val setupCompleted = DiPlayPreferences.setupCompletedOrMigrate(this)
        val hotspotConfigured = AirPlayPersistence.loadManualHotspotSsid(this).isNotBlank()
        page = savedInstanceState?.getString("page")
            ?: intent.getStringExtra("page")
            ?: if (setupCompleted) "home" else "connection"
        if (!setupCompleted && page == "connection" && savedInstanceState == null && !hotspotConfigured) {
            // No car hotspot details saved yet: start onboarding right at the hotspot step
            // instead of the language step so the user can enter them immediately.
            setupStep = 3
            pendingCarHotspotSetup = true
        }
        render()
        CrashRecorder.consume(this)?.let { showCrashReport(it) }
        handleWirelessRecovery()
        checkForOtaOnStartup()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (page == "connection" && setupStep > 1) { setupStep -= 1; render() }
                else if (page != "home") { if (page == "connection") markSetupCompleted(); page = "home"; render() }
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
    }

    private fun showCrashReport(report: String) {
        val message = TextView(this).apply {
            text = report
            setTextIsSelectable(true)
            setTextColor(Color.WHITE)
            setPadding(32, 24, 32, 24)
        }
        val scroll = ScrollView(this).apply { addView(message) }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.crash_report_title))
            .setView(scroll)
            .setPositiveButton(getString(R.string.crash_report_copy)) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DiPlay crash", report))
                Toast.makeText(this, getString(R.string.crash_report_copied), Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(getString(R.string.crash_report_close), null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        if (intent.getStringExtra("page") == null && page == "connection") markSetupCompleted()
        page = intent.getStringExtra("page") ?: "home"; render()
        handleWirelessRecovery()
        if (intent.getStringExtra("page") == null) {
            if (CarPlayBackgroundSession.hasSession()) openConnectedCarPlayFromLauncher()
            else handler.postDelayed({ openConnectedCarPlayFromLauncher() }, HOTSPOT_START_DELAY_MS)
        }
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putString("page", page); outState.putInt("setup_step", setupStep); outState.putBoolean("pending_car_hotspot", pendingCarHotspotSetup); super.onSaveInstanceState(outState) }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); render() }
    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 33 && AppLocale.preference(this) != languagePreferenceAtCreate) {
            recreate()
            return
        }
        handler.removeCallbacks(tick); handler.post(tick)
        // Back from the car settings: refresh the car hotspot reminder on the home page.
        if (!initialLaunch && (page == "home" || page == "settings" || page == "connection")) render()
        if (initialLaunch) {
            initialLaunch = false
            if (setupError == null && intent.getStringExtra("page") == null) {
                handler.postDelayed({
                    if (!openConnectedCarPlayFromLauncher() &&
                        DiPlayPreferences.autoConnect(this)
                    ) {
                        connect(AirPlayPersistence.loadWirelessEnabled(this))
                    }
                }, if (CarPlayBackgroundSession.hasSession()) 0 else HOTSPOT_START_DELAY_MS)
            }
        }
    }
    override fun onPause() { handler.removeCallbacks(tick); super.onPause() }

    private fun render() {
        status = null; connectButton = null; disconnectButton = null; lastRunning = null
        val scroll = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true; clipToPadding = false }
        val content = column().apply { setPadding(dp(32), dp(24), dp(32), dp(32)) }
        scroll.addView(content)
        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(ImageView(this).apply { setImageResource(R.drawable.ic_carplay); contentDescription = getString(R.string.carplay) }, LinearLayout.LayoutParams(dp(36), dp(36)))
        header.addView(label(getString(R.string.diplay), 26, TEXT, true).apply { setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, dp(56), 1f))
        if (page == "home") header.addView(button("↻", false) { checkForOta() }.apply {
            textSize = 28f
            contentDescription = getString(R.string.ota_check)
        }, LinearLayout.LayoutParams(dp(64), dp(56)).apply { marginEnd = dp(10) })
        header.addView(button(if (page == "home") getString(R.string.car_home) else getString(R.string.back), false) {
            if (page == "home") startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
            else { if (page == "connection") markSetupCompleted(); page = "home"; render() }
        }, LinearLayout.LayoutParams(dp(130), dp(56)))
        content.addView(header)
        content.addView(label("fatihdonmezdev", 13, MUTED, true).apply {
            setPadding(dp(48), 0, 0, 0)
        })
        content.addView(space(24))
        when (page) {
            "connection" -> connectionSetup(content)
            "settings" -> settings(content)
            "about" -> about(content)
            else -> home(content)
        }
        setContentView(scroll)
        refreshStatus()
    }

    private fun home(content: LinearLayout) {
        val wide = resources.configuration.screenWidthDp >= 850
        val body = column()
        val left = column()
        left.addView(label(getString(R.string.your_phone_your_drive), 12, ACCENT, true).apply { letterSpacing = .16f })
        left.addView(label(getString(R.string.a_familiar_drive), if (wide) 42 else 36, TEXT, true).apply { setPadding(0, dp(12), 0, dp(10)) })
        left.addView(label(getString(R.string.your_maps_music_and_conversations_carplay_right_here_on_yo), 19, MUTED))
        val card = card()
        card.addView(label(getString(R.string.wireless_carplay), 12, ACCENT, true).apply { letterSpacing = .12f })
        status = label(getString(R.string.ready_when_you_are), 24, TEXT, true).apply { setPadding(0, dp(10), 0, dp(16)) }
        card.addView(status)
        connectButton = button(getString(R.string.connect_phone), true) {
            if (CarPlayBackgroundSession.hasSession()) openProjection()
            else connect(true)
        }
        card.addView(connectButton, matchButton())
        val connectionHint = when (AirPlayPersistence.loadWirelessHotspotMode(this)) {
            WirelessHotspotMode.MANUAL -> getString(R.string.wifi_only_hotspot_hint_manual)
            WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> getString(R.string.wifi_only_hotspot_hint_local)
            else -> getString(R.string.wifi_only_hotspot_hint_p2p)
        }
        card.addView(label(connectionHint, 15, MUTED).apply { setPadding(0, dp(14), 0, 0) })
        card.addView(label("${getString(R.string.bluetooth_phone_title)}: ${selectedPhoneLabel()}", 15, MUTED).apply { setPadding(0, dp(10), 0, 0) })
        card.addView(button(getString(R.string.choose_iphone_button), false) { choosePhone() }, matchButton(8, 56))
        card.addView(button(getString(R.string.start_car_hotspot), false) { triggerCarHotspot() }, matchButton(10, 56))
        if (carHotspotOff()) {
            card.addView(label(getString(R.string.msg_car_hotspot_off, AirPlayPersistence.loadManualHotspotSsid(this)), 15, WARNING).apply { setPadding(0, dp(14), 0, 0) })
            card.addView(button(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() }, matchButton(10, 56))
        }
        disconnectButton = button(getString(R.string.disconnect), false) {
            disconnectButton?.isEnabled = false
            CarPlayBackgroundSession.stop { runOnUiThread { refreshStatus() } }
        }.apply { visibility = View.GONE }
        card.addView(disconnectButton, matchButton(10, 56))
        val right = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_carplay)
            contentDescription = getString(R.string.carplay_icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val branding = column().apply {
            gravity = Gravity.CENTER
            addView(logo, LinearLayout.LayoutParams(dp(96), dp(96)))
        }
        right.addView(button(getString(R.string.connect_with_usb), false) { connect(false) }, matchButton())
        right.addView(label(getString(R.string.plug_your_iphone_into_a_usb_data_port_allow_carplay_when_y), 14, MUTED).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(10), dp(8), dp(24)) })
        right.addView(button(getString(R.string.settings), false) { page = "settings"; render() }, matchButton())
        right.addView(label(getString(R.string.make_diplay_feel_right_for_your_car), 14, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(24)) })
        right.addView(label("${getString(R.string.home_public_preview)}${version()}", 12, MUTED).apply { letterSpacing = .08f })
        if (wide) {
            // Both rows share column widths. The USB button starts at the wireless
            // card's top edge, independently of hero wrapping or font scaling.
            fun columns(first: View, second: View, stretchSecond: Boolean = false) = row().apply {
                gravity = Gravity.TOP
                addView(first, LinearLayout.LayoutParams(0, -2, 1.6f))
                addView(space(40), LinearLayout.LayoutParams(dp(40), 1))
                addView(second, LinearLayout.LayoutParams(0, if (stretchSecond) -1 else -2, 1f))
            }
            body.addView(columns(left, branding, true))
            body.addView(space(26))
            body.addView(columns(card, right))
        } else {
            body.addView(left)
            body.addView(space(26))
            body.addView(card)
            body.addView(space(26))
            body.addView(branding)
            body.addView(space(24))
            body.addView(right)
        }
        setupError?.let { body.addView(label(it, 16, WARNING).apply { setPadding(0, dp(16), 0, 0) }) }
        content.addView(body)
    }

    private fun settings(content: LinearLayout) {
        content.addView(label(getString(R.string.your_drive_your_way), 34, TEXT, true))
        content.addView(label(getString(R.string.apply_reconnects_carplay_for_size_resolution_music_buffer), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
        section(content, getString(R.string.connection_setup), R.drawable.ic_dp_connection) { card ->
            card.addView(label(getString(R.string.choose_how_to_connect_follow_the_setup_steps_and_save_your), 16, MUTED))
            card.addView(button(getString(R.string.open_connection_setup), false) { page = "connection"; render() }, matchButton(12, 60))
        }
        section(content, getString(R.string.diagnostics), R.drawable.ic_dp_diagnostics) { card ->
            exportButton = button(if (exportInProgress) getString(R.string.saving_report) else getString(R.string.save_diagnostic_report), false) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) exportDiagnostics()
                else chooseReportDestination()
            }.apply { isEnabled = !exportInProgress }
            card.addView(exportButton, matchButton(10, 60))
            card.addView(button(getString(R.string.choose_save_location), false) { chooseReportDestination() }, matchButton(10, 60))
            val destination = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) getString(R.string.reports_save_to_downloads_diplay) else getString(R.string.choose_where_to_save_your_report)
            card.addView(label(destination + getString(R.string.nothing_is_sent_automatically_protocol_payloads_and_creden), 14, MUTED).apply { setPadding(0, dp(12), 0, 0) })
        }
        section(content, getString(R.string.automatic_connection), R.drawable.ic_dp_automation) { card ->
            toggle(card, getString(R.string.connect_when_diplay_opens), getString(R.string.wifi_only_auto_connect_desc), DiPlayPreferences.autoConnect(this)) { DiPlayPreferences.saveAutoConnect(this, it) }
            toggle(card, getString(R.string.open_after_the_car_starts), getString(R.string.availability_depends_on_your_head_unit_s_startup_settings), AirPlayPersistence.loadAutoStartOnBoot(this)) { AirPlayPersistence.saveAutoStartOnBoot(this, it) }
        }
        section(content, getString(R.string.display_and_performance), R.drawable.ic_dp_display) { card ->
            carPlaySizeControl(card)
            choice(card, getString(R.string.resolution), listOf(getString(R.string.resolution_native), getString(R.string.s_80_lighter_load), getString(R.string.s_60_lightest_load)), listOf(10, 8, 6).indexOf(AirPlayPersistence.loadDisplayScaleTenths(this)).coerceAtLeast(0)) { AirPlayPersistence.saveDisplayScaleTenths(this, listOf(10, 8, 6)[it]) }
            val bufferPresets = com.shilapi.xcertplay.media.MediaAudioBuffer.presets
            choice(card, getString(R.string.music_buffer), listOf(getString(R.string.s_300_ms_default), getString(R.string.s_500_ms), getString(R.string.s_1000_ms_most_stable)),
                bufferPresets.indexOf(AirPlayPersistence.loadMediaBufferMillis(this)).coerceAtLeast(0)) {
                AirPlayPersistence.saveMediaBufferMillis(this, bufferPresets[it])
            }
            choice(card, getString(R.string.frame_rate), listOf(getString(R.string.s_30_fps_lighter_load), getString(R.string.s_60_fps_smoother_motion)), if (AirPlayPersistence.loadFps(this) == 60) 1 else 0) { AirPlayPersistence.saveFps(this, if (it == 1) 60 else 30) }
            toggle(card, getString(R.string.efficient_video), getString(R.string.use_hevc_leave_off_for_the_widest_head_unit_compatibility), AirPlayPersistence.loadHevcEnabled(this)) { AirPlayPersistence.saveHevcEnabled(this, it) }
            toggle(card, getString(R.string.right_hand_drive), getString(R.string.place_carplay_s_controls_closer_to_the_driver), AirPlayPersistence.loadRightHandDrive(this)) { AirPlayPersistence.saveRightHandDrive(this, it) }
            toggle(card, getString(R.string.full_screen), getString(R.string.hide_the_car_s_system_bars_while_carplay_is_open), AirPlayPersistence.loadHideTopBar(this) && AirPlayPersistence.loadHideBottomBar(this)) {
                AirPlayPersistence.saveHideTopBar(this, it); AirPlayPersistence.saveHideBottomBar(this, it)
            }
        }
        section(content, getString(R.string.audio_routing)) { card ->
            toggle(card, getString(R.string.contrib_audio_home_toggle_audio_focus), getString(R.string.contrib_audio_home_toggle_audio_focus_desc), AirPlayPersistence.loadAudioFocusEnabled(this)) { AirPlayPersistence.saveAudioFocusEnabled(this, it) }
            if (resources.getBoolean(R.bool.config_advanced_audio_channel_mapping)) {
                toggle(card, getString(R.string.advanced_audio_channel_mapping),
                    getString(R.string.use_usage_content_type_routing_instead_of_stream_type),
                    AirPlayPersistence.loadAdvancedAudioChannelMapping(this)) {
                    AirPlayPersistence.saveAdvancedAudioChannelMapping(this, it)
                }
            }
            mediaChannelControl(card)
            navigationChannelControl(card)
        }
        section(content, getString(R.string.location), R.drawable.ic_dp_navigation) { card ->
            toggle(card, getString(R.string.report_location_to_iphone),
                getString(R.string.sends_precise_android_location_as_carplay_gps_data_when_th),
                AirPlayPersistence.loadLocationReportingEnabled(this)) {
                AirPlayPersistence.saveLocationReportingEnabled(this, it)
                if (it && !hasPreciseLocation()) {
                    locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                } else {
                    reconnectForLocation()
                }
            }
        }
        if (com.shilapi.xcertplay.vehicle.VehicleIntegration.isMg4(this)) section(content, getString(R.string.mg4_vehicle), R.drawable.ic_dp_navigation) { card ->
            toggle(card, getString(R.string.car_battery_for_the_iphone),
                getString(R.string.mg4_battery_for_the_iphone_description),
                BydOutputSettings.batteryToIphone(this)) {
                BydOutputSettings.setBatteryToIphone(this, it)
                if (it) com.shilapi.xcertplay.vehicle.Mg4Vehicle.start(applicationContext)
                if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
            }
            val connectors = EvChargingConnectors.entries
            choice(card, getString(R.string.charging_connectors), connectors.map { it.localizedLabel(this) },
                connectors.indexOf(BydOutputSettings.chargingConnectors(this))) {
                BydOutputSettings.setChargingConnectors(this, connectors[it])
            }
            val lowCharge = BydOutputSettings.lowChargePresets
            choice(card, getString(R.string.low_charge_warning), lowCharge.map {
                    getString(if (it == BydOutputSettings.DEFAULT_LOW_CHARGE_PERCENT) R.string.percent_default else R.string.percent_value, it)
                }, lowCharge.indexOf(BydOutputSettings.lowChargePercent(this)).coerceAtLeast(0), reconnects = false) {
                BydOutputSettings.setLowChargePercent(this, lowCharge[it])
            }
            toggle(card, getString(R.string.abrp_live_telemetry),
                getString(R.string.abrp_live_telemetry_description),
                com.shilapi.xcertplay.vehicle.AbrpSettings.enabled(this)) { enabled ->
                if (enabled && !com.shilapi.xcertplay.vehicle.AbrpSettings.configured(this)) {
                    showAbrpCredentialsDialog()
                } else {
                    com.shilapi.xcertplay.vehicle.AbrpSettings.setEnabled(this, enabled)
                    if (enabled && CarPlayBackgroundSession.hasSession()) {
                        com.shilapi.xcertplay.vehicle.AbrpUploader.start(this)
                    } else if (!enabled) {
                        com.shilapi.xcertplay.vehicle.AbrpUploader.stop()
                    }
                }
            }
            card.addView(button(
                getString(
                    if (com.shilapi.xcertplay.vehicle.AbrpSettings.configured(this)) {
                        R.string.abrp_credentials_configured
                    } else {
                        R.string.abrp_credentials_not_configured
                    },
                ),
                false,
            ) { showAbrpCredentialsDialog() }, matchButton(10, 56))
            toggle(card, getString(R.string.video_while_parked),
                getString(R.string.mg4_video_while_parked_description),
                BydOutputSettings.videoWhileParked(this)) {
                BydOutputSettings.setVideoWhileParked(this, it)
                if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
            }
        }
        if (!com.shilapi.xcertplay.vehicle.VehicleIntegration.isMg4(this) &&
            com.shilapi.xcertplay.hud.BydOutputSettings.available(this)
        ) section(content, getString(R.string.byd_navigation), R.drawable.ic_dp_navigation) { card ->
            toggle(card, getString(R.string.navigation_on_hud_and_instrument_cluster),
                getString(R.string.show_phone_navigation_arrows_distance_and_street_names_on),
                com.shilapi.xcertplay.hud.BydOutputSettings.enabled(this)) { com.shilapi.xcertplay.hud.BydOutputSettings.setEnabled(this, it) }
            if (ClusterMapPresentation.findDisplay(this) != null) {
                toggle(card, getString(R.string.carplay_map_on_instrument_cluster_experimental),
                    getString(R.string.shows_the_iphone_s_cluster_map_on_the_instrument_cluster_c),
                    AirPlayPersistence.loadClusterMapEnabled(this)) {
                    AirPlayPersistence.saveClusterMapEnabled(this, it)
                    reconnectForClusterMap()
                }
                if (DiLink51ClusterLayout.supported()) {
                    val automatic = DiLink51ClusterLayout.automatic(this)
                    toggle(card, getString(R.string.follow_instrument_theme_and_map_card),
                        getString(R.string.show_the_side_map_only_when_its_card_is_open_and_switch_to), automatic) {
                        DiLink51ClusterLayout.saveAutomatic(this, it)
                        render()
                        reconnectForClusterMap()
                    }
                    val allowed = DiLink51ClusterMonitor.hasAccess(this)
                    card.addView(label(if (allowed) getString(R.string.usage_access_enabled)
                        else getString(R.string.usage_access_setup_needed_for_automatic_mode), 14, if (allowed) MUTED else WARNING))
                    card.addView(button(getString(R.string.automatic_map_setup_adb), false) { showClusterAccessSetup() }, matchButton(10, 56))
                    if (!automatic) {
                        val themes = DiLink51ClusterLayout.Theme.entries
                        choice(card, getString(R.string.instrument_theme), themes.map { it.localizedLabel(this) }, themes.indexOf(DiLink51ClusterLayout.theme(this))) {
                            DiLink51ClusterLayout.saveTheme(this, themes[it])
                            reconnectForClusterMap()
                        }
                        card.addView(label(getString(R.string.manual_mode_match_the_cluster_theme_here_the_map_cannot_fo), 14, MUTED))
                    }
                    val contrasts = DiLink51ClusterLayout.Contrast.entries
                    choice(card, getString(R.string.instrument_contrast), contrasts.map { it.localizedLabel(this) }, contrasts.indexOf(DiLink51ClusterLayout.contrast(this))) {
                        DiLink51ClusterLayout.saveContrast(this, contrasts[it])
                        reconnectForClusterMap()
                    }
                } else {
                    val sizes = CarPlayClusterDisplay.scalePresets
                    val contents = CarPlayClusterDisplay.Content.entries
                    val content = AirPlayPersistence.loadClusterContent(this)
                    choice(card, getString(R.string.dashboard_shows), listOf(
                        getString(R.string.dashboard_content_map),
                        getString(R.string.dashboard_content_turn_card),
                        getString(R.string.dashboard_content_map_with_turn_card),
                    ), contents.indexOf(content)) {
                        AirPlayPersistence.saveClusterContent(this, contents[it])
                        render()
                    }
                    // Both contents share the same safe area and position controls.
                    val turnCard = content == CarPlayClusterDisplay.Content.TURN_CARD
                    choice(card, getString(if (turnCard) R.string.turn_card_size else R.string.cluster_map_size),
                        listOf(getString(R.string.cluster_size_standard), getString(R.string.cluster_size_larger), getString(R.string.cluster_size_largest)),
                        sizes.indexOf(AirPlayPersistence.loadClusterMapScalePercent(this)).coerceAtLeast(0)) {
                        AirPlayPersistence.saveClusterMapScalePercent(this, sizes[it])
                    }
                    val across = CarPlayClusterDisplay.horizontalSteps.toList()
                    choice(card, getString(if (turnCard) R.string.turn_card_horizontal else R.string.car_marker_horizontal), across.map { markerStepLabel(it, getString(R.string.marker_left), getString(R.string.marker_right)) },
                        across.indexOf(AirPlayPersistence.loadClusterMarkerHorizontalStep(this)).coerceAtLeast(0)) {
                        AirPlayPersistence.saveClusterMarkerHorizontalStep(this, across[it])
                    }
                    val upDown = CarPlayClusterDisplay.verticalSteps.toList()
                    choice(card, getString(if (turnCard) R.string.turn_card_vertical else R.string.car_marker_vertical), upDown.map { markerStepLabel(it, getString(R.string.marker_up), getString(R.string.marker_down)) },
                        upDown.indexOf(AirPlayPersistence.loadClusterMarkerVerticalStep(this)).coerceAtLeast(0)) {
                        AirPlayPersistence.saveClusterMarkerVerticalStep(this, upDown[it])
                    }
                    card.addView(button(getString(if (turnCard) R.string.reset_turn_card_to_centre else R.string.reset_car_marker_to_centre), false) {
                        AirPlayPersistence.saveClusterMarkerHorizontalStep(this, 0)
                        AirPlayPersistence.saveClusterMarkerVerticalStep(this, 0)
                        render()
                        reconnectForClusterMap()
                    }, matchButton(10, 56))
                    toggle(card, getString(R.string.dashboard_map_only_in_small_and_full_navi),
                        getString(R.string.dashboard_map_only_in_small_and_full_navi_description),
                        BydOutputSettings.clusterStreamPause(this)) {
                        BydOutputSettings.setClusterStreamPause(this, it)
                        if (it) checkAdbAccess(mayAsk = true)
                    }
                }
            }
            toggle(card, getString(R.string.car_battery_for_the_iphone),
                getString(R.string.car_battery_for_the_iphone_description),
                BydOutputSettings.batteryToIphone(this)) {
                BydOutputSettings.setBatteryToIphone(this, it)
                if (it) {
                    checkAdbAccess(mayAsk = true, reconnectWhenReady = CarPlayBackgroundSession.hasSession())
                } else if (CarPlayBackgroundSession.hasSession()) {
                    connect(AirPlayPersistence.loadWirelessEnabled(this))
                }
            }
            val connectors = EvChargingConnectors.entries
            choice(card, getString(R.string.charging_connectors), connectors.map { it.localizedLabel(this) },
                connectors.indexOf(BydOutputSettings.chargingConnectors(this))) {
                BydOutputSettings.setChargingConnectors(this, connectors[it])
            }
            val lowCharge = BydOutputSettings.lowChargePresets
            choice(card, getString(R.string.low_charge_warning), lowCharge.map {
                    getString(if (it == BydOutputSettings.DEFAULT_LOW_CHARGE_PERCENT) R.string.percent_default else R.string.percent_value, it)
                },
                lowCharge.indexOf(BydOutputSettings.lowChargePercent(this)).coerceAtLeast(0), reconnects = false) {
                BydOutputSettings.setLowChargePercent(this, lowCharge[it])
            }
            toggle(card, getString(R.string.wheel_speed_for_tunnels),
                getString(R.string.wheel_speed_for_tunnels_description),
                BydOutputSettings.wheelSpeedToIphone(this)) {
                BydOutputSettings.setWheelSpeedToIphone(this, it)
                if (it) checkAdbAccess(mayAsk = true)
                if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
            }
            toggle(card, getString(R.string.video_while_parked),
                getString(R.string.video_while_parked_description),
                BydOutputSettings.videoWhileParked(this)) {
                BydOutputSettings.setVideoWhileParked(this, it)
                if (it) checkAdbAccess(mayAsk = true)
                if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
            }
            adbStatus = label("", 14, MUTED).also { status ->
                card.addView(status)
            }
            if (BydOutputSettings.clusterStreamPause(this) || BydOutputSettings.batteryToIphone(this) ||
                BydOutputSettings.wheelSpeedToIphone(this) || BydOutputSettings.videoWhileParked(this))
                checkAdbAccess(mayAsk = false)
            card.addView(button(getString(R.string.check_adb_access), false) { checkAdbAccess(mayAsk = true) }, matchButton(10, 56))
            card.addView(button(getString(R.string.apply_and_reconnect), false) {
                if (BydOutputSettings.batteryToIphone(this)) {
                    checkAdbAccess(mayAsk = true, reconnectWhenReady = true)
                } else {
                    connect(AirPlayPersistence.loadWirelessEnabled(this))
                }
            }, matchButton(10, 56))
        }
        section(content, getString(R.string.permissions_and_connection_help), R.drawable.ic_dp_permissions) { card ->
            card.addView(label(getString(R.string.nearby_devices_connects_your_iphone_microphone_enables_sir), 16, MUTED))
            card.addView(button(getString(R.string.app_permissions), false) { openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }, matchButton(16, 60))
            card.addView(button(getString(R.string.bluetooth_settings), false) { openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }, matchButton(10, 60))
            card.addView(button(getString(R.string.wireless_connection_help), false) { wirelessHelp() }, matchButton(10, 60))
        }
        section(content, getString(R.string.about), R.drawable.ic_dp_about) { card ->
            card.addView(button(getString(R.string.about_diplay), false) { page = "about"; render() }, matchButton(0, 60))
        }
        languageSettings(content)
    }

    private fun about(content: LinearLayout) {
        content.addView(label(getString(R.string.diplay), 40, TEXT, true))
        content.addView(label(getString(R.string.carplay_at_home_in_your_car), 20, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
        section(content, "${getString(R.string.about_public_preview_prefix)}${version()}") { card ->
            card.addView(label(getString(R.string.an_independent_carplay_receiver_for_android_head_units_wir), 17, TEXT))
        }
        section(content, getString(R.string.ota_title)) { card ->
            val otaStatus = label(getString(R.string.ota_not_checked), 15, MUTED)
            val otaButton = button(getString(R.string.ota_check), false) { }
            otaButton.setOnClickListener {
                otaButton.isEnabled = false
                otaStatus.text = getString(R.string.ota_checking)
                OtaUpdater.check(this) { result ->
                    otaButton.isEnabled = true
                    result.fold(
                        onSuccess = { release ->
                            if (release == null) {
                                otaStatus.text = getString(R.string.ota_up_to_date)
                            } else {
                                otaStatus.text = getString(R.string.ota_available, release.version)
                                AlertDialog.Builder(this)
                                    .setTitle(getString(R.string.ota_title))
                                    .setMessage(getString(R.string.ota_download_prompt, release.version))
                                    .setPositiveButton(getString(R.string.ota_download)) { _, _ ->
                                        OtaUpdater.downloadAndInstall(this, release) { message -> otaStatus.text = message }
                                    }
                                    .setNegativeButton(getString(R.string.cancel), null)
                                    .show()
                            }
                        },
                        onFailure = { otaStatus.text = getString(R.string.ota_failed, it.javaClass.simpleName) },
                    )
                }
            }
            card.addView(otaStatus)
            card.addView(otaButton, matchButton(10, 60))
        }
        section(content, getString(R.string.made_possible_by_open_source)) { card ->
            card.addView(label(getString(R.string.receiver_based_on_xcertplay_licensed_under_gpl_3_0_diplay), 16, MUTED))
        }
    }

    /**
     * Startup check. Silent unless an update is waiting: a toast on every launch saying the
     * app is current would be noise, and a failed check usually just means no network yet.
     */
    private fun checkForOtaOnStartup() {
        OtaUpdater.check(this) { result ->
            if (isFinishing || isDestroyed) return@check
            val release = result.getOrNull() ?: return@check
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.ota_title))
                .setMessage(getString(R.string.ota_download_prompt, release.version))
                .setPositiveButton(getString(R.string.ota_download)) { _, _ -> showOtaProgress(release) }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }
    }

    private fun checkForOta() {
        toast(getString(R.string.ota_checking))
        OtaUpdater.check(this) { result ->
            result.fold(
                onSuccess = { release ->
                    if (release == null) toast(getString(R.string.ota_up_to_date))
                    else AlertDialog.Builder(this)
                        .setTitle(getString(R.string.ota_title))
                        .setMessage(getString(R.string.ota_download_prompt, release.version))
                        .setPositiveButton(getString(R.string.ota_download)) { _, _ ->
                            showOtaProgress(release)
                        }
                        .setNegativeButton(getString(R.string.cancel), null)
                        .show()
                },
                onFailure = { toast(getString(R.string.ota_failed, it.javaClass.simpleName)) },
            )
        }
    }

    private fun showOtaProgress(release: OtaUpdater.Release) {
        val statusText = label(getString(R.string.ota_checking), 17, TEXT)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val body = column().apply {
            setPadding(dp(28), dp(20), dp(28), dp(12))
            addView(statusText)
            addView(progress, LinearLayout.LayoutParams(-1, dp(16)).apply { topMargin = dp(20) })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.ota_title))
            .setView(body)
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.show()
        OtaUpdater.downloadAndInstall(this, release) { message ->
            if (!dialog.isShowing) return@downloadAndInstall
            statusText.text = message
            Regex("(\\d+)%").find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                progress.isIndeterminate = false
                progress.progress = it
            }
        }
    }

    private var startupAssistGeneration = 0
    private var autoBluetoothWanted = false
    private var lastBluetoothAttemptAt = 0L
    private var lastWifiDisableAt = 0L
    private var lastHotspotAttemptAt = 0L
    private var wifiDisableAttempts = 0
    private var hotspotAttempts = 0

    /** Keeps trying for the first 3 minutes after opening: car Bluetooth on, Wi-Fi off, hotspot on. */
    private fun startStartupRadioAssist() {
        val generation = ++startupAssistGeneration
        autoBluetoothWanted = true
        lastBluetoothAttemptAt = 0L
        lastWifiDisableAt = 0L
        lastHotspotAttemptAt = 0L
        wifiDisableAttempts = 0
        hotspotAttempts = 0
        val deadline = System.currentTimeMillis() + STARTUP_RADIO_RETRY_MS
        val attempt = object : Runnable {
            override fun run() {
                if (generation != startupAssistGeneration || isFinishing || isDestroyed) return
                ensureCarRadiosOn()
                if (System.currentTimeMillis() < deadline) handler.postDelayed(this, STARTUP_RADIO_INTERVAL_MS)
                else android.util.Log.i("DiPlaySetup", "Startup radio assist finished")
            }
        }
        handler.post(attempt)
    }

    private fun ensureCarRadiosOn() {
        val now = System.currentTimeMillis()
        val sessionActive = CarPlayBackgroundSession.hasSession()
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter != null && !adapter.isEnabled && autoBluetoothWanted && !sessionActive &&
            now - lastBluetoothAttemptAt >= RADIO_ACTION_COOLDOWN_MS
        ) {
            lastBluetoothAttemptAt = now
            val result = runCatching { enableBluetoothAdapter(adapter) }.getOrElse { false }
            android.util.Log.i("DiPlaySetup", "Auto Bluetooth enable requested result=$result")
        }
        // Touch Wi-Fi / tethering only outside an active CarPlay session and never more than
        // once per cooldown: rapid Wi-Fi off/on or SoftAP retries can kill wpa_supplicant and
        // deadlock the Android 9 Wi-Fi stack (watchdog then restarts the framework).
        if (sessionActive) return
        val manualHotspot = AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL
        if (!manualHotspot) return
        val hotspotOn = com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(this) != false
        // Try enabling the car hotspot at most twice per launch (immediately, then once
        // more after 30 s). Never touch Wi-Fi STA.
        if (hotspotAttempts == 0) {
            hotspotAttempts = 1
            val accepted = CarHotspotController.enable(applicationContext)
            android.util.Log.i("DiPlaySetup", "Auto car hotspot enable attempt=1 accepted=$accepted")
            for (delayMs in longArrayOf(1_500L, 3_000L, 6_000L)) {
                handler.postDelayed({
                    if (!isFinishing && !isDestroyed && page == "home") render()
                }, delayMs)
            }
            handler.postDelayed({
                if (!isFinishing && !isDestroyed && !sessionActive && hotspotAttempts == 1 &&
                    com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(this) == false
                ) {
                    hotspotAttempts = 2
                    val retry = CarHotspotController.enable(applicationContext)
                    android.util.Log.i("DiPlaySetup", "Auto car hotspot enable attempt=2 accepted=$retry")
                    handler.postDelayed({
                        if (!isFinishing && !isDestroyed && page == "home") render()
                    }, 1_500L)
                }
            }, 30_000L)
        }
    }

    @Suppress("DEPRECATION")
    private fun enableBluetoothAdapter(adapter: android.bluetooth.BluetoothAdapter): Boolean = adapter.enable()

    private fun triggerCarHotspot() {
        val accepted = CarHotspotController.enable(applicationContext)
        toast(getString(if (accepted) R.string.hotspot_start_requested else R.string.hotspot_start_failed))
        handler.postDelayed({
            if (!isFinishing && !isDestroyed && page == "home") render()
        }, 1_500)
    }

    private fun carHotspotOff(): Boolean =
        AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(this) == false

    private fun carHotspotOffDialog() {
        AlertDialog.Builder(this).setTitle(getString(R.string.car_hotspot_is_off))
            .setMessage(getString(R.string.msg_car_hotspot_connect, AirPlayPersistence.loadManualHotspotSsid(this)))
            .setPositiveButton(getString(R.string.open_car_settings)) { _, _ -> openCarWifiSettings() }
            .setNeutralButton(getString(R.string.connect)) { _, _ -> connect(true) }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    // BYD maps the AOSP tether action to its own hotspot screen; other firmware falls back to Wi-Fi settings.
    // BYD shows that screen as a dialog and closes it unless its own settings or the car home screen is on top,
    // so the home screen goes first.
    private fun openCarWifiSettings() {
        val hotspot = Intent("com.android.settings.WIFI_TETHER_SETTINGS")
        val target = packageManager.resolveActivity(hotspot, 0)?.activityInfo?.packageName
        if (target == null) {
            openSystem(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            return
        }
        if (target == "com.byd.carsettings") {
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        }
        if (runCatching { startActivity(hotspot) }.isSuccess) return
        openSystem(Intent(Settings.ACTION_WIRELESS_SETTINGS))
    }

    private fun openCarClientWifiSettings() {
        val wifi = Intent(Settings.ACTION_WIFI_SETTINGS)
        if (packageManager.resolveActivity(wifi, 0)?.activityInfo?.packageName == "com.byd.carsettings") {
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        }
        openSystem(wifi)
    }

    private fun markSetupCompleted() {
        DiPlayPreferences.markSetupCompleted(this)
    }

    private fun connectionSetup(content: LinearLayout) {
        val totalSteps = 4
        val step = setupStep.coerceIn(1, totalSteps)
        setupStep = step
        val mode = if (pendingCarHotspotSetup) WirelessHotspotMode.MANUAL else AirPlayPersistence.loadWirelessHotspotMode(this)
        val currentLang = AppLocale.preference(this)

        // Progress indicator
        content.addView(label(getString(R.string.setup_step_of, step, totalSteps), 13, ACCENT, true).apply {
            letterSpacing = .12f
        })
        val barRow = row().apply { setPadding(0, dp(8), 0, dp(20)) }
        for (i in 1..totalSteps) {
            val bar = View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(if (i <= step) ACCENT else Color.parseColor("#33FFFFFF"))
                }
            }
            barRow.addView(bar, LinearLayout.LayoutParams(0, dp(6), 1f).apply {
                if (i > 1) marginStart = dp(8)
            })
        }
        content.addView(barRow)

        when (step) {
            1 -> {
                content.addView(label(getString(R.string.setup_title_language), 34, TEXT, true))
                content.addView(label(getString(R.string.setup_subtitle_language), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
                val langCard = card()
                val languages = listOf(AppLocale.ENGLISH to getString(R.string.setup_lang_en), AppLocale.TURKISH to getString(R.string.setup_lang_tr))
                languages.forEachIndexed { index, (code, title) ->
                    val selected = currentLang == code || (currentLang !in AppLocale.SETUP_LANGUAGES && code == AppLocale.ENGLISH)
                    langCard.addView(button("${if (selected) "✓  " else ""}$title", selected) {
                        if (code != AppLocale.preference(this)) {
                            AppLocale.save(this, code)
                            if (Build.VERSION.SDK_INT < 33) recreate()
                        } else {
                            render()
                        }
                    }, matchButton(if (index == 0) 0 else 12, 68))
                }
                content.addView(langCard)
                content.addView(space(20))
                content.addView(button(getString(R.string.setup_next), true) {
                    if (AppLocale.preference(this) !in AppLocale.SETUP_LANGUAGES) {
                        AppLocale.save(this, AppLocale.ENGLISH)
                    }
                    setupStep = 2
                    render()
                }, matchButton(0, 64))
            }
            2 -> {
                content.addView(label(getString(R.string.setup_title_connection), 34, TEXT, true))
                content.addView(label(getString(R.string.setup_subtitle_connection), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
                val card = card()
                val modes = listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.WIFI_P2P)
                val titles = listOf(getString(R.string.built_in_car_hotspot), getString(R.string.wifi_direct))
                val descriptions = listOf(
                    getString(R.string.hotspot_mode_manual_desc),
                    getString(R.string.hotspot_mode_p2p_desc)
                )
                modes.forEachIndexed { index, candidate ->
                    card.addView(button("${if (mode == candidate) "✓  " else ""}${titles[index]}", mode == candidate) {
                        if (candidate == WirelessHotspotMode.MANUAL) {
                            pendingCarHotspotSetup = true
                            render()
                        } else {
                            pendingCarHotspotSetup = false
                            applyWirelessLink(candidate)
                        }
                    }, matchButton(if (index == 0) 0 else 12, 64))
                    card.addView(label(descriptions[index], 15, MUTED).apply { setPadding(0, dp(6), 0, dp(12)) })
                }
                content.addView(card)
                content.addView(space(16))
                val btCard = card()
                btCard.addView(label(getString(R.string.setup_bluetooth_title), 20, TEXT, true))
                btCard.addView(label(getString(R.string.setup_bluetooth_body), 15, MUTED).apply { setPadding(0, dp(8), 0, 0) })
                btCard.addView(label(selectedPhoneLabel(), 15, MUTED).apply { setPadding(0, dp(10), 0, 0) })
                btCard.addView(button(getString(R.string.choose_iphone_button), false) { choosePhone() }, matchButton(10, 56))
                content.addView(btCard)
                content.addView(space(20))
                val nav = row()
                nav.addView(button(getString(R.string.setup_back), false) { setupStep = 1; render() }, LinearLayout.LayoutParams(0, dp(60), 1f))
                nav.addView(space(12), LinearLayout.LayoutParams(dp(12), 1))
                nav.addView(button(getString(R.string.setup_next), true) { setupStep = 3; render() }, LinearLayout.LayoutParams(0, dp(60), 1f))
                content.addView(nav)
            }
            3 -> {
                content.addView(label(getString(R.string.setup_title_hotspot), 34, TEXT, true))
                val subtitle = if (mode == WirelessHotspotMode.MANUAL) R.string.setup_subtitle_hotspot_manual else R.string.setup_subtitle_hotspot_p2p
                content.addView(label(getString(subtitle), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
                val card = card()
                if (mode == WirelessHotspotMode.MANUAL) {
                    card.addView(label(getString(R.string.wifi_only_hotspot_setup_steps), 16, MUTED).apply { setPadding(0, 0, 0, dp(16)) })
                    card.addView(button(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() }, matchButton(0, 60))
                    card.addView(button(
                        if (pendingCarHotspotSetup || storedSsid().isBlank()) getString(R.string.save_hotspot_details_and_use_this_mode)
                        else "${getString(R.string.edit_saved_hotspot_prefix)}${storedSsid()}",
                        false
                    ) {
                        askHotspotCredentials { ssid, password ->
                            saveHotspotCredentials(ssid, password)
                            pendingCarHotspotSetup = false
                            applyWirelessLink(WirelessHotspotMode.MANUAL)
                        }
                    }, matchButton(12, 60))
                    val savedText = when {
                        pendingCarHotspotSetup || storedSsid().isBlank() -> getString(R.string.setup_hotspot_not_saved)
                        carHotspotOff() -> getString(R.string.hotspot_details_off)
                        else -> getString(R.string.hotspot_details_saved)
                    }
                    card.addView(label(savedText, 15, if (pendingCarHotspotSetup || storedSsid().isBlank() || carHotspotOff()) WARNING else MUTED).apply {
                        setPadding(0, dp(12), 0, 0)
                    })
                } else {
                    card.addView(label(getString(R.string.turn_the_car_s_wi_fi_switch_on_allow_location_nearby_devic), 16, MUTED))
                    card.addView(button(getString(R.string.open_car_wi_fi_settings), false) { openCarClientWifiSettings() }, matchButton(12, 60))
                }
                card.addView(button(getString(R.string.review_app_permissions), false) {
                    openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }, matchButton(12, 60))
                content.addView(card)
                content.addView(space(20))
                val nav = row()
                nav.addView(button(getString(R.string.setup_back), false) { setupStep = 2; render() }, LinearLayout.LayoutParams(0, dp(60), 1f))
                nav.addView(space(12), LinearLayout.LayoutParams(dp(12), 1))
                nav.addView(button(getString(R.string.setup_next), true) { setupStep = 4; render() }, LinearLayout.LayoutParams(0, dp(60), 1f))
                content.addView(nav)
            }
            else -> {
                content.addView(label(getString(R.string.setup_title_connect), 34, TEXT, true))
                content.addView(label(getString(R.string.setup_subtitle_connect), 17, MUTED).apply { setPadding(0, dp(8), 0, dp(24)) })
                val card = card()
                val methodLabel = if (mode == WirelessHotspotMode.MANUAL) getString(R.string.built_in_car_hotspot) else getString(R.string.wifi_direct)
                val hotspotLabel = if (mode == WirelessHotspotMode.MANUAL) {
                    storedSsid().ifBlank { getString(R.string.setup_hotspot_not_saved) }
                } else {
                    getString(R.string.wifi_direct)
                }
                card.addView(label("${getString(R.string.setup_summary_language)}: ${AppLocale.displayName(this, currentLang)}", 17, TEXT).apply { setPadding(0, 0, 0, dp(10)) })
                card.addView(label("${getString(R.string.setup_summary_method)}: $methodLabel", 17, TEXT).apply { setPadding(0, 0, 0, dp(10)) })
                card.addView(label("${getString(R.string.setup_summary_hotspot)}: $hotspotLabel", 17, TEXT).apply { setPadding(0, 0, 0, dp(10)) })
                card.addView(label("${getString(R.string.setup_summary_bluetooth)}: ${getString(R.string.setup_summary_bluetooth_value)}", 17, TEXT).apply { setPadding(0, 0, 0, dp(18)) })
                card.addView(button(getString(R.string.connect_phone), true) {
                    markSetupCompleted()
                    page = "home"
                    connect(true)
                }, matchButton(0, 64))
                card.addView(button(getString(R.string.setup_skip_to_home), false) {
                    markSetupCompleted()
                    page = "home"
                    render()
                }, matchButton(12, 60))
                content.addView(card)
                content.addView(space(20))
                content.addView(button(getString(R.string.setup_back), false) { setupStep = 3; render() }, matchButton(0, 60))
            }
        }
    }

    private fun wirelessLinkControls(parent: LinearLayout) {
        val mode = if (pendingCarHotspotSetup) WirelessHotspotMode.MANUAL else AirPlayPersistence.loadWirelessHotspotMode(this)
        val modes = listOf(WirelessHotspotMode.MANUAL, WirelessHotspotMode.WIFI_P2P)
        val titles = listOf(getString(R.string.built_in_car_hotspot), getString(R.string.wifi_direct))
        val descriptions = listOf(
            getString(R.string.hotspot_mode_manual_desc),
            getString(R.string.hotspot_mode_p2p_desc)
        )
        val wide = resources.configuration.screenWidthDp >= 850
        val choices = if (wide) row().apply { gravity = Gravity.TOP } else column()
        parent.addView(choices)
        modes.forEachIndexed { index, candidate ->
            val option = column()
            choices.addView(option, if (wide) LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = dp(16)
            } else LinearLayout.LayoutParams(-1, -2))
            option.addView(button("${if (mode == candidate) "✓  " else ""}${titles[index]}", mode == candidate) {
                if (candidate == WirelessHotspotMode.MANUAL) {
                    pendingCarHotspotSetup = true
                    render()
                } else {
                    pendingCarHotspotSetup = false
                    applyWirelessLink(candidate)
                }
            }, matchButton(12, 60))
            option.addView(label(descriptions[index], 15, MUTED).apply { setPadding(0, dp(6), 0, dp(12)) })
        }
        if (mode == WirelessHotspotMode.MANUAL) {
            parent.addView(label(getString(R.string.hotspot_setup), 22, TEXT, true))
            parent.addView(label(getString(R.string.wifi_only_hotspot_setup_steps), 16, MUTED).apply { setPadding(0, dp(8), 0, dp(12)) })
            parent.addView(button(getString(R.string.open_car_hotspot_settings), false) { openCarWifiSettings() }, matchButton(0, 60))
            parent.addView(button(if (pendingCarHotspotSetup) getString(R.string.save_hotspot_details_and_use_this_mode) else "${getString(R.string.edit_saved_hotspot_prefix)}${storedSsid()}", false) {
                askHotspotCredentials { ssid, password ->
                    saveHotspotCredentials(ssid, password)
                    pendingCarHotspotSetup = false
                    applyWirelessLink(WirelessHotspotMode.MANUAL)
                }
            }, matchButton(12, 60))
            parent.addView(label(if (pendingCarHotspotSetup) getString(R.string.finish_setup_save_your_hotspot_details_to_use_this_mode) else if (carHotspotOff()) getString(R.string.hotspot_details_off) else getString(R.string.hotspot_details_saved), 15, if (carHotspotOff()) WARNING else MUTED).apply { setPadding(0, dp(12), 0, 0) })
        } else {
            parent.addView(label(getString(R.string.turn_the_car_s_wi_fi_switch_on_allow_location_nearby_devic), 16, MUTED))
            parent.addView(button(getString(R.string.open_car_wi_fi_settings), false) { openCarClientWifiSettings() }, matchButton(12, 60))
        }
    }

    private fun mediaChannelControl(parent: LinearLayout) {
        val summary: (Int) -> String = {
            getString(R.string.contrib_audio_home_choice_summary, getString(R.string.contrib_audio_home_media_channel_label), channelLabel(it))
        }
        val control = button(summary(AirPlayPersistence.loadMediaAudioChannel(this)), false) {}
        control.setOnClickListener {
            val current = AirPlayPersistence.loadMediaAudioChannel(this)
            showChannelDialog(
                title = getString(R.string.contrib_audio_home_media_channel_label),
                current = current,
                navigation = false,
                onApply = { value -> applyMediaChannel(value, current, control, summary) },
            )
        }
        parent.addView(control, matchButton(0, 60))
    }

    private fun navigationChannelControl(parent: LinearLayout) {
        val summary: (Int) -> String = {
            getString(R.string.contrib_audio_home_choice_summary, getString(R.string.contrib_audio_home_nav_channel_label), channelLabel(it))
        }
        val control = button(summary(AirPlayPersistence.loadNavigationAudioChannel(this)), false) {}
        control.setOnClickListener {
            val current = AirPlayPersistence.loadNavigationAudioChannel(this)
            showChannelDialog(
                title = getString(R.string.contrib_audio_home_nav_channel_label),
                current = current,
                navigation = true,
                onApply = { value -> applyNavigationChannel(value, current, control, summary) },
            )
        }
        parent.addView(control, matchButton(0, 60))
        parent.addView(label(getString(R.string.contrib_audio_home_nav_channel_note), 14, MUTED).apply {
            setPadding(0, dp(8), 0, dp(18))
        })
    }

    private fun showChannelDialog(title: String, current: Int, navigation: Boolean, onApply: (Int) -> Unit) {
        val preview = AudioChannelPreview { channel ->
            toast(getString(R.string.contrib_audio_home_channel_preview_unavailable, channel))
        }
        val labels = (0..10).map(Int::toString).toTypedArray()
        var selection = current.coerceIn(0, 10)
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels, selection) { _, which ->
                selection = which
                preview.play(which, navigation)
            }
            .setPositiveButton(if (CarPlayBackgroundSession.hasSession()) getString(R.string.apply_and_reconnect) else getString(R.string.save)) { _, _ ->
                onApply(selection)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .setOnDismissListener { preview.close() }
            .show()
    }

    private fun applyMediaChannel(value: Int, previous: Int, control: Button, summary: (Int) -> String) {
        if (value == previous) return
        AirPlayPersistence.saveMediaAudioChannel(this, value)
        control.text = summary(value)
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun applyNavigationChannel(value: Int, previous: Int, control: Button, summary: (Int) -> String) {
        if (value == previous) return
        AirPlayPersistence.saveNavigationAudioChannel(this, value)
        control.text = summary(value)
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun channelLabel(value: Int): String = value.toString()

    private fun storedSsid() = AirPlayPersistence.loadManualHotspotSsid(this)
    private fun storedPassword() = AirPlayPersistence.loadManualHotspotPassphrase(this)
    private fun hotspotError(ssid: String, password: String) =
        com.shilapi.xcertplay.orchestration.ManualHotspotValidation.error(ssid, password)?.let { getString(it.messageResource()) }

    private fun saveHotspotCredentials(ssid: String, password: String) {
        AirPlayPersistence.saveManualHotspotSsid(this, ssid)
        AirPlayPersistence.saveManualHotspotPassphrase(this, password)
        AirPlayPersistence.saveManualHotspotSecurity(this,
            com.shilapi.xcertplay.orchestration.ManualHotspotValidation.securityFor(password))
        AirPlayPersistence.saveManualHotspotBand(this, com.shilapi.xcertplay.orchestration.ManualHotspotBand.AUTO)
        AirPlayPersistence.saveManualHotspotChannel(this, 0)
    }

    private fun askHotspotCredentials(done: (String, String) -> Unit) {
        val fields = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        fields.addView(label(getString(R.string.copy_these_from_the_car_s_hotspot_settings_use_5_ghz_if_av), 16, MUTED))
        val ssid = EditText(this).apply { hint = getString(R.string.hotspot_name); setText(storedSsid()); setSingleLine() }
        val password = EditText(this).apply {
            hint = getString(R.string.hotspot_password); setText(storedPassword()); setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        ssid.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        password.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        fun hideKeyboard() {
            val token = password.windowToken ?: ssid.windowToken
            (this.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(token, 0)
            ssid.clearFocus(); password.clearFocus()
        }
        ssid.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT) { password.requestFocus(); true } else false
        }
        password.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { hideKeyboard(); true } else false
        }
        fields.addView(ssid); fields.addView(password)
        fields.addView(CheckBox(this).apply {
            text = getString(R.string.show_password)
            setOnCheckedChangeListener { _, checked ->
                password.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
            }
        })
        val error = label("", 14, WARNING)
        error.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fields.addView(error)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.car_hotspot_details))
            .setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton(getString(R.string.save_details), null).setNegativeButton(getString(R.string.cancel)) { _, _ -> hideKeyboard() }
            .setNeutralButton(getString(R.string.hide_keyboard), null).create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener { hideKeyboard() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = ssid.text.toString().trim()
                val secret = password.text.toString()
                val problem = hotspotError(name, secret)
                if (problem != null) error.text = problem
                else { hideKeyboard(); dialog.dismiss(); done(name, secret) }
            }
        }
        dialog.show()
    }

    private fun showAbrpCredentialsDialog() {
        val fields = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        fields.addView(label(getString(R.string.abrp_credentials_description), 15, MUTED))
        val apiKey = EditText(this).apply {
            hint = getString(R.string.abrp_api_key)
            setText(com.shilapi.xcertplay.vehicle.AbrpSettings.apiKey(this@DiPlayActivity))
            setSingleLine()
        }
        val token = EditText(this).apply {
            hint = getString(R.string.abrp_user_token)
            setText(com.shilapi.xcertplay.vehicle.AbrpSettings.token(this@DiPlayActivity))
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        fields.addView(apiKey)
        fields.addView(token)
        val error = label("", 14, WARNING)
        fields.addView(button(getString(R.string.abrp_paste_token), false) {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val pasted = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                ?.trim()
                .orEmpty()
            if (pasted.isEmpty()) {
                error.text = getString(R.string.abrp_clipboard_empty)
            } else {
                token.setText(pasted)
                token.setSelection(token.text.length)
                error.text = ""
            }
        }, matchButton(8, 52))
        fields.addView(CheckBox(this).apply {
            text = getString(R.string.show_password)
            setOnCheckedChangeListener { _, checked ->
                token.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                token.setSelection(token.text.length)
            }
        })
        fields.addView(error)
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.abrp_credentials))
            .setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton(getString(R.string.save), null)
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val keyValue = apiKey.text.toString().trim()
                val tokenValue = token.text.toString().trim()
                if (keyValue.isEmpty() || tokenValue.isEmpty()) {
                    error.text = getString(R.string.abrp_credentials_required)
                } else {
                    com.shilapi.xcertplay.vehicle.AbrpSettings.save(this, keyValue, tokenValue, true)
                    if (CarPlayBackgroundSession.hasSession()) {
                        com.shilapi.xcertplay.vehicle.AbrpUploader.stop()
                        com.shilapi.xcertplay.vehicle.AbrpUploader.start(this)
                    }
                    dialog.dismiss()
                    render()
                }
            }
        }
        dialog.show()
    }

    // "Left 20 %", "Centre · default", "Down 10 %": a signed step reads as a direction and a distance.
    private fun markerStepLabel(step: Int, negative: String, positive: String): String = when {
        step == 0 -> getString(R.string.marker_centre_default)
        step < 0 -> "$negative ${-step * CarPlayClusterDisplay.MARKER_STEP_PERCENT} %"
        else -> "$positive ${step * CarPlayClusterDisplay.MARKER_STEP_PERCENT} %"
    }

    private fun showClusterAccessSetup() {
        val command = "adb shell appops set $packageName GET_USAGE_STATS allow"
        val body = column().apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        body.addView(label(getString(R.string.one_time_setup_on_this_car), 20, TEXT, true))
        body.addView(label(getString(R.string.usage_access_lets_diplay_follow_the_instrument_theme_and_m), 15, MUTED))
        body.addView(label(getString(R.string.s_1_connect_a_computer_with_adb_installed_to_the_car_using), 16, TEXT))
        body.addView(label(command, 16, TEXT).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(16), 0, dp(16))
        })
        body.addView(button(getString(R.string.copy_command), false) {
            getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                android.content.ClipData.newPlainText(getString(R.string.clipboard_usage_access), command))
            toast(getString(R.string.copied_to_the_car_clipboard_run_the_command_on_your_comput))
        }, matchButton(0, 56))
        body.addView(label(getString(R.string.cluster_adb_multi_device, packageName), 14, MUTED))
        body.addView(label(getString(R.string.s_3_tap_check_and_enable_below_this_enables_the_cluster_ma), 16, TEXT))
        val status = label(if (DiLink51ClusterMonitor.hasAccess(this)) getString(R.string.permission_enabled_ready) else getString(R.string.permission_not_enabled), 16, TEXT)
        body.addView(status)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.automatic_cluster_map_setup))
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton(getString(R.string.close), null)
            .setPositiveButton(getString(R.string.check_and_enable), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (DiLink51ClusterMonitor.hasAccess(this)) {
                    AirPlayPersistence.saveClusterMapEnabled(this, true)
                    DiLink51ClusterLayout.saveAutomatic(this, true)
                    dialog.dismiss()
                    render()
                    toast(getString(R.string.automatic_map_enabled_open_the_cluster_map_card_or_select))
                    reconnectForClusterMap()
                } else {
                    status.text = getString(R.string.still_waiting_for_usage_access_check_that_the_command_ran)
                }
            }
        }
        dialog.show()
    }

    // The car's approval dialog for DiPlay's ADB key opens only from here, never while driving.
    private fun checkAdbAccess(mayAsk: Boolean, reconnectWhenReady: Boolean = false) {
        val status = adbStatus ?: return
        val generation = ++adbCheckGeneration
        status.setTextColor(MUTED)
        status.text = getString(if (mayAsk) R.string.adb_checking_may_ask else R.string.adb_checking)
        Thread({
            val result = runCatching { BydAdbAccess.check(applicationContext, mayAsk) }.getOrNull()
            runOnUiThread {
                if (adbStatus !== status || generation != adbCheckGeneration || isFinishing || isDestroyed) return@runOnUiThread
                status.setTextColor(if (result?.state == BydAdbAccess.State.READY) MUTED else WARNING)
                status.text = adbStatusText(result)
                if (reconnectWhenReady && BydOutputSettings.batteryToIphone(this) &&
                    result?.state == BydAdbAccess.State.READY && result.batteryPercent != null) {
                    connect(AirPlayPersistence.loadWirelessEnabled(this))
                }
            }
        }, "diplay-adb-check").start()
    }

    private fun adbStatusText(result: BydAdbAccess.Status?): String = when (result?.state) {
        null -> getString(R.string.adb_check_failed)
        BydAdbAccess.State.READY -> listOfNotNull(
            getString(R.string.adb_access_ready),
            result.dashboardMode?.let {
                getString(if (result.dashboardShowsMap) R.string.adb_dashboard_sends_map else R.string.adb_dashboard_does_not_send_map,
                    it.localizedLabel(this))
            },
            result.batteryPercent?.let { getString(R.string.adb_battery_reading, it.roundToInt(), result.rangeKm ?: 0) }
                ?: getString(R.string.adb_battery_unreadable).takeIf { BydOutputSettings.batteryToIphone(this) },
            getString(R.string.adb_battery_reconnect).takeIf {
                BydOutputSettings.batteryToIphone(this) && result.batteryPercent != null
            },
        ).joinToString(" ")
        BydAdbAccess.State.NOT_APPROVED -> getString(R.string.adb_not_approved)
        BydAdbAccess.State.ADB_OFF -> getString(R.string.adb_off)
        BydAdbAccess.State.PAIRING_ONLY -> getString(R.string.adb_pairing_only)
    }

    private fun hasPreciseLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // The location component is part of the iAP2 identification, so a running session reconnects.
    private fun reconnectForLocation() {
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    // The cluster screen is described at connection time, so a running session reconnects over
    // its current link. The position choices need no call: getString(R.string.apply_and_reconnect) already does it.
    private fun reconnectForClusterMap() {
        if (CarPlayBackgroundSession.hasSession()) connect(AirPlayPersistence.loadWirelessEnabled(this))
    }

    private fun applyWirelessLink(mode: WirelessHotspotMode) {
        AirPlayPersistence.saveWirelessHotspotMode(this, mode)
        render()
        toast(getString(R.string.saved_for_your_next_connection))
    }

    private fun textInput(title: String, current: String, secret: Boolean, save: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(current)
            setSingleLine()
            inputType = if (secret) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT
            }
        }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton(getString(R.string.save)) { _, _ -> save(input.text.toString().let { if (secret) it else it.trim() }) }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun carPlaySizeControl(parent: LinearLayout) {
        val sizes = com.shilapi.xcertplay.airplay.CarPlaySize.entries
        val current = com.shilapi.xcertplay.airplay.CarPlaySize.fromWidthMillimeters(AirPlayPersistence.loadWidthPhysicalMm(this))
        choice(parent, getString(R.string.carplay_size), sizes.map { it.localizedLabel(this) }, sizes.indexOf(current)) {
            AirPlayPersistence.saveWidthPhysicalMm(this, sizes[it].widthMillimeters)
        }
        parent.addView(label(getString(R.string.changes_the_size_of_carplay_icons_and_text_applying_a_size), 14, MUTED).apply {
            setPadding(0, 0, 0, dp(18))
        })
    }

    private enum class BluetoothLinkState { READY, UNKNOWN, NOT_CONNECTED, NO_IPHONE, DISABLED }

    /** Bluetooth is the mandatory bootstrap for every wireless CarPlay start, not just the first. */
    private fun bluetoothLinkState(): BluetoothLinkState {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return BluetoothLinkState.UNKNOWN
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return BluetoothLinkState.DISABLED
        if (!adapter.isEnabled) return BluetoothLinkState.DISABLED
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        val saved = DiPlayPreferences.phoneAddress(this)
        val target = saved?.let { address -> bonded.firstOrNull { it.address.equals(address, ignoreCase = true) } }
        if (saved != null && target == null) return BluetoothLinkState.NO_IPHONE
        val iphone = target
            ?: bonded.firstOrNull { it.name?.contains("iPhone", ignoreCase = true) == true }
            ?: bonded.singleOrNull()
            ?: return BluetoothLinkState.NO_IPHONE
        return when (DiPlayBluetooth.isConnected(this, iphone.address)) {
            true -> BluetoothLinkState.READY
            false -> BluetoothLinkState.NOT_CONNECTED
            null -> BluetoothLinkState.UNKNOWN
        }
    }

    private var bluetoothWaitDialog: AlertDialog? = null
    private var bluetoothWaitRunnable: Runnable? = null

    private fun confirmBluetoothForCarPlay(after: () -> Unit) {
        when (bluetoothLinkState()) {
            BluetoothLinkState.READY, BluetoothLinkState.UNKNOWN -> after()
            else -> bluetoothWaitingDialog(after)
        }
    }

    /**
     * Opens the car's Bluetooth settings and keeps the dialog alive until the iPhone is
     * actually connected; once connected the dialog closes and CarPlay starts immediately.
     */
    private fun bluetoothWaitingDialog(after: () -> Unit) {
        bluetoothWaitDialog?.dismiss()
        bluetoothWaitRunnable?.let(handler::removeCallbacks)
        val state = bluetoothLinkState()
        val message = when (state) {
            BluetoothLinkState.NOT_CONNECTED -> getString(R.string.bluetooth_not_connected_message)
            BluetoothLinkState.DISABLED, BluetoothLinkState.NO_IPHONE -> getString(R.string.bluetooth_required_message)
            else -> getString(R.string.bluetooth_required_message)
        } + "\n\n" + getString(R.string.bluetooth_waiting_connection)
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.bluetooth_required_title))
            .setMessage(message)
            .setPositiveButton(getString(R.string.open_bluetooth), null)
            .setNeutralButton(getString(R.string.connect)) { _, _ ->
                bluetoothWaitDialog?.dismiss()
                after()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        bluetoothWaitDialog = dialog
        dialog.setOnDismissListener {
            bluetoothWaitRunnable?.let(handler::removeCallbacks)
            bluetoothWaitRunnable = null
            if (bluetoothWaitDialog === dialog) bluetoothWaitDialog = null
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { dialog.dismiss() }
        openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        val runnable = object : Runnable {
            override fun run() {
                if (bluetoothWaitDialog !== dialog) return
                when (bluetoothLinkState()) {
                    BluetoothLinkState.READY, BluetoothLinkState.UNKNOWN -> {
                        dialog.dismiss()
                        after()
                    }
                    else -> handler.postDelayed(this, 1000L)
                }
            }
        }
        bluetoothWaitRunnable = runnable
        handler.postDelayed(runnable, 700L)
    }

    private fun connect(wireless: Boolean) {
        if (wireless && pendingCarHotspotSetup) { toast(getString(R.string.save_your_hotspot_details_in_connection_setup_first)); page = "connection"; render(); return }
        if (setupError != null) { toast(setupError!!); return }
        if (wireless && AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            hotspotError(storedSsid(), storedPassword()) != null) {
            pendingCarHotspotSetup = true
            page = "connection"
            render()
            toast(getString(R.string.save_the_name_and_password_from_the_car_s_hotspot_settings))
            return
        }
        if (wireless && carHotspotOff()) { carHotspotOffDialog(); return }
        val preferences = getSharedPreferences("diplay", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !preferences.getBoolean("notification_asked", false)) {
            preferences.edit().putBoolean("notification_asked", true).apply()
            notificationTransport = wireless
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val open = {
            AirPlayPersistence.saveWirelessEnabled(this, wireless)
            openProjection()
        }
        val launch = {
            if (CarPlayBackgroundSession.hasSession()) CarPlayBackgroundSession.stop { runOnUiThread { open() } }
            else open()
        }
        if (wireless) confirmBluetoothForCarPlay(launch) else launch()
    }
    private fun openProjection() {
        autoBluetoothWanted = false
        startActivity(Intent(this, CarPlayHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    /** Launcher opens skip the home screen when a session exists or wireless setup is ready. */
    private fun openConnectedCarPlayFromLauncher(): Boolean {
        if (setupError != null) return false
        if (CarPlayBackgroundSession.hasSession()) {
            openProjection()
            return true
        }
        if (pendingCarHotspotSetup) return false
        if (AirPlayPersistence.loadWirelessHotspotMode(this) == WirelessHotspotMode.MANUAL &&
            hotspotError(storedSsid(), storedPassword()) != null) {
            return false
        }
        connect(wireless = true)
        return true
    }

    private fun selectedPhoneLabel(): String {
        val address = DiPlayPreferences.phoneAddress(this)
            ?: return getString(R.string.bluetooth_phone_not_selected)
        val bondedName = runCatching {
            getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.firstOrNull { it.address.equals(address, ignoreCase = true) }?.name
        }.getOrNull()
        return getString(R.string.bluetooth_phone_selected, bondedName ?: DiPlayPreferences.phoneName(this))
    }

    private fun choosePhone() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT); return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AlertDialog.Builder(this).setTitle(getString(R.string.turn_on_bluetooth))
                .setMessage(getString(R.string.enable_the_car_s_bluetooth_and_pair_your_iphone_first))
                .setPositiveButton(getString(R.string.open_bluetooth)) { _, _ -> openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .setNegativeButton(getString(R.string.later), null).show(); return
        }
        val devices = runCatching { adapter.bondedDevices.sortedBy { it.name ?: "" } }.getOrDefault(emptyList())
        if (devices.isEmpty()) {
            AlertDialog.Builder(this).setTitle(getString(R.string.pair_your_iphone))
                .setMessage(getString(R.string.on_your_iphone_open_settings_bluetooth_and_pair_with_the_c))
                .setPositiveButton(getString(R.string.open_bluetooth)) { _, _ -> openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .setNegativeButton(getString(R.string.got_it), null).show(); return
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.choose_your_iphone))
            .setItems(devices.map { device ->
                val name = device.name ?: getString(R.string.paired_device)
                if (devices.count { it.name == device.name } > 1) "$name · ${device.address.takeLast(5)}" else name
            }.toTypedArray()) { _, index ->
                val device = devices[index]
                DiPlayPreferences.savePhone(this, device.address, device.name ?: "iPhone")
                val start = pendingWireless; pendingWireless = false
                render()
                if (start) connect(true)
            }.setNeutralButton(getString(R.string.pair_another)) { _, _ -> openSystem(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .setNegativeButton(getString(R.string.cancel)) { _, _ -> pendingWireless = false }.show()
    }

    private fun wirelessHelp() {
        AlertDialog.Builder(this).setTitle(getString(R.string.wireless_connection_help))
            .setMessage(getString(R.string.wifi_only_help))
            .setPositiveButton(getString(R.string.got_it), null)
            .setNeutralButton(getString(R.string.reset_carplay_wi_fi)) { _, _ ->
                confirmWirelessReset()
            }.show()
    }

    private fun handleWirelessRecovery() {
        if (page != "wireless-recovery") return
        page = "home"; render()
        confirmWirelessReset()
    }

    private fun confirmWirelessReset() {
        AlertDialog.Builder(this).setTitle(getString(R.string.reset_carplay_wi_fi_2))
            .setMessage(getString(R.string.this_ends_the_existing_wi_fi_direct_connection_including_o))
            .setPositiveButton(getString(R.string.reset_and_connect)) { _, _ ->
                CarPlayBackgroundSession.stop { runOnUiThread { resetWirelessGroup() } }
            }.setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun resetWirelessGroup() {
        val manager = getSystemService(android.net.wifi.p2p.WifiP2pManager::class.java)
        if (manager == null) { toast(getString(R.string.this_head_unit_does_not_support_wi_fi_direct)); return }
        val channel = manager.initialize(this, mainLooper, null)
        try {
            manager.requestGroupInfo(channel) { group ->
                if (group == null) { channel.close(); connect(true); return@requestGroupInfo }
                manager.removeGroup(channel, object : android.net.wifi.p2p.WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        val deadline = android.os.SystemClock.elapsedRealtime() + 4000
                        fun waitUntilRemoved() {
                            manager.requestGroupInfo(channel) { remaining ->
                                when {
                                    remaining == null -> { channel.close(); if (!isFinishing && !isDestroyed) connect(true) }
                                    android.os.SystemClock.elapsedRealtime() >= deadline -> {
                                        channel.close(); toast(getString(R.string.wi_fi_direct_is_still_busy_close_the_other_projection_app))
                                    }
                                    else -> handler.postDelayed({ waitUntilRemoved() }, 200)
                                }
                            }
                        }
                        waitUntilRemoved()
                    }
                    override fun onFailure(reason: Int) { channel.close(); toast(getString(R.string.could_not_reset_wi_fi_direct_close_the_other_projection_ap)) }
                })
            }
        } catch (_: SecurityException) {
            channel.close(); permissionHelp(getString(R.string.wireless_permissions), getString(R.string.allow_nearby_devices_and_on_older_android_versions_locatio))
        }
    }

    private fun refreshStatus() {
        val running = CarPlayBackgroundSession.hasSession()
        status?.text = when {
            setupError != null -> getString(R.string.setup_needs_attention)
            CarPlayBackgroundSession.active -> getString(R.string.carplay_connected)
            running -> getString(R.string.connecting_to_your_iphone)
            else -> getString(R.string.wifi_only_status_ready)
        }
        if (lastRunning != running) {
            connectButton?.text = if (running) getString(R.string.open_carplay) else getString(R.string.connect_phone)
            disconnectButton?.visibility = if (running) View.VISIBLE else View.GONE
            disconnectButton?.isEnabled = true
            lastRunning = running
        }
        connectButton?.isEnabled = setupError == null
    }
    private fun reportFileName() = "MG4CPlay-${SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())}.txt"

    private fun chooseReportDestination() {
        // Some head units omit or disable DocumentsUI. Launch itself can throw, before
        // the result callback and the background writer's exception handler ever run.
        runCatching { export.launch(reportFileName()) }.onFailure {
            toast(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                getString(R.string.this_head_unit_could_not_open_a_save_location_please_try_s)
                else getString(R.string.this_head_unit_has_no_available_file_picker_to_save_the_re))
        }
    }

    private fun exportDiagnostics(uri: Uri? = null) {
        if (exportInProgress) return
        exportInProgress = true
        exportButton?.apply { isEnabled = false; text = getString(R.string.saving_report) }
        val appContext = applicationContext
        val fileName = reportFileName()
        Thread({
            val result = runCatching {
                val report = buildString {
                    appendLine("MG4CPlay ${version()} · private beta diagnostic report")
                    appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
                    appendLine("Head unit: ${Build.MANUFACTURER} ${Build.MODEL}")
                    appendLine("Connection: ${if (AirPlayPersistence.loadWirelessEnabled(appContext)) "wireless" else "USB"}")
                    appendLine("Authentication: local experimental beta identity; no remote fallback")
                    appendLine("CarPlay setup: ${if (setupError == null) "ready" else "authentication unavailable"}")
                    appendLine("Saved video preference (may differ from active session): ${if (AirPlayPersistence.loadHevcEnabled(appContext)) "HEVC" else "H.264"}; ${AirPlayPersistence.loadFps(appContext)} fps")
                    appendLine("CarPlay size: ${com.shilapi.xcertplay.airplay.CarPlaySize.fromWidthMillimeters(AirPlayPersistence.loadWidthPhysicalMm(appContext)).label}")
                    appendLine("Saved resolution preference (may differ from active session): ${AirPlayPersistence.loadDisplayScaleTenths(appContext) * 10}%")
                    appendLine("Session: ${if (CarPlayBackgroundSession.active) "active" else if (CarPlayBackgroundSession.hasSession()) "connecting" else "stopped"}")
                    appendLine("Head-unit board: ${Build.BOARD}; hardware: ${Build.HARDWARE}; build: ${Build.DISPLAY}")
                    appendLine()
                    appendLine("--- Last display negotiation (timestamps distinguish it from current settings) ---")
                    appendLine(DisplayDiagnosticSnapshot.report(appContext))
                    appendLine()
                    CrashRecorder.persisted(appContext)?.let { crash ->
                        appendLine("--- Last uncaught crash ---")
                        crash.lineSequence().forEach { line ->
                            DiagnosticRedactor.redact(line)?.let { appendLine(it) }
                        }
                        appendLine()
                    }
                    for (name in SessionLogFile.REPORT_NAMES) {
                        val file = File(appContext.filesDir, "logs/$name")
                        if (file.isFile) {
                            appendLine("--- $name ---")
                            file.useLines { lines -> lines.forEach { line -> DiagnosticRedactor.redact(line)?.let { appendLine(it) } } }
                        }
                    }
                }
                if (uri != null) { DiagnosticExportStore.write(appContext.contentResolver, uri, report); uri }
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    DiagnosticExportStore.saveToDownloads(appContext.contentResolver, fileName, report)
                } else error("A save location is required")
            }
            runOnUiThread {
                exportInProgress = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                exportButton?.apply { isEnabled = true; text = getString(R.string.save_diagnostic_report) }
                if (result.isSuccess) {
                    val savedUri = result.getOrThrow()
                    AlertDialog.Builder(this).setTitle(getString(R.string.diagnostic_report_saved))
                        .setMessage(if (uri == null) "Downloads/MG4CPlay/$fileName" else getString(R.string.your_report_was_saved_to_the_selected_location))
                        .setPositiveButton(getString(R.string.done), null)
                        .setNeutralButton(getString(R.string.share)) { _, _ ->
                            runCatching {
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"; putExtra(Intent.EXTRA_STREAM, savedUri)
                                    clipData = android.content.ClipData.newRawUri(getString(R.string.report_clip_label), savedUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }, getString(R.string.share_diagnostic_report)))
                            }.onFailure { toast(getString(R.string.report_saved_open_it_from_your_file_manager_to_share_it)) }
                        }.show()
                } else {
                    AlertDialog.Builder(this).setTitle(getString(R.string.could_not_save_the_report))
                        .setMessage(getString(R.string.check_that_storage_is_available_or_choose_another_save_loc))
                        .setPositiveButton(getString(R.string.choose_location)) { _, _ -> chooseReportDestination() }
                        .setNegativeButton(getString(R.string.close), null).show()
                }
            }
        }, "diplay-export").start()
    }
    private fun permissionHelp(title: String, body: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton(getString(R.string.app_settings)) { _, _ ->
            openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }.setNegativeButton(getString(R.string.later), null).show()
    }
    private fun openSystem(intent: Intent) { runCatching { startActivity(intent) }.onFailure { toast(getString(R.string.open_this_setting_from_your_car_s_settings_app)) } }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }

    private fun playTestTone(streamType: Int) {
        toneStop?.let { handler.removeCallbacks(it) }
        toneStop = null
        testToneTrack?.let { runCatching { it.stop(); it.release() } }
        testToneTrack = null
        var candidate: AudioTrack? = null
        val track = try {
            val pcm = assets.open("navigation_test.pcm").use { it.readBytes() }
            AudioTrack(streamType, 44100, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, pcm.size, AudioTrack.MODE_STREAM).also {
                candidate = it
                check(it.state == AudioTrack.STATE_INITIALIZED)
                check(it.write(pcm, 0, pcm.size) == pcm.size)
                it.play()
            }
        } catch (error: Exception) {
            val state = candidate?.state ?: AudioTrack.STATE_UNINITIALIZED
            candidate?.let { runCatching { it.release() } }
            Log.w("DiPlay", "playTestTone streamType=$streamType unavailable", error)
            toast(getString(R.string.audio_stream_unavailable, streamType, state))
            return
        }
        Log.i("DiPlay", "playTestTone streamType=$streamType state=${track.state} playState=${track.playState}")
        testToneTrack = track
        val stop = Runnable {
            track.stop()
            track.release()
            if (testToneTrack === track) testToneTrack = null
            toneStop = null
        }
        toneStop = stop
        handler.postDelayed(stop, 4500)
    }

    private val channelButtons = mutableListOf<Button>()

    private fun paintChannel(index: Int, selected: Boolean) {
        val target = channelButtons.getOrNull(index) ?: return
        target.isSelected = selected
        target.setTextColor(if (selected) BG else TEXT)
        target.background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(0x336F9FD9),
            rounded(if (selected) ACCENT else SURFACE, if (selected) ACCENT else BORDER),
            null
        )
    }

    private fun channelSelector(): ViewGroup {
        channelButtons.clear()
        val grid = GridLayout(this).apply {
            columnCount = 7
            rowCount = 3
            setPadding(0, dp(8), 0, dp(8))
        }
        for (i in 0..20) {
            val btn = Button(this).apply {
                text = i.toString()
                isAllCaps = false
                textSize = 16f
                minHeight = dp(48)
                stateListAnimator = null
                setOnClickListener {
                    val previous = navigationStreamType
                    navigationStreamType = i
                    if (previous != i) {
                        paintChannel(previous, false)
                        paintChannel(i, true)
                    }
                    playTestTone(i)
                }
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = dp(48)
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            grid.addView(btn, params)
            channelButtons.add(btn)
            paintChannel(i, i == navigationStreamType)
        }
        return grid
    }
    private fun version() = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0-beta.1"
    private fun languageSettings(content: LinearLayout) {
        section(content, getString(R.string.language_section_title)) { card ->
            card.addView(label(getString(R.string.language_hint), 14, MUTED))
            val current = AppLocale.preference(this)
            val languageButton = button("${getString(R.string.language_app_language)} · ${AppLocale.displayName(this, current)}", false) { }
            languageButton.setOnClickListener { AppLocale.showPicker(this) }
            card.addView(languageButton, matchButton(12, 60))
        }
    }

    private fun section(parent: LinearLayout, title: String, icon: Int? = null, build: (LinearLayout) -> Unit) {
        val card = card()
        val heading = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(16)) }
        if (icon != null) heading.addView(ImageView(this).apply {
            setImageResource(icon); imageTintList = ColorStateList.valueOf(ACCENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
        heading.addView(label(title, 22, TEXT, true), LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(heading)
        build(card)
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })
    }
    private fun toggle(parent: LinearLayout, title: String, description: String, value: Boolean, save: (Boolean) -> Unit) {
        val line = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
        val text = column(); text.addView(label(title, 18, TEXT, true)); text.addView(label(description, 14, MUTED).apply { setPadding(0, dp(6), dp(16), 0) })
        line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        line.addView(Switch(this).apply { contentDescription = title; isChecked = value; minHeight = dp(56); buttonTintList = ColorStateList.valueOf(ACCENT); setOnCheckedChangeListener { _, checked -> save(checked) } })
        parent.addView(line)
    }
    private fun choice(parent: LinearLayout, title: String, options: List<String>, current: Int, reconnects: Boolean = true, save: (Int) -> Unit) {
        var selection = current
        val button = button("$title · ${options[selection]}", false) {}
        button.setOnClickListener {
            var pendingSelection = selection
            AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(options.toTypedArray(), selection) { _, index -> pendingSelection = index }
                .setPositiveButton(getString(if (reconnects && CarPlayBackgroundSession.hasSession()) R.string.apply_and_reconnect else R.string.save)) { _, _ ->
                    if (pendingSelection != selection) {
                        selection = pendingSelection
                        save(selection)
                        button.text = "$title · ${options[selection]}"
                        if (reconnects && CarPlayBackgroundSession.hasSession()) {
                            connect(AirPlayPersistence.loadWirelessEnabled(this))
                        }
                    }
                }.setNegativeButton(getString(R.string.cancel), null).show()
        }
        parent.addView(button, matchButton(0, 60)); parent.addView(space(12))
    }
    private fun card() = column().apply { background = rounded(SURFACE, BORDER); setPadding(dp(24), dp(24), dp(24), dp(24)) }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, -2) }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, -2) }
    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.create("sans-serif", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
    }
    private fun button(title: String, primary: Boolean, click: () -> Unit) = Button(this).apply {
        text = title; isAllCaps = false; textSize = 18f; setTextColor(if (primary) BG else TEXT)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x336F9FD9), rounded(if (primary) ACCENT else SURFACE, if (primary) ACCENT else BORDER), null)
        setPadding(dp(16), 0, dp(16), 0); minHeight = dp(56); stateListAnimator = null
        setOnClickListener { click() }
    }
    private fun rounded(color: Int, stroke: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(20).toFloat(); setStroke(dp(1), stroke) }
    private fun matchButton(top: Int = 0, height: Int = 68) = LinearLayout.LayoutParams(-1, dp(height)).apply { topMargin = dp(top) }
    private fun space(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(height)) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object {
        private const val STARTUP_RADIO_RETRY_MS = 180_000L
        private const val STARTUP_RADIO_INTERVAL_MS = 5_000L
        private const val RADIO_ACTION_COOLDOWN_MS = 30_000L
        private const val MAX_HOTSPOT_ATTEMPTS = 4
        private const val HOTSPOT_START_DELAY_MS = 1_500L
        private val BG = Color.rgb(12, 17, 27)
        private val SURFACE = Color.rgb(21, 30, 44)
        private val BORDER = Color.rgb(42, 56, 75)
        private val ACCENT = Color.rgb(166, 200, 255)
        private val TEXT = Color.rgb(241, 245, 252)
        private val MUTED = Color.rgb(168, 182, 202)
        private val WARNING = Color.rgb(255, 196, 128)
    }
}
