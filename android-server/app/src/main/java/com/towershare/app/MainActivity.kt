package com.towershare.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.towershare.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var sessionStore: CloudSessionStore
    private lateinit var syncManager: FirebaseSyncManager

    private var pendingStartCloudAfterPermission = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (pendingStartCloudAfterPermission) {
            pendingStartCloudAfterPermission = false
            startCloudService()
        } else if (allGranted) {
            startBluetoothService()
        } else {
            Toast.makeText(this, getString(R.string.perm_bt_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sessionStore = CloudSessionStore(this)
        syncManager = FirebaseSyncManager(this)

        initModeSelection()
        setupListeners()
        refreshAllStates()
    }

    override fun onResume() {
        super.onResume()
        checkOverlayPermissionStatus()
        updateBatteryButtonStatus()
        refreshAllStates()

        BluetoothServerService.onStateChanged = { running, connected, deviceName ->
            runOnUiThread {
                updateBluetoothUiState(running, connected, deviceName)
            }
        }

        CloudSyncService.onStateChanged = { running, connected, message ->
            runOnUiThread {
                updateCloudUiState(running, connected, message)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        BluetoothServerService.onStateChanged = null
        CloudSyncService.onStateChanged = null
    }

    private fun initModeSelection() {
        val checkedId = when (sessionStore.syncMode) {
            CloudSessionStore.MODE_CLOUD -> R.id.btnModeCloud
            CloudSessionStore.MODE_BT_CHROME -> R.id.btnModeBtChrome
            else -> R.id.btnModeBtWindows
        }
        binding.toggleMode.check(checkedId)
        applyModeVisibility(sessionStore.syncMode)

        binding.etSupabaseUrl.setText(sessionStore.firebaseDbUrl)
        binding.etSupabaseKey.setText(sessionStore.firebaseApiKey)
        binding.etCloudUsername.setText(sessionStore.username)

        if (!sessionStore.hasCloudConfig()) {
            binding.layoutSupabaseConfig.visibility = View.VISIBLE
        }

        binding.switchAutoBoot.isChecked = sessionStore.autoStartOnBoot
        binding.switchDirectClipboard.isChecked = sessionStore.directClipboardEnabled
        binding.tvDirectAdbHint.visibility =
            if (sessionStore.directClipboardEnabled) View.VISIBLE else View.GONE
    }

    private fun applyModeVisibility(mode: String) {
        if (mode == CloudSessionStore.MODE_CLOUD) {
            binding.cardBluetooth.visibility = View.GONE
            binding.cardCloud.visibility = View.VISIBLE
        } else {
            binding.cardBluetooth.visibility = View.VISIBLE
            binding.cardCloud.visibility = View.GONE
            binding.tvBluetoothModeTitle.text = if (mode == CloudSessionStore.MODE_BT_CHROME) {
                "Bluetooth LE → Extensión Chrome (Notas BLE)"
            } else {
                "Bluetooth → App Windows (.NET)"
            }
            updateBluetoothUiState(
                BluetoothServerService.isRunning,
                BluetoothServerService.isConnected,
                BluetoothServerService.connectedDeviceName
            )
        }
    }

    private fun setupListeners() {
        binding.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newMode = when (checkedId) {
                R.id.btnModeCloud -> CloudSessionStore.MODE_CLOUD
                R.id.btnModeBtChrome -> CloudSessionStore.MODE_BT_CHROME
                else -> CloudSessionStore.MODE_BT_WINDOWS
            }
            sessionStore.syncMode = newMode
            applyModeVisibility(newMode)

            // Si Bluetooth ya estaba activo en el otro perfil, cambiar el socket automáticamente
            if (sessionStore.isBluetoothMode(newMode) &&
                BluetoothServerService.isRunning &&
                BluetoothServerService.activeBtMode != newMode
            ) {
                startBluetoothService()
            }
        }

        // --- Modo Bluetooth ---
        binding.btnToggleService.setOnClickListener {
            if (BluetoothServerService.isRunning) {
                stopBluetoothService()
            } else {
                ensureOverlayBeforeStarting { checkAndStartBluetoothService() }
            }
        }

        // --- Modo Nube ---
        binding.btnToggleSupabaseConfig.setOnClickListener {
            binding.layoutSupabaseConfig.visibility =
                if (binding.layoutSupabaseConfig.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.btnCloudLogin.setOnClickListener {
            performCloudLogin()
        }

        binding.btnToggleCloudService.setOnClickListener {
            if (CloudSyncService.isRunning) {
                stopCloudService()
            } else {
                ensureOverlayBeforeStarting { checkAndStartCloudService() }
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnCloudLogout.setOnClickListener {
            performCloudLogout()
        }

        // --- Permisos y ajustes ---
        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnOpenBluetooth.setOnClickListener {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            startActivity(intent)
        }

        binding.switchAutoBoot.setOnCheckedChangeListener { _, isChecked ->
            sessionStore.autoStartOnBoot = isChecked
        }

        binding.switchDirectClipboard.setOnCheckedChangeListener { _, isChecked ->
            sessionStore.directClipboardEnabled = isChecked
            binding.tvDirectAdbHint.visibility = if (isChecked) View.VISIBLE else View.GONE
        }
    }

    private fun ensureOverlayBeforeStarting(onContinue: () -> Unit) {
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Copia Automática en Segundo Plano")
                .setMessage("Para que el texto enviado desde tu computadora se copie automáticamente en este celular sin tener que abrir la app, autoriza el permiso 'Aparecer encima'.\n\n¿Deseas activarlo ahora?")
                .setPositiveButton("Activar Permiso") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
                .setNegativeButton("Continuar") { _, _ ->
                    onContinue()
                }
                .show()
        } else {
            onContinue()
        }
    }

    private fun performCloudLogin() {
        val url = binding.etSupabaseUrl.text?.toString()?.trim()?.trimEnd('/') ?: ""
        val key = binding.etSupabaseKey.text?.toString()?.trim() ?: ""
        val user = binding.etCloudUsername.text?.toString()?.trim() ?: ""
        val password = binding.etCloudPassword.text?.toString() ?: ""

        if (url.isEmpty() || key.isEmpty()) {
            binding.layoutSupabaseConfig.visibility = View.VISIBLE
            Toast.makeText(this, "Ingresa la URL de Firebase DB y Web API Key.", Toast.LENGTH_SHORT).show()
            return
        }
        if (user.isEmpty() || password.isEmpty()) {
            Toast.makeText(this, "Ingresa tu usuario y contraseña.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnCloudLogin.isEnabled = false
        binding.btnCloudLogin.text = "Conectando..."

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    syncManager.login(url, key, user, password)
                }
                binding.etSupabaseUrl.setText(sessionStore.firebaseDbUrl)
                binding.etCloudPassword.setText("")
                Toast.makeText(this@MainActivity, "Sesión iniciada correctamente", Toast.LENGTH_SHORT).show()
                refreshAllStates()
                ensureOverlayBeforeStarting { checkAndStartCloudService() }
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(
                    this@MainActivity,
                    "Error al iniciar sesión: ${e.message ?: "Verifica credenciales"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.btnCloudLogin.isEnabled = true
                binding.btnCloudLogin.text = "Iniciar Sesión y Conectar Nube"
            }
        }
    }

    private fun performCloudLogout() {
        stopCloudService()
        lifecycleScope.launch(Dispatchers.IO) {
            syncManager.logout()
            withContext(Dispatchers.Main) {
                refreshAllStates()
                Toast.makeText(this@MainActivity, "Sesión cerrada", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun checkAndStartBluetoothService() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            pendingStartCloudAfterPermission = false
            permissionLauncher.launch(permissionsToRequest.toTypedArray())
        } else {
            startBluetoothService()
        }
    }

    private fun checkAndStartCloudService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStartCloudAfterPermission = true
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        } else {
            startCloudService()
        }
    }

    private fun startBluetoothService() {
        if (CloudSyncService.isRunning) {
            stopCloudService()
        }
        val mode = if (sessionStore.isBluetoothMode(sessionStore.syncMode)) {
            sessionStore.syncMode
        } else {
            CloudSessionStore.MODE_BT_WINDOWS
        }
        val intent = Intent(this, BluetoothServerService::class.java).apply {
            action = BluetoothServerService.ACTION_START
            putExtra(BluetoothServerService.EXTRA_BT_MODE, mode)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopBluetoothService() {
        val intent = Intent(this, BluetoothServerService::class.java).apply {
            action = BluetoothServerService.ACTION_STOP
        }
        startService(intent)
    }

    private fun startCloudService() {
        if (BluetoothServerService.isRunning) {
            stopBluetoothService()
        }
        val intent = Intent(this, CloudSyncService::class.java).apply {
            action = CloudSyncService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopCloudService() {
        val intent = Intent(this, CloudSyncService::class.java).apply {
            action = CloudSyncService.ACTION_STOP
        }
        startService(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun updateBatteryButtonStatus() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            binding.btnBatteryOptimization.isEnabled = false
            binding.btnBatteryOptimization.text = "🔋 Ahorro de batería desactivado ✅"
        } else {
            binding.btnBatteryOptimization.isEnabled = true
            binding.btnBatteryOptimization.text = "🔋 Evitar ahorro de batería (Doze)"
        }
    }

    private fun checkOverlayPermissionStatus() {
        if (Settings.canDrawOverlays(this)) {
            binding.tvOverlayStatus.text = "Estado: Concedido (Copia Automática Activa) \u2705"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            binding.btnGrantOverlay.isEnabled = false
            binding.btnGrantOverlay.text = "Permiso Concedido"
        } else {
            binding.tvOverlayStatus.text = "Estado: Pendiente de autorización \u26A0\uFE0F"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
            binding.btnGrantOverlay.isEnabled = true
            binding.btnGrantOverlay.text = getString(R.string.btn_grant_overlay)
        }
    }

    private fun refreshAllStates() {
        updateBluetoothUiState(
            BluetoothServerService.isRunning,
            BluetoothServerService.isConnected,
            BluetoothServerService.connectedDeviceName
        )
        updateCloudUiState(
            CloudSyncService.isRunning,
            CloudSyncService.isConnected,
            CloudSyncService.statusText
        )
    }

    private fun updateBluetoothUiState(running: Boolean, connected: Boolean, deviceName: String?) {
        val isChromeMode = (if (running) BluetoothServerService.activeBtMode else sessionStore.syncMode) ==
            CloudSessionStore.MODE_BT_CHROME

        if (!running) {
            binding.tvStatus.text = getString(R.string.status_server_stopped)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            binding.tvDevice.text = if (isChromeMode) {
                "Modo BLE (GATT) listo para conectar directo desde 'Notas' en Chrome"
            } else {
                "Perfil dedicado listo para la app nativa de Windows (.NET)"
            }
            binding.btnToggleService.text = getString(R.string.btn_start_service)
        } else if (connected) {
            binding.tvStatus.text = getString(R.string.status_connected, deviceName ?: "PC")
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            binding.tvDevice.text = if (isChromeMode) {
                "Sincronizando vía BLE GATT con Chrome (Notas)"
            } else {
                "Sincronizando en tiempo real con Windows (.NET)"
            }
            binding.btnToggleService.text = getString(R.string.btn_stop_service)
        } else {
            binding.tvStatus.text = getString(R.string.status_server_running)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
            binding.tvDevice.text = if (isChromeMode) {
                "Pulsa 'Conectar' en la pestaña 'Notas' de Chrome (BLE sin puertos COM)"
            } else {
                "Esperando que presiones 'Conectar' en la app de Windows"
            }
            binding.btnToggleService.text = getString(R.string.btn_stop_service)
        }
    }

    private fun updateCloudUiState(running: Boolean, connected: Boolean, message: String) {
        val loggedIn = sessionStore.hasCloudConfig() && sessionStore.hasSavedSession()

        if (!loggedIn) {
            binding.layoutCloudLogin.visibility = View.VISIBLE
            binding.layoutCloudControls.visibility = View.GONE
            binding.tvCloudStatus.text = "Sin sesión activa"
            binding.tvCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
            binding.tvCloudUser.text = "Configura tu proyecto Firebase e inicia sesión."
            return
        }

        binding.layoutCloudLogin.visibility = View.GONE
        binding.layoutCloudControls.visibility = View.VISIBLE
        binding.tvCloudUser.text = "Usuario: ${sessionStore.username.ifEmpty { "Autenticado" }}"

        if (!running) {
            binding.tvCloudStatus.text = "Servicio Nube detenido"
            binding.tvCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            binding.btnToggleCloudService.text = getString(R.string.btn_start_cloud)
        } else if (connected) {
            binding.tvCloudStatus.text = message
            binding.tvCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            binding.btnToggleCloudService.text = getString(R.string.btn_stop_cloud)
        } else {
            binding.tvCloudStatus.text = message
            binding.tvCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
            binding.btnToggleCloudService.text = getString(R.string.btn_stop_cloud)
        }
    }
}
