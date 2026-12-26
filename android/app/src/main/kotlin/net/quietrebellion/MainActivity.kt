/*
 * MainActivity.kt – Android UI for bosectl.
 */
package net.quietrebellion

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.quietrebellion.databinding.ActivityMainBinding
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    // ── Service binding ───────────────────────────────────────────────────────

    private var boseService: QuietRebellionService? = null
    private var serviceBindingRequested = false
    private var connectJob: Job? = null
    private var devicePicker: AlertDialog? = null
    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            boseService = (binder as QuietRebellionService.LocalBinder).service
            boseService?.clientBound = true
            val existingConn = boseService?.conn
            if (existingConn != null) {
                // Back from background – service already has a live connection
                val name = boseService?.connectedDeviceName.orEmpty()
                b.tvDeviceName.text = name
                lifecycleScope.launch { fetchAndRefresh(existingConn, name) }
            } else {
                ensurePermissionsThenConnect()
            }
            // Polls every 15s while app is open; ceiling: ~15s staleness for battery/mode.
            pollJob?.cancel()
            pollJob = lifecycleScope.launch {
                while (true) {
                    delay(15_000)
                    if (conn != null && connectJob?.isActive != true) fetchAndRefresh()
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { boseService = null }
    }

    // conn delegates to service; falls back to null if no service yet
    private val conn: BoseConnection? get() = boseService?.conn

    // ── Bluetooth adapter ─────────────────────────────────────────────────────
    private val btAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    // ── Cached state ──────────────────────────────────────────────────────────
    private var firmwareVersion = ""
    private var firmwareConnection: BoseConnection? = null
    private var modeNames: Map<Int, String> = QcUltra2.MODE_NAMES
    private var currentModeIndex = -1
    private var audioSettings    = AudioSettings(0, SpatialMode.Off, false, false)
    private var eqBands          = listOf<EqBand>()
    private var sidetone         = 0
    private var multipoint       = false
    private var favorites        = setOf<Int>()
    private var favoritesTotalModes = 11
    private var pairedDevices     = mapOf<String, String>()
    private var activeMac: String? = null
    private var canRoute          = false
    private var autoPlayPause     = false
    private var autoAnswer        = false
    private var sidetonePersistent = true

    // populateModes: skip rebuild when modes+favorites haven't changed
    private var lastModeNamesForRadio: Map<Int, String> = emptyMap()
    private var lastFavoritesForRadio: Set<Int>         = emptySet()

    // Guards against re-entrant UI updates triggering command sends
    private var updatingUi = false

    // ── Permission launcher ───────────────────────────────────────────────────
    private var pollJob: Job? = null
    private var reconnectJob: Job? = null
    private var routeProbeJob: Job? = null
    private var sourceSwitchInFlight = false
    private var lastSourceSwitchAtMs = 0L
    private var autoReconnectSuppressed = false
    private var autoReconnectTriggeredForDrop = false
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        // POST_NOTIFICATIONS is optional – only BLUETOOTH_CONNECT is required
        val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            grants.getOrDefault(Manifest.permission.BLUETOOTH_CONNECT, true)
        if (btGranted) startAndBindService()
        else setStatus(getString(R.string.str_bt_permission_required))
    }

    // ─────────────────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        applyNightModePref()
        super.onCreate(savedInstanceState)
        applyDynamicColorsPref()
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        configureEdgeToEdge()
        setSupportActionBar(b.toolbar)
        supportActionBar?.setTitle(R.string.app_name)
        wireListeners()
        requestRequiredPermissions()
    }

    override fun onStop() {
        super.onStop()
        pollJob?.cancel(); pollJob = null
        reconnectJob?.cancel(); reconnectJob = null
        routeProbeJob?.cancel(); routeProbeJob = null
        boseService?.clientBound = false
        // Unbind but keep service running in background
        devicePicker?.dismiss()
        if (serviceBindingRequested) {
            try { unbindService(serviceConn) } catch (_: IllegalArgumentException) {}
            serviceBindingRequested = false
        }
        boseService = null
    }

    override fun onStart() {
        super.onStart()
        // Only bind if service was already started (permission granted); startAndBindService() handles first launch.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            bindServiceIfNeeded()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Don't close conn – service owns it
    }

    private fun startAndBindService() {
        val svcIntent = Intent(this, QuietRebellionService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            startForegroundService(svcIntent) else startService(svcIntent)
        bindServiceIfNeeded()
    }

    private fun bindServiceIfNeeded() {
        if (!serviceBindingRequested) {
            serviceBindingRequested = bindService(
                Intent(this, QuietRebellionService::class.java), serviceConn, BIND_AUTO_CREATE
            )
        }
    }

    /** Requests all required runtime permissions in one shot via permLauncher. */
    private fun requestRequiredPermissions() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
        if (needed.isEmpty()) startAndBindService() else permLauncher.launch(needed)
    }


    // ── Theme / Appearance ────────────────────────────────────────────────────

    /** Preserve explicit light/dark preferences while migrating the old fixed palettes. */
    private fun appearanceMode(): String {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        return when (prefs.getString("theme", null)) {
            "light", "cyan_light", "mono_light" -> "light"
            "dark", "cyan_dark", "mono_dark" -> "dark"
            else -> "system"
        }
    }

    private fun applyNightModePref() {
        AppCompatDelegate.setDefaultNightMode(when (appearanceMode()) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }

    /** Use Material 3 dynamic color when supported, and the M3 fallback otherwise. */
    private fun applyDynamicColorsPref() {
        DynamicColors.applyToActivityIfAvailable(this)
    }

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        val surface = MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorSurface)
        val lightSurface = MaterialColors.isColorLight(surface)
        WindowCompat.getInsetsController(window, b.root).apply {
            isAppearanceLightStatusBars = lightSurface
            isAppearanceLightNavigationBars = lightSurface
        }
        // Draw the themed surface underneath the transparent bars, but keep all
        // interactive content within the safe area (including landscape cutouts).
        val initialLeft = b.root.paddingLeft
        val initialTop = b.root.paddingTop
        val initialRight = b.root.paddingRight
        val initialBottom = b.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(initialLeft + safe.left, initialTop + safe.top,
                initialRight + safe.right, initialBottom + safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(b.root)
    }

    private fun showSettingsDialog() {
        val keys = listOf("system", "light", "dark")
        val labels = arrayOf(
            getString(R.string.str_theme_system),
            getString(R.string.str_theme_light),
            getString(R.string.str_theme_dark)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.str_appearance)
            .setSingleChoiceItems(labels, keys.indexOf(appearanceMode())) { dialog, which ->
                val key = keys[which]
                if (key != appearanceMode()) {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit().putString("theme", key).apply()
                    dialog.dismiss()
                    recreate()
                } else dialog.dismiss()
            }
            .setNegativeButton(R.string.str_cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_select_device) { connect(forcePicker = true); return true }
        if (item.itemId == R.id.action_firmware) { showFirmwareDialog(); return true }
        if (item.itemId == R.id.action_settings) { showSettingsDialog(); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun showFirmwareDialog() {
        val current = if (conn != null && conn === firmwareConnection) firmwareVersion else ""
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val info = TextView(this).apply {
            text = getString(R.string.str_firmware_current,
                current.ifBlank { getString(R.string.str_firmware_unknown) }) +
                "\n\n" + getString(R.string.str_firmware_explanation)
        }
        val url = android.widget.EditText(this).apply {
            hint = getString(R.string.str_firmware_url)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val checksum = android.widget.EditText(this).apply {
            hint = getString(R.string.str_firmware_sha)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        val result = TextView(this)
        val catalogButton = com.google.android.material.button.MaterialButton(this).apply {
            setText(R.string.str_firmware_catalog)
            isEnabled = current.isNotBlank()
        }
        listOf(info, catalogButton, url, checksum, result).forEach { container.addView(it) }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.str_firmware_manager)
            .setView(scroll)
            .setPositiveButton(R.string.str_firmware_download, null)
            .setNegativeButton(R.string.str_firmware_close, null)
            .setNeutralButton(R.string.str_firmware_official) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://btu.bose.com/")))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, R.string.str_firmware_open_failed, Toast.LENGTH_SHORT).show()
                }
            }.create()
        var job: Job? = null
        dialog.setOnDismissListener { job?.cancel() }
        catalogButton.setOnClickListener {
            dialog.dismiss()
            showFirmwareCatalogDialog()
        }
        dialog.setOnShowListener {
            val download = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            download.setOnClickListener {
                val source = url.text.toString()
                val hash = checksum.text.toString()
                download.isEnabled = false
                result.setText(R.string.str_firmware_downloading)
                job = lifecycleScope.launch {
                    try {
                        val file = FirmwareDownload.download(cacheDir, source, hash)
                        result.text = getString(R.string.str_firmware_saved, file.name) +
                            "\n" + getString(R.string.str_firmware_no_installer)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Never echo a signed URL or authorization query into logs/UI.
                        result.text = getString(R.string.str_firmware_failed, e.javaClass.simpleName)
                    } finally {
                        download.isEnabled = true
                    }
                }
            }
        }
        dialog.show()
    }

    /** Experimental official OTA lookup; no automatic writes or credential persistence. */
    private fun showFirmwareCatalogDialog() {
        val connected = conn
        val current = firmwareVersion
        if (connected == null || connected !== firmwareConnection || current.isBlank()) return
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun field(id: Int, secret: Boolean = false) = android.widget.EditText(this).apply {
            setHint(id)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                (if (secret) android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                else android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            isSaveEnabled = false
            container.addView(this)
        }
        container.addView(TextView(this).apply {
            text = getString(R.string.str_firmware_catalog_explanation, current)
        })
        val base = field(R.string.str_firmware_catalog_base)
        val guid = field(R.string.str_firmware_catalog_guid)
        val signature = field(R.string.str_firmware_catalog_signature)
        val key = field(R.string.str_firmware_catalog_key, true)
        val result = TextView(this)
        container.addView(result)
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.str_firmware_catalog)
            .setView(scroll)
            .setPositiveButton(R.string.str_firmware_catalog_check, null)
            .setNeutralButton(R.string.str_firmware_download, null)
            .setNegativeButton(R.string.str_firmware_close, null)
            .create()
        var job: Job? = null
        var update: FirmwareCatalog.Update? = null
        dialog.setOnDismissListener { job?.cancel() }
        dialog.setOnShowListener {
            val check = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val download = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            download.isEnabled = false
            fun sameDevice() = conn === connected && firmwareConnection === connected && firmwareVersion == current
            fun stageLabel(stage: FirmwareCatalog.Stage): String = getString(when (stage) {
                FirmwareCatalog.Stage.INPUT -> R.string.str_ota_stage_input
                FirmwareCatalog.Stage.DISCOVERY_HTTP -> R.string.str_ota_stage_discovery_http
                FirmwareCatalog.Stage.DISCOVERY_RESPONSE -> R.string.str_ota_stage_discovery_response
                FirmwareCatalog.Stage.SERVICE_URL -> R.string.str_ota_stage_service_url
                FirmwareCatalog.Stage.UPDATE_HTTP -> R.string.str_ota_stage_update_http
                FirmwareCatalog.Stage.UPDATE_RESPONSE -> R.string.str_ota_stage_update_response
            })
            check.isEnabled = false
            result.setText(R.string.str_firmware_catalog_identity_read)
            job = lifecycleScope.launch {
                try {
                    val (deviceGuid, deviceSignature) = connected.otaIdentity()
                    if (sameDevice()) {
                        guid.setText(deviceGuid)
                        signature.setText(deviceSignature)
                        result.setText(R.string.str_firmware_catalog_identity_ok)
                    } else result.setText(R.string.str_firmware_device_changed)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    result.setText(R.string.str_firmware_catalog_identity_failed)
                } finally {
                    check.isEnabled = sameDevice()
                }
            }
            check.setOnClickListener {
                if (!sameDevice()) {
                    result.setText(R.string.str_firmware_device_changed)
                    return@setOnClickListener
                }
                val service = base.text.toString()
                val productId = guid.text.toString()
                val encoding = signature.text.toString()
                val apiKey = key.text.toString()
                update = null
                download.isEnabled = false
                check.isEnabled = false
                result.setText(R.string.str_firmware_catalog_checking)
                job = lifecycleScope.launch {
                    try {
                        val found = FirmwareCatalog.check(service, productId, current, encoding, apiKey) { stage ->
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                result.text = getString(R.string.str_ota_stage_progress, stageLabel(stage))
                            }
                        }
                        if (!sameDevice()) {
                            result.setText(R.string.str_firmware_device_changed)
                        } else if (found == null) {
                            result.setText(R.string.str_firmware_catalog_latest)
                        } else {
                            update = found
                            result.text = getString(R.string.str_firmware_catalog_available, found.version, found.length)
                            download.isEnabled = true
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: FirmwareCatalog.HttpError) {
                        val advice = when (e.code) {
                            401, 403 -> R.string.str_ota_http_auth
                            in 300..399 -> R.string.str_ota_http_redirect
                            else -> R.string.str_ota_http_other
                        }
                        result.text = getString(R.string.str_ota_http_failed, stageLabel(e.stage), e.code, getString(advice))
                    } catch (e: FirmwareCatalog.Failure) {
                        result.text = getString(R.string.str_ota_stage_failed, stageLabel(e.stage), e.reason)
                    } catch (e: Exception) {
                        result.text = getString(R.string.str_firmware_catalog_failed, e.javaClass.simpleName)
                    } finally {
                        check.isEnabled = true
                    }
                }
            }
            download.setOnClickListener {
                val found = update ?: return@setOnClickListener
                if (!sameDevice()) {
                    result.setText(R.string.str_firmware_device_changed)
                    download.isEnabled = false
                    return@setOnClickListener
                }
                check.isEnabled = false
                download.isEnabled = false
                result.setText(R.string.str_firmware_downloading)
                job = lifecycleScope.launch {
                    try {
                        val file = FirmwareDownload.downloadCatalog(cacheDir, found)
                        result.text = getString(R.string.str_firmware_catalog_saved, file.name) +
                            "\n" + getString(R.string.str_firmware_no_installer)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        result.text = getString(R.string.str_firmware_failed, e.javaClass.simpleName)
                    } finally {
                        check.isEnabled = true
                        download.isEnabled = sameDevice()
                    }
                }
            }
        }
        dialog.show()
    }

    // ── Connection lifecycle ──────────────────────────────────────────────────

    private fun ensurePermissionsThenConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val needed = arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
                .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                .toTypedArray()
            if (needed.isNotEmpty()) { permLauncher.launch(needed); return }
        }
        connect()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun connect(forcePicker: Boolean = false) {
        if (connectJob?.isActive == true || devicePicker?.isShowing == true) return
        if (forcePicker) {
            reconnectJob?.cancel()
            reconnectJob = null
            autoReconnectTriggeredForDrop = false
        }
        val adapter = btAdapter ?: return setStatus(getString(R.string.str_bt_not_available))

        val devices = try {
            DeviceDiscovery.bondedDevices(adapter)
        } catch (e: SecurityException) {
            ensurePermissionsThenConnect(); return
        }
        if (devices.isEmpty()) return setStatus(getString(R.string.str_no_paired_devices))

        val lastMac = rememberedDeviceAddress()
        val preferred = lastMac?.let { mac -> devices.firstOrNull { it.address == mac } }

        if (!forcePicker && preferred != null) {
            connectTo(preferred)
        } else if (!forcePicker && lastMac == null && devices.size == 1) {
            connectTo(devices[0])
        } else {
            val names = devices.map { device ->
                val name = device.name ?: device.address
                if (device.address == lastMac) getString(R.string.str_remembered_device, name) else name
            }.toTypedArray()
            devicePicker = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.str_select_device)
                .setItems(names) { _, i ->
                    // A manual selection supersedes any retry scheduled for the old device.
                    reconnectJob?.cancel()
                    reconnectJob = null
                    autoReconnectSuppressed = false
                    autoReconnectTriggeredForDrop = false
                    connectTo(devices[i])
                }
                .setNegativeButton(R.string.str_cancel, null)
                .create().also { dialog ->
                    dialog.setOnDismissListener { devicePicker = null }
                    dialog.show()
                }
        }
    }

    private fun rememberedDeviceAddress(): String? {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        return prefs.getString("selected_mac", null) ?: prefs.getString("last_mac", null)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun connectTo(device: android.bluetooth.BluetoothDevice) {
        if (connectJob?.isActive == true) return
        val name = device.name ?: device.address
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        // Remember the user's choice before connecting, even if the headset is off.
        prefs.edit().putString("selected_mac", device.address).apply()
        b.tvDeviceName.text = name
        connectJob = lifecycleScope.launch {
            setStatus(getString(R.string.str_connecting_to, name))
            val previous = conn
            boseService?.detach()
            try { previous?.close() } catch (_: Exception) {}

            val connection = try {
                BoseConnection(BluetoothTransport.connectDirect(device))
            } catch (e: Exception) {
                Log.e("BoseCtl", "Connect failed: ${e::class.simpleName}: ${e.message}", e)
                scheduleConservativeReconnect(e)
                setStatus(getString(R.string.str_error_msg, userFacingErrorMessage(e))); return@launch
            }
            try {
                Log.d("BoseCtl", "Socket connected to ${device.name}")
                fetchAndRefresh(connection, name)
                if (conn === connection) {
                    prefs.edit().putString("last_mac", device.address).apply()
                } else {
                    connection.close()
                }
            } catch (e: Exception) {
                // service never adopted the connection → close it to avoid socket leak
                connection.close()
                Log.e("BoseCtl", "Initial fetch failed: ${e::class.simpleName}: ${e.message}", e)
                if (isDisconnectedError(e)) boseService?.detach()
                scheduleConservativeReconnect(e)
                setStatus(getString(R.string.str_error_msg, userFacingErrorMessage(e)))
            }
        }
    }

    private suspend fun fetchAndRefresh(
        connection: BoseConnection? = conn,
        deviceName: String = b.tvDeviceName.text.toString(),
    ) {
        val c = connection ?: return
        try {
            modeNames        = c.allModeNames()
            currentModeIndex = c.modeIndex()
            audioSettings    = c.audioSettings()
            eqBands          = c.eq()
            sidetone         = c.sidetone()
            multipoint       = c.multipoint()
            val (favSet, favTotal) = try { c.favorites() } catch (_: Exception) { setOf<Int>() to 11 }
            favorites           = favSet
            favoritesTotalModes = favTotal
            val battery      = c.battery()
            val charging     = c.chargingState()
            val firmware     = try { c.firmware() } catch (_: Exception) { "" }

            firmwareVersion = firmware
            firmwareConnection = c
            val chargingIcon = if (charging == true) " ⚡" else ""
            b.tvBattery.text  = getString(R.string.str_battery, battery, chargingIcon)
            b.tvFirmware.text = if (firmware.isNotEmpty()) getString(R.string.str_firmware, firmware) else ""
            setStatus(getString(R.string.str_connected))
                autoReconnectTriggeredForDrop = false
                autoReconnectSuppressed = false

            try {
                val (_, mac) = c.source()
                activeMac     = mac
                pairedDevices = c.pairedDevicesWithNames()
                canRoute      = if (multipoint) try { c.canRoute() } catch (_: Exception) { false } else false
            } catch (_: Exception) { }

            autoPlayPause = try { c.autoPlayPause()   } catch (_: Exception) { false }
            autoAnswer    = try { c.autoAnswer()      } catch (_: Exception) { false }
            sidetonePersistent = try { c.sidetonePersistent() } catch (_: Exception) { true }

            // Attach to service so it keeps running in background
            boseService?.attach(c, deviceName, battery, currentModeIndex,
                modeNames, audioSettings.ancToggle, favorites,
                source = activeMac?.let { pairedDevices[it] } ?: "")

            updateUi()
        } catch (e: Exception) {
            if (isDisconnectedError(e)) boseService?.detach()
            scheduleConservativeReconnect(e)
            setStatus(getString(R.string.str_fetch_error, userFacingErrorMessage(e)))
        }
    }

    // ── UI population ─────────────────────────────────────────────────────────

    private fun updateUi() {
        updatingUi = true
        try {
            populateModes()
            applyCnc()
            applySpatial()
            b.swWindBlock.isChecked = audioSettings.windBlock
            applyEq()
            applySidetone()
            b.swMultipoint.isChecked = multipoint
            applyPairedDevices()
            b.swAutoPlayPause.isChecked = autoPlayPause
            b.swAutoAnswer.isChecked = autoAnswer
            b.swSidetonePersistent.isChecked = sidetonePersistent
            applyNowPlaying()        } finally {
            updatingUi = false
        }
    }

    private fun populateModes() {
        if (modeNames == lastModeNamesForRadio && favorites == lastFavoritesForRadio) {
            // Only update checked state – avoids RadioGroup flicker on every poll
            for (i in 0 until b.rgModes.childCount) {
                val rb = b.rgModes.getChildAt(i) as? RadioButton ?: continue
                rb.isChecked = (rb.tag as? Int) == currentModeIndex
            }
            return
        }
        lastModeNamesForRadio = modeNames
        lastFavoritesForRadio = favorites
        b.rgModes.removeAllViews()
        modeNames.entries.sortedBy { it.key }
            .filter { (_, name) -> name.lowercase() != "none" }
            .forEach { (idx, name) ->
                val isFav = idx in favorites
                val rb = RadioButton(this).apply {
                    id   = View.generateViewId()
                    text = (if (isFav) "★ " else "") + modeLabel(idx, name)
                    tag  = idx
                    if (idx == currentModeIndex) isChecked = true
                    setOnLongClickListener {
                    val newFavs = if (isFav) favorites - idx else favorites + idx
                    sendCmd {
                        conn!!.setFavorites(newFavs, favoritesTotalModes)
                        favorites = newFavs
                    }
                        true
                    }
                }
                b.rgModes.addView(rb)
            }
    }

    private fun applyCnc() {
        // UI is inverted: slider 10 = max ANC, device stores 0 = max ANC
        val uiVal = 10 - audioSettings.cncLevel
        b.sbCnc.progress = uiVal
        b.tvCncLevel.text = getString(R.string.str_anc_level, uiVal)
    }

    private fun applySpatial() {
        val rb = when (audioSettings.spatial) {
            SpatialMode.Off  -> b.rbSpatialOff
            SpatialMode.Room -> b.rbSpatialRoom
            SpatialMode.Head -> b.rbSpatialHead
        }
        b.rgSpatial.check(rb.id)
    }

    private fun applyEq() {
        for (band in eqBands) {
            val tv   = when (band.bandId) { 0 -> b.tvBassVal; 1 -> b.tvMidVal; else -> b.tvTrebleVal }
            tv.text  = "%+d".format(band.current)
            b.eqCurveView.setBand(band.bandId, band.current, band.minVal, band.maxVal)
        }
    }

    private fun applySidetone() {
        val rbId = when (sidetone) {
            1    -> b.rbSidetoneHigh.id
            2    -> b.rbSidetoneMedium.id
            3    -> b.rbSidetoneLow.id
            else -> b.rbSidetoneOff.id
        }
        b.rgSidetone.check(rbId)
    }

    private fun applyPairedDevices() {
        val others = pairedDevices.keys.filter { !it.equals(activeMac, ignoreCase = true) }
        val show = multipoint && activeMac != null && others.isNotEmpty()
        b.tvPairedDevicesLabel.visibility = if (show) View.VISIBLE else View.GONE
        b.tvActiveDevice.visibility       = if (show) View.VISIBLE else View.GONE
        b.tvPairedDevicesHint.visibility  = if (show) View.VISIBLE else View.GONE
        b.rgPairedDevices.visibility      = if (show) View.VISIBLE else View.GONE
        if (!show) return

        val activeName = activeMac?.let { pairedDevices[it] ?: shortenMac(it) } ?: getString(R.string.str_unknown_device)
        b.tvActiveDevice.text = getString(R.string.str_now_playing, activeName)

        // Show a context-sensitive hint depending on whether routing is currently available
        b.tvPairedDevicesHint.text = if (canRoute)
            getString(R.string.str_multipoint_hint)
        else
            getString(R.string.str_multipoint_hint_unavailable)

        b.rgPairedDevices.removeAllViews()
        others.forEach { mac ->
            val label = pairedDevices[mac] ?: shortenMac(mac)
            val rb = RadioButton(this).apply {
                id       = View.generateViewId()
                text     = label
                tag      = mac
                // Keep tap enabled so user can still hit the short routing window; retry logic runs in BoseConnection.
                isEnabled = true
                alpha = if (canRoute) 1.0f else 0.65f
            }
            b.rgPairedDevices.addView(rb)
        }
    }


    private fun applyNowPlaying() {
        val sourceName = activeMac?.let { pairedDevices[it] } ?: return run { b.tvNowPlaying.visibility = View.GONE }
        b.tvNowPlaying.text = sourceName
        b.tvNowPlaying.visibility = View.VISIBLE
    }


    // ── Wire UI listeners ─────────────────────────────────────────────────────

    private fun wireListeners() {
        b.btnReconnect.setOnClickListener {
            reconnectJob?.cancel(); reconnectJob = null
            autoReconnectSuppressed = false
            autoReconnectTriggeredForDrop = false
            ensurePermissionsThenConnect()
        }

        b.btnRename.setOnClickListener {
            val cur = b.tvDeviceName.text.toString()
            val input = android.widget.EditText(this).apply { setText(cur) }
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.str_rename_device_title))
                .setView(input)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isNotEmpty() && newName != cur) sendCmd {
                        conn!!.setDeviceName(newName)
                        b.tvDeviceName.text = newName
                    }
                }
                .setNegativeButton(getString(R.string.str_cancel), null)
                .show()
        }

        b.rgModes.setOnCheckedChangeListener { group, checkedId ->
            if (updatingUi) return@setOnCheckedChangeListener
            val idx = group.findViewById<RadioButton>(checkedId)?.tag as? Int ?: return@setOnCheckedChangeListener
            sendCmd {
                conn!!.setModeByIndex(idx)
                currentModeIndex = idx
                // Eagerly read audio settings so CNC, Spatial and Wind Block update in ~200 ms
                // instead of waiting for the full 14-GET fetchAndRefresh (~3 s).
                // updatingUi guard prevents the UI listeners from re-firing during the update.
                try {
                    audioSettings = conn!!.audioSettings()
                    updatingUi = true
                    try { applyCnc(); applySpatial(); b.swWindBlock.isChecked = audioSettings.windBlock }
                    finally { updatingUi = false }
                } catch (_: Exception) {}
            }
        }

        b.sbCnc.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                // invert: UI 10 = max ANC = device 0
                audioSettings = audioSettings.copy(cncLevel = 10 - progress)
                b.tvCncLevel.text = getString(R.string.str_anc_level, progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) = Unit
            override fun onStopTrackingTouch(sb: SeekBar) {
                if (updatingUi) return
                sendCmd { conn!!.setCncLevel(audioSettings.cncLevel) }
            }
        })

        b.rgSpatial.setOnCheckedChangeListener { _, checkedId ->
            if (updatingUi) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                b.rbSpatialRoom.id -> SpatialMode.Room
                b.rbSpatialHead.id -> SpatialMode.Head
                else               -> SpatialMode.Off
            }
            sendCmdFast { conn!!.setSpatial(mode); audioSettings = audioSettings.copy(spatial = mode) }
        }

        b.swWindBlock.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            sendCmdFast { conn!!.setWindBlock(checked); audioSettings = audioSettings.copy(windBlock = checked) }
        }

        b.eqCurveView.onBandChanged = { bandId, value ->
            val tv   = when (bandId) { 0 -> b.tvBassVal; 1 -> b.tvMidVal; else -> b.tvTrebleVal }
            tv.text  = "%+d".format(value)
        }
        b.eqCurveView.onBandReleased = { bandId, value ->
            sendCmdFast { conn!!.setEqBand(bandId, value) }
            eqBands = eqBands.map { if (it.bandId == bandId) it.copy(current = value) else it }
        }

        b.rgSidetone.setOnCheckedChangeListener { _, checkedId ->
            if (updatingUi) return@setOnCheckedChangeListener
            val level = when (checkedId) {
                b.rbSidetoneHigh.id   -> 1
                b.rbSidetoneMedium.id -> 2
                b.rbSidetoneLow.id    -> 3
                else                  -> 0
            }
            sendCmdFast { conn!!.setSidetone(level); sidetone = level }
        }

        b.swMultipoint.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            sendMultipointToggle(checked)
        }

        b.rgPairedDevices.setOnCheckedChangeListener { group, checkedId ->
            if (updatingUi) return@setOnCheckedChangeListener
            val now = System.currentTimeMillis()
            if (sourceSwitchInFlight || now - lastSourceSwitchAtMs < 400L) {
                setStatus(getString(R.string.str_switch_in_progress))
                return@setOnCheckedChangeListener
            }
            val mac = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            sourceSwitchInFlight = true
            lastSourceSwitchAtMs = now
            startRouteAvailabilityProbe()
            sendCmd {
                try {
                    conn!!.switchToDevice(mac)
                    activeMac = try { conn!!.source().second ?: mac } catch (_: Exception) { mac }
                    startRouteAvailabilityProbe(windowMs = 6_000L)
                } finally {
                    sourceSwitchInFlight = false
                    lastSourceSwitchAtMs = System.currentTimeMillis()
                }
            }
        }

        // Media controls

        b.btnPowerOff.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.str_power_off_title))
                .setMessage(getString(R.string.str_power_off_message, b.tvDeviceName.text))
                .setPositiveButton(getString(R.string.str_power_off_confirm_btn)) { _, _ ->
                    autoReconnectSuppressed = true
                    reconnectJob?.cancel(); reconnectJob = null
                    autoReconnectTriggeredForDrop = false
                    sendCmd { conn!!.powerOff() }
                }
                .setNegativeButton(getString(R.string.str_cancel), null)
                .show()
        }


        // Auto Play/Pause + Auto Answer
        b.swAutoPlayPause.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            sendCmdFast { conn!!.setAutoPlayPause(checked); autoPlayPause = checked }
        }
        b.swAutoAnswer.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            sendCmdFast { conn!!.setAutoAnswer(checked); autoAnswer = checked }
        }
        b.swSidetonePersistent.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            sendCmdFast { conn!!.setSidetonePersistent(checked); sidetonePersistent = checked }
        }

        // Pairing mode
        b.btnPairingMode.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.str_pairing_mode_title))
                .setMessage(getString(R.string.str_pairing_mode_message))
                .setPositiveButton(getString(R.string.str_enter_pairing_btn)) { _, _ ->
                    autoReconnectSuppressed = true
                    reconnectJob?.cancel(); reconnectJob = null
                    autoReconnectTriggeredForDrop = false
                    sendCmd { conn!!.enterPairingMode() }
                }
                .setNegativeButton(getString(R.string.str_cancel), null)
                .show()
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Multipoint toggles can briefly drop RFCOMM; treat disconnect as expected and reconnect quietly. */
    private fun sendMultipointToggle(enabled: Boolean) {
        if (conn == null) { Toast.makeText(this, getString(R.string.notif_title_disconnected), Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            try {
                conn!!.setMultipoint(enabled)
                multipoint = enabled
                if (!enabled) canRoute = false
                applyPairedDevices()
                startRouteAvailabilityProbe(windowMs = 10_000L)
                // Give firmware a short settle window before the full state pull.
                delay(600)
                fetchAndRefresh()
            } catch (e: Exception) {
                if (isDisconnectedError(e)) {
                    boseService?.detach()
                    setStatus(getString(R.string.str_reconnecting_after_multipoint))
                    scheduleConservativeReconnect(e)
                    return@launch
                }
                Toast.makeText(this@MainActivity, userFacingErrorMessage(e), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Short high-frequency probe so Switch UI follows the brief firmware routing window. */
    private fun startRouteAvailabilityProbe(windowMs: Long = 8_000L, intervalMs: Long = 1_000L) {
        routeProbeJob?.cancel()
        if (!multipoint || intervalMs <= 0L) {
            canRoute = false
            applyPairedDevices()
            return
        }
        routeProbeJob = lifecycleScope.launch {
            val iterations = (windowMs / intervalMs).toInt().coerceAtLeast(1)
            var lastCanRoute = canRoute
            var lastActiveMac = activeMac
            repeat(iterations) {
                val c = conn ?: return@launch
                try {
                    val nextCanRoute = c.canRoute()
                    var nextActiveMac = activeMac
                    if (nextCanRoute) {
                        val (_, mac) = c.source()
                        nextActiveMac = mac
                    }
                    val changed = nextCanRoute != lastCanRoute || nextActiveMac != lastActiveMac
                    canRoute = nextCanRoute
                    activeMac = nextActiveMac
                    if (changed) {
                        applyPairedDevices()
                        applyNowPlaying()
                        lastCanRoute = nextCanRoute
                        lastActiveMac = nextActiveMac
                    }
                } catch (_: Exception) {
                    // Best-effort probe only: keep current UI state on transient errors.
                }
                delay(intervalMs)
            }
        }
    }

    private fun isDisconnectedError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            val msg = current.message?.lowercase().orEmpty()
            if (current is IOException) return true
            if (
                "broken pipe" in msg ||
                "connection reset" in msg ||
                "socket closed" in msg ||
                "not connected" in msg
            ) return true
            current = current.cause
        }
        return false
    }

    private fun userFacingErrorMessage(error: Throwable): String {
        if (isDisconnectedError(error)) return getString(R.string.str_connection_lost)
        return error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.str_unknown_error)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun scheduleConservativeReconnect(error: Throwable) {
        if (!isDisconnectedError(error)) return
        if (autoReconnectSuppressed || autoReconnectTriggeredForDrop) return

        val adapter = btAdapter ?: return
        val lastMac = rememberedDeviceAddress() ?: return
        val device = try {
            DeviceDiscovery.bondedDevices(adapter).firstOrNull { it.address == lastMac }
        } catch (_: SecurityException) {
            null
        } ?: return

        autoReconnectTriggeredForDrop = true
        reconnectJob?.cancel()
        reconnectJob = lifecycleScope.launch {
            val retryDelaysMs = longArrayOf(2_000L, 10_000L)
            for (delayMs in retryDelaysMs) {
                delay(delayMs)
                if (conn != null) {
                    autoReconnectTriggeredForDrop = false
                    return@launch
                }
                val name = device.name ?: device.address
                setStatus(getString(R.string.str_reconnecting_to, name))
                connectTo(device)
            }
        }
    }

    /** Run a suspending BMAP command, then immediately refresh UI from device. */
    private fun sendCmd(block: suspend () -> Unit) {
        if (conn == null) { Toast.makeText(this, getString(R.string.notif_title_disconnected), Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            try {
                block()
                fetchAndRefresh()
            } catch (e: Exception) {
                if (isDisconnectedError(e)) boseService?.detach()
                scheduleConservativeReconnect(e)
                Toast.makeText(this@MainActivity, userFacingErrorMessage(e), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Fire-and-forget command for pure-toggle ops where local state is updated optimistically.
     * Skips the full 13-GET fetchAndRefresh; saves ~2 s per interaction.
     * No server-side confirmation – error only visible via Toast on failure.
     */
    private fun sendCmdFast(block: suspend () -> Unit) {
        if (conn == null) { Toast.makeText(this, getString(R.string.notif_title_disconnected), Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            try { block() } catch (e: Exception) {
                if (isDisconnectedError(e)) boseService?.detach()
                scheduleConservativeReconnect(e)
                Toast.makeText(this@MainActivity, userFacingErrorMessage(e), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setStatus(msg: String) { b.tvStatus.text = msg }

    private fun shortenMac(mac: String): String {
        val parts = mac.split(":")
        return if (parts.size >= 3) "…" + parts.takeLast(3).joinToString(":") else mac
    }
}
