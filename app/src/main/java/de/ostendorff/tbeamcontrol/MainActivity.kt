package de.ostendorff.tbeamcontrol

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import de.ostendorff.tbeamcontrol.bluetooth.BluetoothSerialService
import de.ostendorff.tbeamcontrol.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : AppCompatActivity(), BluetoothSerialService.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bluetoothAdapter: BluetoothAdapter
    private lateinit var serialService: BluetoothSerialService

    private val pairedDevices = mutableListOf<BluetoothDevice>()
    private val discoveredDevices = mutableListOf<BluetoothDevice>()
    private lateinit var pairedDevicesAdapter: ArrayAdapter<String>

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.GERMANY)

    private val requestPermissionsLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.all { it }) {
                refreshPairedDevices()
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.permissions_required),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val discoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? =
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    device ?: return
                    if (discoveredDevices.none { it.address == device.address } &&
                        pairedDevices.none { it.address == device.address }
                    ) {
                        discoveredDevices.add(device)
                        appendLog(getString(R.string.log_device_found, deviceLabel(device)))
                        refreshDeviceListUi()
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    binding.buttonScan.isEnabled = true
                    binding.buttonScan.text = getString(R.string.scan_new_devices)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        if (adapter == null) {
            Toast.makeText(this, R.string.bluetooth_not_supported, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        bluetoothAdapter = adapter
        serialService = BluetoothSerialService(this)

        binding.textLog.movementMethod = ScrollingMovementMethod()

        pairedDevicesAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf<String>())
        pairedDevicesAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerDevices.adapter = pairedDevicesAdapter

        binding.buttonRefresh.setOnClickListener { ensurePermissionsThen { refreshPairedDevices() } }
        binding.buttonScan.setOnClickListener { ensurePermissionsThen { startDiscovery() } }
        binding.buttonConnect.setOnClickListener { ensurePermissionsThen { connectToSelectedDevice() } }
        binding.buttonDisconnect.setOnClickListener { serialService.disconnect() }
        binding.buttonSend.setOnClickListener { sendCommand() }

        setConnectedUiState(connected = false)
        ensurePermissionsThen { refreshPairedDevices() }

        registerReceiver(discoveryReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND))
        registerReceiver(discoveryReceiver, IntentFilter(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(discoveryReceiver)
        serialService.disconnect()
    }

    // ---------- Berechtigungen ----------

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensurePermissionsThen(action: () -> Unit) {
        if (hasAllPermissions()) {
            action()
        } else {
            requestPermissionsLauncher.launch(requiredPermissions())
        }
    }

    // ---------- Geräteliste ----------

    @SuppressLint("MissingPermission")
    private fun refreshPairedDevices() {
        if (!hasAllPermissions()) return
        pairedDevices.clear()
        pairedDevices.addAll(bluetoothAdapter.bondedDevices)
        discoveredDevices.clear()
        refreshDeviceListUi()
    }

    private fun refreshDeviceListUi() {
        val labels = pairedDevices.map { "${deviceLabel(it)} (${getString(R.string.paired)})" } +
            discoveredDevices.map { deviceLabel(it) }
        pairedDevicesAdapter.clear()
        pairedDevicesAdapter.addAll(labels)
        pairedDevicesAdapter.notifyDataSetChanged()
    }

    @SuppressLint("MissingPermission")
    private fun deviceLabel(device: BluetoothDevice): String {
        val name = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        return if (name.isNullOrBlank()) device.address else "$name (${device.address})"
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery() {
        if (bluetoothAdapter.isDiscovering) {
            bluetoothAdapter.cancelDiscovery()
        }
        discoveredDevices.clear()
        refreshDeviceListUi()
        binding.buttonScan.isEnabled = false
        binding.buttonScan.text = getString(R.string.scanning)
        bluetoothAdapter.startDiscovery()
    }

    private fun selectedDevice(): BluetoothDevice? {
        val index = binding.spinnerDevices.selectedItemPosition
        if (index < 0) return null
        return if (index < pairedDevices.size) {
            pairedDevices[index]
        } else {
            val discoveredIndex = index - pairedDevices.size
            discoveredDevices.getOrNull(discoveredIndex)
        }
    }

    // ---------- Verbindung ----------

    @SuppressLint("MissingPermission")
    private fun connectToSelectedDevice() {
        val device = selectedDevice()
        if (device == null) {
            Toast.makeText(this, R.string.no_device_selected, Toast.LENGTH_SHORT).show()
            return
        }
        if (bluetoothAdapter.isDiscovering) {
            bluetoothAdapter.cancelDiscovery()
        }
        serialService.connect(device)
    }

    private fun sendCommand() {
        val text = binding.editCommand.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (serialService.state != BluetoothSerialService.State.CONNECTED) {
            Toast.makeText(this, R.string.not_connected, Toast.LENGTH_SHORT).show()
            return
        }
        serialService.sendLine(text)
        appendLog("» $text")
        binding.editCommand.setText("")
    }

    private fun setConnectedUiState(connected: Boolean) {
        binding.buttonConnect.isEnabled = !connected
        binding.buttonDisconnect.isEnabled = connected
        binding.buttonSend.isEnabled = connected
        binding.editCommand.isEnabled = connected
    }

    private fun appendLog(line: String) {
        val timestamp = timeFormat.format(java.util.Date())
        binding.textLog.append("[$timestamp] $line\n")
        val scrollAmount = binding.textLog.layout?.getLineTop(binding.textLog.lineCount)?.minus(binding.textLog.height)
        if (scrollAmount != null && scrollAmount > 0) {
            binding.textLog.scrollTo(0, scrollAmount)
        }
    }

    // ---------- BluetoothSerialService.Listener ----------

    override fun onConnecting() {
        binding.textStatus.text = getString(R.string.status_connecting)
    }

    override fun onConnected(deviceName: String) {
        binding.textStatus.text = getString(R.string.status_connected, deviceName)
        setConnectedUiState(connected = true)
        appendLog(getString(R.string.log_connected, deviceName))
    }

    override fun onConnectionFailed(message: String) {
        binding.textStatus.text = getString(R.string.status_disconnected)
        setConnectedUiState(connected = false)
        appendLog(getString(R.string.log_connection_failed, message))
        Log.w("TBeamControl", "Verbindung fehlgeschlagen: $message")
    }

    override fun onDisconnected() {
        binding.textStatus.text = getString(R.string.status_disconnected)
        setConnectedUiState(connected = false)
        appendLog(getString(R.string.log_disconnected))
    }

    override fun onDataReceived(text: String) {
        appendLog("« $text")
    }
}
