package com.kocret.sequencer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

class KocretMidiManager(
    private val context: Context,
    private val engine: KocretAudioEngine,
    private val onDevicesChanged: (List<String>) -> Unit
) {
    companion object {
        private val BLE_MIDI_SERVICE_UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
    }

    private val handler = Handler(Looper.getMainLooper())
    private val midiManager: MidiManager? = context.getSystemService(Context.MIDI_SERVICE) as? MidiManager
    private val openDevices = mutableListOf<MidiDevice>()
    private val openOutPorts = mutableListOf<MidiOutputPort>()
    private val openInPorts = mutableListOf<MidiInputPort>()
    private val connectedNames = LinkedHashSet<String>()
    private var bleScanCallback: ScanCallback? = null

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            connectMidiDeviceInfo(device)
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            refreshDevices()
        }
    }

    fun start() {
        val mm = midiManager ?: return
        mm.registerDeviceCallback(deviceCallback, handler)
        engine.onSendMidiClockPulse = { sendMidiClockByte(0xF8.toByte()) }
        refreshDevices()
    }

    fun stop() {
        stopBleScan()
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (_: Throwable) {
        }
        for (p in openOutPorts) try { p.close() } catch (_: Throwable) {}
        for (p in openInPorts) try { p.close() } catch (_: Throwable) {}
        for (d in openDevices) try { d.close() } catch (_: Throwable) {}
        openOutPorts.clear()
        openInPorts.clear()
        openDevices.clear()
    }

    @Suppress("DEPRECATION")
    fun refreshDevices() {
        val mm = midiManager ?: return
        connectedNames.clear()
        val infos = mm.devices
        for (info in infos) {
            connectMidiDeviceInfo(info)
        }
        onDevicesChanged(connectedNames.toList())
    }

    private fun connectMidiDeviceInfo(info: MidiDeviceInfo) {
        val mm = midiManager ?: return
        val name = info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "MIDI Device"
        connectedNames.add(name)
        onDevicesChanged(connectedNames.toList())

        mm.openDevice(info, { device ->
            if (device == null) return@openDevice
            openDevices.add(device)
            for (i in 0 until info.outputPortCount) {
                val outPort = device.openOutputPort(i) ?: continue
                outPort.connect(object : MidiReceiver() {
                    override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                        parseMidiBytes(msg, offset, count)
                    }
                })
                openOutPorts.add(outPort)
            }
            for (i in 0 until info.inputPortCount) {
                val inPort = device.openInputPort(i) ?: continue
                openInPorts.add(inPort)
            }
        }, handler)
    }

    private fun parseMidiBytes(data: ByteArray, offset: Int, count: Int) {
        var idx = offset
        val end = offset + count
        while (idx < end) {
            val status = data[idx].toInt() and 0xFF
            if ((status and 0x80) == 0) {
                idx++
                continue
            }
            val msgType = status and 0xF0
            val ch = (status and 0x0F) + 1
            if (msgType == 0x90 && idx + 2 < end) {
                val note = data[idx + 1].toInt() and 0x7F
                val vel = data[idx + 2].toInt() and 0x7F
                if (vel > 0) {
                    engine.handleIncomingMidiNote(note, vel, ch)
                }
                idx += 3
            } else if ((msgType == 0x80 || msgType == 0xA0 || msgType == 0xB0 || msgType == 0xE0) && idx + 2 < end) {
                idx += 3
            } else if ((msgType == 0xC0 || msgType == 0xD0) && idx + 1 < end) {
                idx += 2
            } else {
                idx++
            }
        }
    }

    private fun sendMidiClockByte(b: Byte) {
        val pkt = byteArrayOf(b)
        for (p in openInPorts) {
            try {
                p.send(pkt, 0, 1)
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun scanBleMidiDevices(onFound: (BluetoothDevice, String) -> Unit, onError: (String) -> Unit) {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onError("Bluetooth belum aktif. Nyalakan Bluetooth di HP terlebih dahulu.")
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            onError("BLE Scanner tidak tersedia.")
            return
        }
        stopBleScan()
        val seen = HashSet<String>()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BLE_MIDI_SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                if (seen.add(dev.address)) {
                    val label = try {
                        dev.name ?: result.scanRecord?.deviceName ?: "BLE MIDI (${dev.address})"
                    } catch (_: Throwable) {
                        "BLE MIDI (${dev.address})"
                    }
                    handler.post { onFound(dev, label) }
                }
            }
        }
        bleScanCallback = cb
        try {
            scanner.startScan(listOf(filter), settings, cb)
            handler.postDelayed({ stopBleScan() }, 10000)
        } catch (t: Throwable) {
            onError("Izin Bluetooth Scan dibutuhkan (${t.message}).")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        val cb = bleScanCallback ?: return
        bleScanCallback = null
        try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBleMidiDevice(device: BluetoothDevice, label: String) {
        val mm = midiManager ?: return
        stopBleScan()
        engine.notifyStatus("Menghubungkan BLE MIDI: $label...")
        mm.openBluetoothDevice(device, { midiDev ->
            if (midiDev == null) {
                engine.notifyStatus("Gagal menghubungkan BLE MIDI: $label")
                return@openBluetoothDevice
            }
            openDevices.add(midiDev)
            connectedNames.add("$label (BLE)")
            onDevicesChanged(connectedNames.toList())
            val info = midiDev.info
            for (i in 0 until info.outputPortCount) {
                val outPort = midiDev.openOutputPort(i) ?: continue
                outPort.connect(object : MidiReceiver() {
                    override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                        parseMidiBytes(msg, offset, count)
                    }
                })
                openOutPorts.add(outPort)
            }
            engine.notifyStatus("BLE MIDI terhubung: $label")
        }, handler)
    }
}
