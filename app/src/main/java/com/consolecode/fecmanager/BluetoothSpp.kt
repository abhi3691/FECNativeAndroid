package com.consolecode.fecmanager

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.UUID

class BluetoothSpp(private val adapter: BluetoothAdapter?) {
    companion object {
        // Standard Bluetooth Serial Port Profile UUID used by HC-05.
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var readerThread: Thread? = null
    private val incomingLines = LinkedBlockingQueue<String>()

    @SuppressLint("MissingPermission")
    suspend fun pairedDevices(): List<BluetoothDevice> = withContext(Dispatchers.IO) {
        adapter?.bondedDevices?.toList()?.sortedBy { it.name ?: it.address } ?: emptyList()
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        disconnect()
        incomingLines.clear()
        adapter?.cancelDiscovery()
        val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
        s.connect()
        socket = s
        readerThread = Thread {
            try {
                val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                while (!Thread.currentThread().isInterrupted && s.isConnected) {
                    val line = reader.readLine() ?: break
                    incomingLines.offer(line.trim())
                }
            } catch (_: Exception) {
                incomingLines.offer("")
            } finally {
                try { s.close() } catch (_: Exception) {}
                if (socket === s) socket = null
            }
        }.apply {
            name = "FEC-HC05-reader"
            start()
        }
    }

    suspend fun readLine(): String? = withContext(Dispatchers.IO) {
        while (isConnected()) {
            val line = incomingLines.poll(250, TimeUnit.MILLISECONDS)
            if (line == null) continue
            if (line.isEmpty()) return@withContext null
            return@withContext line
        }
        null
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice, onLine: (String) -> Unit, onState: (String) -> Unit) =
        withContext(Dispatchers.IO) {
            disconnect()
            onState("Connecting to ${device.name ?: device.address}…")
            adapter?.cancelDiscovery()
            val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            socket = s
            onState("Connected: ${device.name ?: device.address}")
            readerThread = Thread {
                try {
                    val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                    while (!Thread.currentThread().isInterrupted && s.isConnected) {
                        val line = reader.readLine() ?: break
                        onLine(line.trim())
                    }
                } catch (e: Exception) {
                    onState("Bluetooth receive error: ${e.message ?: "connection lost"}")
                } finally {
                    try { s.close() } catch (_: Exception) {}
                    if (socket === s) socket = null
                    onState("Disconnected")
                }
            }.apply { name = "FEC-HC05-reader"; start() }
        }

    suspend fun send(line: String) = withContext(Dispatchers.IO) {
        val s = socket ?: error("Bluetooth is not connected.")
        synchronized(s) {
            s.outputStream.write((line.trimEnd('\r', '\n') + "\n").toByteArray(Charsets.UTF_8))
            s.outputStream.flush()
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        try { readerThread?.interrupt() } catch (_: Exception) {}
        readerThread = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    fun isConnected(): Boolean = socket?.isConnected == true
}
