package de.ostendorff.tbeamcontrol.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Verwaltet eine klassische Bluetooth-SPP-Verbindung (RFCOMM) zu einem
 * ESP32-basierten Gerät wie dem LilyGo T-Beam.
 *
 * Sobald die Firmware Bluetooth SPP unterstützt (z.B. via BluetoothSerial-Library
 * unter Arduino/ESP-IDF), verhält sich die Verbindung wie ein serieller Port -
 * analog zur bisherigen USB-Verbindung der Windows-App.
 */
class BluetoothSerialService(private val listener: Listener) {

    interface Listener {
        fun onConnecting()
        fun onConnected(deviceName: String)
        fun onConnectionFailed(message: String)
        fun onDisconnected()
        fun onDataReceived(text: String)
    }

    enum class State { NONE, CONNECTING, CONNECTED }

    companion object {
        // Standard-UUID für Serial Port Profile (SPP)
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var state: State = State.NONE
        private set

    private var connectThread: ConnectThread? = null
    private var connectedThread: ConnectedThread? = null

    @SuppressLint("MissingPermission")
    @Synchronized
    fun connect(device: BluetoothDevice) {
        cancelConnectThread()
        cancelConnectedThread()

        state = State.CONNECTING
        listener.onConnecting()

        connectThread = ConnectThread(device)
        connectThread?.start()
    }

    @Synchronized
    fun disconnect() {
        cancelConnectThread()
        cancelConnectedThread()
        state = State.NONE
        mainHandler.post { listener.onDisconnected() }
    }

    /** Sendet einen Text (mit abschließendem Zeilenumbruch) an das T-Beam. */
    fun sendLine(text: String) {
        val payload = if (text.endsWith("\n")) text else "$text\n"
        connectedThread?.write(payload.toByteArray(Charsets.UTF_8))
    }

    private fun cancelConnectThread() {
        connectThread?.cancel()
        connectThread = null
    }

    private fun cancelConnectedThread() {
        connectedThread?.cancel()
        connectedThread = null
    }

    @Synchronized
    private fun connectionEstablished(socket: BluetoothSocket, deviceName: String) {
        cancelConnectThread()
        cancelConnectedThread()

        connectedThread = ConnectedThread(socket)
        connectedThread?.start()

        state = State.CONNECTED
        mainHandler.post { listener.onConnected(deviceName) }
    }

    @Synchronized
    private fun connectionFailed(message: String) {
        state = State.NONE
        mainHandler.post { listener.onConnectionFailed(message) }
    }

    @Synchronized
    private fun connectionLost() {
        state = State.NONE
        mainHandler.post { listener.onDisconnected() }
    }

    @SuppressLint("MissingPermission")
    private inner class ConnectThread(private val device: BluetoothDevice) : Thread() {

        private var socket: BluetoothSocket? = null

        override fun run() {
            val tmpSocket = try {
                device.createRfcommSocketToServiceRecord(SPP_UUID)
            } catch (e: IOException) {
                connectionFailed("Socket konnte nicht erstellt werden: ${e.message}")
                return
            }
            socket = tmpSocket

            try {
                tmpSocket.connect()
            } catch (e: IOException) {
                try {
                    tmpSocket.close()
                } catch (_: IOException) {
                }
                connectionFailed("Verbindung fehlgeschlagen: ${e.message}")
                return
            }

            val name = try {
                device.name ?: device.address
            } catch (_: SecurityException) {
                device.address
            }
            connectionEstablished(tmpSocket, name)
        }

        fun cancel() {
            try {
                socket?.close()
            } catch (_: IOException) {
            }
        }
    }

    private inner class ConnectedThread(private val socket: BluetoothSocket) : Thread() {

        private val inputStream: InputStream = socket.inputStream
        private val outputStream: OutputStream = socket.outputStream
        private val lineBuffer = StringBuilder()

        @Volatile
        private var running = true

        override fun run() {
            val buffer = ByteArray(1024)
            while (running) {
                val bytesRead = try {
                    inputStream.read(buffer)
                } catch (e: IOException) {
                    if (running) connectionLost()
                    return
                }
                if (bytesRead <= 0) continue

                val chunk = String(buffer, 0, bytesRead, Charsets.UTF_8)
                for (c in chunk) {
                    if (c == '\n') {
                        val line = lineBuffer.toString().trimEnd('\r')
                        lineBuffer.clear()
                        mainHandler.post { listener.onDataReceived(line) }
                    } else {
                        lineBuffer.append(c)
                    }
                }
            }
        }

        fun write(bytes: ByteArray) {
            try {
                outputStream.write(bytes)
                outputStream.flush()
            } catch (e: IOException) {
                connectionLost()
            }
        }

        fun cancel() {
            running = false
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }
}
