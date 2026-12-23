package org.sdrppbrown.sdrppbrown

import android.Manifest
import android.annotation.SuppressLint
import android.app.NativeActivity
import android.app.PendingIntent
import android.app.PendingIntent.FLAG_MUTABLE
import android.bluetooth.BluetoothSocket.TYPE_SCO
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.PermissionChecker
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import org.xmlpull.v1.XmlPullParser


private const val ACTION_USB_PERMISSION = "org.sdrppbrown.sdrppbrown.USB_PERMISSION";

class MainActivity : NativeActivity(), SensorEventListener {
    private lateinit var audioManager: AudioManager
    private lateinit var toneG: ToneGenerator
    private lateinit var thisCacheDir: String
    private val TAG: String = "SDR++Brown";
    public var usbManager: UsbManager? = null;
    public var SDR_device: UsbDevice? = null;
    public var SDR_conn: UsbDeviceConnection? = null;
    public var SDR_VID: Int = -1;
    public var SDR_PID: Int = -1;
    public var SDR_FD: Int = -1;
    public var density: Float = 1.0f;
    var batteryManager: BatteryManager? = null;

    private val usbConnections = HashMap<Pair<Int, Int>, UsbDeviceConnection>()
    private val usbPermissionQueue = java.util.ArrayDeque<UsbDevice>()
    private var usbPermissionReceiverRegistered = false
    private var usbPermissionInFlight = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION != intent.action) return
            val dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice
            synchronized(this@MainActivity) {
                if (dev != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    rememberUsbDevice(dev)
                    Log.w("SDR++", "USB permission granted: ${dev.vendorId}:${dev.productId}")
                } else {
                    Log.w("SDR++", "USB permission denied or device missing")
                }
                usbPermissionInFlight = false
            }
            requestNextUsbPermission()
            hideSystemBars()
        }
    }

    private fun rememberUsbDevice(dev: UsbDevice) {
        val conn = usbManager?.openDevice(dev) ?: return
        val key = Pair(dev.vendorId, dev.productId)
        usbConnections.remove(key)?.close()
        usbConnections[key] = conn

        // Preserve the legacy single-device fields for older source modules.
        if (SDR_conn == null) {
            SDR_device = dev
            SDR_conn = conn
            SDR_VID = dev.vendorId
            SDR_PID = dev.productId
            SDR_FD = conn.fileDescriptor
        }
    }

    @Synchronized
    private fun requestNextUsbPermission() {
        if (usbPermissionInFlight) return
        if (usbPermissionQueue.isEmpty()) {
            if (usbPermissionReceiverRegistered) {
                try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
                usbPermissionReceiverRegistered = false
            }
            permissionsPassed.add(PERMISSION_REQUEST_CODE + 1)
            if (autoPermissionProceed) proceedWithPermissions()
            return
        }

        val dev = usbPermissionQueue.removeFirst()
        usbPermissionInFlight = true
        try {
            usbManager!!.requestPermission(dev, makeUsbPermissionIntent())
        } catch (e: Exception) {
            Log.e("SDR++", "USB permission request failed for $dev: ${e.message}")
            usbPermissionInFlight = false
            requestNextUsbPermission()
        }
    }

    // Native rendering can call this from a non-UI thread. Dispatch all USB
    // permission/UI work to Android's main thread and report that refresh is pending.
    fun refreshMalachiteUsb(): Int {
        runOnUiThread { refreshMalachiteUsbOnUiThread() }
        return 1
    }

    @Synchronized
    fun getMalachiteUsbDiagnostics(): String {
        val out = StringBuilder()
        val manager = (getSystemService(USB_SERVICE) as? UsbManager)
            ?: return "USB MANAGER: unavailable"
        usbManager = manager
        val devices = manager.deviceList.values
        out.append("MALACHITE DSP3 FULL DIAGNOSTIC\\n")
        out.append("USB HOST devices: ").append(devices.size).append('\\n')
        val dev = devices.firstOrNull { it.vendorId == 0xffff && it.productId == 0x0737 }
        if (dev == null) {
            out.append("RESULT: DSP3 FFFF:0737 NOT FOUND by USB HOST\\n")
            return out.toString()
        }
        val hasPermission = manager.hasPermission(dev)
        out.append("DEVICE: ").append(dev.deviceName)
            .append(" VID:PID=").append("%04X:%04X".format(dev.vendorId, dev.productId))
            .append(" product=").append(dev.productName)
            .append(" manufacturer=").append(dev.manufacturerName)
            .append(" interfaces=").append(dev.interfaceCount)
            .append(" permission=").append(hasPermission).append('\\n')
        if (!hasPermission) {
            out.append("STOP: grant Android USB permission, then run diagnostic again.\\n")
            return out.toString()
        }

        val key = Pair(0xffff, 0x0737)
        val conn = usbConnections[key] ?: manager.openDevice(dev)
        if (conn == null) {
            out.append("USB CONNECTION: openDevice FAILED\\n")
            return out.toString()
        }
        out.append("USB CONNECTION: openDevice OK fd=").append(conn.fileDescriptor).append('\\n')

        out.append("\\n[1] USB INTERFACE INVENTORY\\n")
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            val cls = when (intf.interfaceClass) {
                0x02 -> "CDC_COMM"
                0x0A -> "CDC_DATA"
                0x01 -> "USB_AUDIO"
                else -> "CLASS_" + intf.interfaceClass
            }
            out.append("IF index=").append(i).append(" id=").append(intf.id)
                .append(" alt=").append(intf.alternateSetting)
                .append(" class=").append(intf.interfaceClass).append("(").append(cls).append(")")
                .append(" sub=").append(intf.interfaceSubclass)
                .append(" proto=").append(intf.interfaceProtocol)
                .append(" endpoints=").append(intf.endpointCount).append('\\n')
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                val dir = if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) "IN" else "OUT"
                val type = when (ep.type) {
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CONTROL"
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOCHRONOUS"
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_INT -> "INTERRUPT"
                    else -> "UNKNOWN"
                }
                out.append("  EP addr=0x").append("%02X".format(ep.address))
                    .append(" ").append(dir).append(" ").append(type)
                    .append(" maxPacket=").append(ep.maxPacketSize)
                    .append(" interval=").append(ep.interval).append('\\n')
            }
        }

        out.append("\\n[2] RAW CONFIGURATION DESCRIPTORS\\n")
        try {
            val header = ByteArray(9)
            val headerLen = conn.controlTransfer(0x80, 6, 0x0200, 0, header, header.size, 1000)
            if (headerLen >= 9) {
                val total = (header[2].toInt() and 0xff) or ((header[3].toInt() and 0xff) shl 8)
                val size = total.coerceIn(9, 8192)
                val raw = ByteArray(size)
                val got = conn.controlTransfer(0x80, 6, 0x0200, 0, raw, size, 1500)
                out.append("CONFIG descriptor bytes=").append(got).append(" declared=").append(total).append('\\n')
                if (got > 0) {
                    var offset = 0
                    var currentIf = -1
                    var currentAlt = -1
                    while (offset + 2 <= got) {
                        val len = raw[offset].toInt() and 0xff
                        val type = raw[offset + 1].toInt() and 0xff
                        if (len < 2 || offset + len > got) {
                            out.append("Descriptor parse stopped at offset=").append(offset).append(" len=").append(len).append('\\n')
                            break
                        }
                        when (type) {
                            0x04 -> if (len >= 9) {
                                currentIf = raw[offset + 2].toInt() and 0xff
                                currentAlt = raw[offset + 3].toInt() and 0xff
                                out.append("IF_DESC number=").append(currentIf)
                                    .append(" alt=").append(currentAlt)
                                    .append(" class=").append(raw[offset + 5].toInt() and 0xff)
                                    .append(" subclass=").append(raw[offset + 6].toInt() and 0xff)
                                    .append(" protocol=").append(raw[offset + 7].toInt() and 0xff)
                                    .append(" endpoints=").append(raw[offset + 4].toInt() and 0xff).append('\\n')
                            }
                            0x05 -> if (len >= 7) {
                                val addr = raw[offset + 2].toInt() and 0xff
                                val attr = raw[offset + 3].toInt() and 0xff
                                val packet = (raw[offset + 4].toInt() and 0xff) or
                                    ((raw[offset + 5].toInt() and 0xff) shl 8)
                                val transfer = when (attr and 0x03) {
                                    0 -> "CONTROL"; 1 -> "ISO"; 2 -> "BULK"; else -> "INTERRUPT"
                                }
                                out.append("EP_DESC IF=").append(currentIf).append(" alt=").append(currentAlt)
                                    .append(" addr=0x").append("%02X".format(addr))
                                    .append(" type=").append(transfer)
                                    .append(" maxPacketRaw=").append(packet)
                                    .append(" interval=").append(raw[offset + 6].toInt() and 0xff).append('\\n')
                            }
                            0x24, 0x25 -> {
                                out.append("AUDIO_CLASS_DESC type=0x").append("%02X".format(type))
                                    .append(" IF=").append(currentIf).append(" alt=").append(currentAlt)
                                    .append(" bytes=").append((0 until len).joinToString(" ") {
                                        "%02X".format(raw[offset + it].toInt() and 0xff)
                                    }).append('\\n')
                            }
                        }
                        offset += len
                    }
                }
            } else {
                out.append("CONFIG descriptor read FAILED code=").append(headerLen).append('\\n')
            }
        } catch (e: Exception) {
            out.append("CONFIG descriptor exception: ").append(e.javaClass.simpleName)
                .append(": ").append(e.message).append('\\n')
        }

        out.append("\\n[3] INTERFACE OWNERSHIP TEST\\n")
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            if (intf.interfaceClass == 0x01) {
                out.append("IF").append(intf.id).append(": SKIPPED (USB Audio framework may own this path)\\n")
                continue
            }
            var claimed = false
            try {
                claimed = conn.claimInterface(intf, true)
                out.append("IF").append(intf.id).append(": claim=").append(claimed)
                if (claimed) {
                    conn.releaseInterface(intf)
                    out.append(" release=OK")
                }
                out.append('\\n')
            } catch (e: Exception) {
                out.append("IF").append(intf.id).append(": claim EXCEPTION ")
                    .append(e.javaClass.simpleName).append(": ").append(e.message).append('\\n')
                if (claimed) try { conn.releaseInterface(intf) } catch (_: Exception) {}
            }
        }

        out.append("\\n[4] CAT READ-ONLY TEST\\n")
        fun readCatReply(input: android.hardware.usb.UsbEndpoint): String {
            val bytes = ByteArray(256)
            val reply = StringBuilder()
            val deadline = android.os.SystemClock.elapsedRealtime() + 700
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val n = conn.bulkTransfer(input, bytes, bytes.size, 120)
                if (n > 0) {
                    reply.append(String(bytes, 0, n, Charsets.US_ASCII))
                    if (reply.contains(";")) break
                }
            }
            return reply.toString().take(128)
        }
        if (dev.interfaceCount > 1) {
            val control = dev.getInterface(0)
            val data = dev.getInterface(1)
            val input = (0 until data.endpointCount).map { data.getEndpoint(it) }
                .firstOrNull { it.type == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction == android.hardware.usb.UsbConstants.USB_DIR_IN }
            val output = (0 until data.endpointCount).map { data.getEndpoint(it) }
                .firstOrNull { it.type == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction == android.hardware.usb.UsbConstants.USB_DIR_OUT }
            if (control.interfaceClass == 0x02 && data.interfaceClass == 0x0A && input != null && output != null) {
                var c = false
                var d = false
                try {
                    c = conn.claimInterface(control, true)
                    d = c && conn.claimInterface(data, true)
                    out.append("CDC claim control=").append(c).append(" data=").append(d).append('\\n')
                    if (c && d) {
                        for (baud in intArrayOf(19200, 115200)) {
                            val coding = byteArrayOf(
                                (baud and 0xff).toByte(), ((baud shr 8) and 0xff).toByte(),
                                ((baud shr 16) and 0xff).toByte(), ((baud shr 24) and 0xff).toByte(),
                                0, 0, 8
                            )
                            val set = conn.controlTransfer(0x21, 0x20, 0, control.id, coding, coding.size, 1000)
                            conn.controlTransfer(0x21, 0x22, 3, control.id, null, 0, 500)
                            out.append("CAT ").append(baud).append(" 8N1 lineCoding=").append(set)
                            val drain = ByteArray(128)
                            repeat(3) { conn.bulkTransfer(input, drain, drain.size, 30) }
                            val idCommand = "ID;".toByteArray(Charsets.US_ASCII)
                            val idWrite = conn.bulkTransfer(output, idCommand, idCommand.size, 500)
                            val idReply = if (idWrite == idCommand.size) readCatReply(input) else ""
                            out.append(" ID tx=").append(idWrite).append(" rx='").append(idReply.trim()).append("'")
                            repeat(3) { conn.bulkTransfer(input, drain, drain.size, 30) }
                            val faCommand = "FA;".toByteArray(Charsets.US_ASCII)
                            val faWrite = conn.bulkTransfer(output, faCommand, faCommand.size, 500)
                            val faReply = if (faWrite == faCommand.size) readCatReply(input) else ""
                            out.append(" FA tx=").append(faWrite).append(" rx='").append(faReply.trim()).append("'\\n")
                        }
                        val restore = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8)
                        conn.controlTransfer(0x21, 0x20, 0, control.id, restore, restore.size, 1000)
                    }
                } catch (e: Exception) {
                    out.append("CAT exception: ").append(e.javaClass.simpleName).append(": ").append(e.message).append('\\n')
                } finally {
                    if (d) try { conn.releaseInterface(data) } catch (_: Exception) {}
                    if (c) try { conn.releaseInterface(control) } catch (_: Exception) {}
                }
            } else {
                out.append("CAT layout not matching CDC IF0/IF1 or bulk endpoints missing\\n")
            }
        } else {
            out.append("CAT interfaces missing\\n")
        }

        out.append("\\n[5] ANDROID USB AUDIO INPUT / CAPTURE TEST\\n")
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val audioInputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        out.append("Android input devices=").append(audioInputs.size).append('\\n')
        val candidates = audioInputs.filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (candidates.isEmpty()) out.append("NO USB AUDIO INPUT exposed by Android AudioManager\\n")
        for (audio in candidates) {
            out.append("AUDIO id=").append(audio.id).append(" name='").append(audio.productName)
                .append("' type=").append(audio.type)
                .append(" rates=").append(audio.sampleRates.joinToString(","))
                .append(" channels=").append(audio.channelCounts.joinToString(","))
                .append(" encodings=").append(audio.encodings.joinToString(",")).append('\\n')
            val rates = (if (audio.sampleRates.isNotEmpty()) audio.sampleRates.toList()
                else listOf(48000, 96000, 192000)).filter { it in listOf(44100, 48000, 96000, 192000) }.distinct()
            val channelCounts = (if (audio.channelCounts.isNotEmpty()) audio.channelCounts.toList()
                else listOf(1, 2)).filter { it == 1 || it == 2 }.distinct()
            var attempts = 0
            for (rate in rates) for (channels in channelCounts) {
                if (attempts >= 8) break
                attempts++
                val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val minBytes = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (minBytes <= 0) {
                    out.append("CAPTURE ").append(rate).append("Hz/").append(channels)
                        .append("ch PCM16: minBuffer=").append(minBytes).append('\\n')
                    continue
                }
                var record: AudioRecord? = null
                try {
                    val format = AudioFormat.Builder().setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build()
                    record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                        .setAudioFormat(format).setBufferSizeInBytes(maxOf(minBytes * 2, 8192)).build()
                    val initialized = record.state == AudioRecord.STATE_INITIALIZED
                    val preferred = initialized && record.setPreferredDevice(audio)
                    if (!initialized || !preferred) {
                        out.append("CAPTURE ").append(rate).append("Hz/").append(channels)
                            .append("ch PCM16: initialized=").append(initialized)
                            .append(" preferredRoute=").append(preferred).append('\\n')
                    } else {
                        record.startRecording()
                        val buffer = ShortArray(2048)
                        val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                        val nonZero = if (read > 0) buffer.take(read).count { it.toInt() != 0 } else 0
                        val routed = record.routedDevice
                        out.append("CAPTURE ").append(rate).append("Hz/").append(channels)
                            .append("ch PCM16: read=").append(read)
                            .append(" nonZero=").append(nonZero)
                            .append(" state=").append(record.recordingState)
                            .append(" routedId=").append(routed?.id)
                            .append(" routedName='").append(routed?.productName).append("'").append('\\n')
                    }
                } catch (e: Exception) {
                    out.append("CAPTURE ").append(rate).append("Hz/").append(channels)
                        .append("ch EXCEPTION ").append(e.javaClass.simpleName)
                        .append(": ").append(e.message).append('\\n')
                } finally {
                    try {
                        if (record?.recordingState == AudioRecord.RECORDSTATE_RECORDING) record?.stop()
                    } catch (_: Exception) {}
                    try { record?.release() } catch (_: Exception) {}
                }
            }
        }

        out.append("\\n[6] LIMITATIONS / SUMMARY\\n")
        out.append("USB Host bulkTransfer cannot read ISOCHRONOUS endpoints directly.\\n")
        out.append("Android capture proves routing/PCM data, not by itself that samples are IQ.\\n")
        out.append("Descriptor alternate settings + capture profile + CAT replies map the transport.\\n")
        if (conn !== usbConnections[key]) try { conn.close() } catch (_: Exception) {}
        return out.toString()
    }

    @Synchronized
    private fun refreshMalachiteUsbOnUiThread(): Int {
        val manager = (getSystemService(USB_SERVICE) as? UsbManager) ?: return -2
        usbManager = manager
        val dev = manager.deviceList.values.firstOrNull {
            it.vendorId == 0xffff && it.productId == 0x0737
        } ?: run {
            Log.w(TAG, "Malachite DSP3 not present on USB")
            return -1
        }

        if (manager.hasPermission(dev)) {
            rememberUsbDevice(dev)
            val conn = usbConnections[Pair(0xffff, 0x0737)]
            return if (conn != null && conn.fileDescriptor >= 0) 0 else -2
        }

        if (!usbPermissionReceiverRegistered) {
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(usbReceiver, filter)
            }
            usbPermissionReceiverRegistered = true
        }
        if (!usbPermissionInFlight) {
            usbPermissionInFlight = true
            try {
                manager.requestPermission(dev, makeUsbPermissionIntent())
            } catch (e: Exception) {
                usbPermissionInFlight = false
                Log.e(TAG, "Malachite USB permission request failed", e)
                return -2
            }
        }
        return 1
    }

    // Native source modules request the descriptor for their own VID/PID.
    @Synchronized
    fun getUsbDeviceFD(vendorId: Int, productId: Int): Int {
        return usbConnections[Pair(vendorId, productId)]?.fileDescriptor ?: -1
    }

    // Malachite DSP3 CAT uses a CDC-ACM control interface (IF0) and
    // a CDC data interface (IF1). Keep transfers on Android's USB host API;
    // this avoids assuming that libusb can perform isochronous audio transfers.
    private var malachiteCatConnection: UsbDeviceConnection? = null
    private var malachiteCatIn: android.hardware.usb.UsbEndpoint? = null
    private var malachiteCatOut: android.hardware.usb.UsbEndpoint? = null
    private var malachiteCatControlInterface: android.hardware.usb.UsbInterface? = null
    private var malachiteCatDataInterface: android.hardware.usb.UsbInterface? = null

    // Malahit IQ is exposed by the receiver as a USB Audio Class input:
    // stereo, signed 16-bit PCM, 192 kHz (DSP2/DSP3 IQ profile).
    private var malachiteIqRecord: AudioRecord? = null
    private var malachiteIqDevice: AudioDeviceInfo? = null

    @Synchronized
    fun openMalachiteCat(baudRate: Int): Int {
        if (baudRate != 19200 && baudRate != 115200) return -1
        if (malachiteCatConnection != null) closeMalachiteCat()
        val conn = usbConnections[Pair(0xffff, 0x0737)] ?: return -2
        val dev = usbManager?.deviceList?.values?.firstOrNull {
            it.vendorId == 0xffff && it.productId == 0x0737
        } ?: return -3
        if (dev.interfaceCount <= 1) return -4

        val control = dev.getInterface(0)
        val data = dev.getInterface(1)
        var claimedControl = false
        var claimedData = false
        try {
            claimedControl = conn.claimInterface(control, true)
            if (!claimedControl) return -5
            claimedData = conn.claimInterface(data, true)
            if (!claimedData) {
                conn.releaseInterface(control)
                return -6
            }

            var input: android.hardware.usb.UsbEndpoint? = null
            var output: android.hardware.usb.UsbEndpoint? = null
            for (i in 0 until data.endpointCount) {
                val ep = data.getEndpoint(i)
                if (ep.type != android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) input = ep
                if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_OUT) output = ep
            }
            if (input == null || output == null) {
                conn.releaseInterface(data)
                conn.releaseInterface(control)
                return -7
            }

            // CDC SET_LINE_CODING: baud rate, 1 stop bit, no parity, 8 data bits.
            val lineCoding = byteArrayOf(
                (baudRate and 0xff).toByte(),
                ((baudRate shr 8) and 0xff).toByte(),
                ((baudRate shr 16) and 0xff).toByte(),
                ((baudRate shr 24) and 0xff).toByte(),
                0, 0, 8
            )
            val lineResult = conn.controlTransfer(0x21, 0x20, 0, control.id,
                lineCoding, lineCoding.size, 1000)
            if (lineResult != lineCoding.size) {
                conn.releaseInterface(data)
                conn.releaseInterface(control)
                return -8
            }
            // CDC SET_CONTROL_LINE_STATE: DTR + RTS. Some firmware revisions
            // acknowledge this request with zero bytes; negative means failure.
            val ignored = conn.controlTransfer(0x21, 0x22, 3, control.id, null, 0, 1000)

            malachiteCatConnection = conn
            malachiteCatControlInterface = control
            malachiteCatDataInterface = data
            malachiteCatIn = input
            malachiteCatOut = output
            return 0
        } catch (e: Exception) {
            Log.e(TAG, "Malachite CAT open failed", e)
            if (claimedData) try { conn.releaseInterface(data) } catch (_: Exception) {}
            if (claimedControl) try { conn.releaseInterface(control) } catch (_: Exception) {}
            return -9
        }
    }

    @Synchronized
    fun writeMalachiteCat(data: ByteArray): Int {
        val conn = malachiteCatConnection ?: return -1
        val endpoint = malachiteCatOut ?: return -1
        return conn.bulkTransfer(endpoint, data, data.size, 1000)
    }

    @Synchronized
    fun readMalachiteCat(maxBytes: Int): ByteArray {
        val conn = malachiteCatConnection ?: return ByteArray(0)
        val endpoint = malachiteCatIn ?: return ByteArray(0)
        val buffer = ByteArray(maxBytes.coerceIn(1, 4096))
        val count = conn.bulkTransfer(endpoint, buffer, buffer.size, 250)
        return if (count > 0) buffer.copyOf(count) else ByteArray(0)
    }

    @Synchronized
    fun openMalachiteIq(sampleRate: Int): Int {
        if (sampleRate != 192000) return -1
        closeMalachiteIq()
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val inputs = audioManager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
        val device = inputs.firstOrNull {
            (it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET) &&
                (it.productName?.toString()?.contains("Malahit", true) == true ||
                 it.productName?.toString()?.contains("Malachite", true) == true ||
                 it.productName?.toString()?.contains("MicroGenSF", true) == true)
        } ?: return -2

        // Reject an ordinary USB microphone/headset: this input must advertise
        // the exact stereo PCM16 / 192 kHz profile used for the DSP3 IQ stream.
        val supportedRates = device.sampleRates
        if (supportedRates.isNotEmpty() && sampleRate !in supportedRates) return -3
        val supportedChannels = device.channelCounts
        if (supportedChannels.isNotEmpty() && 2 !in supportedChannels) return -4
        val supportedEncodings = device.encodings
        if (supportedEncodings.isNotEmpty() &&
            AudioFormat.ENCODING_PCM_16BIT !in supportedEncodings) return -5

        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return -6
        val bufferBytes = maxOf(minBytes * 4, sampleRate / 5 * 4)
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Malahit IQ AudioRecord creation failed", e)
            return -4
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return -7
        }
        if (!record.setPreferredDevice(device)) {
            record.release()
            return -8
        }
        return try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                -9
            } else {
                val actual = record.format
                if (actual.sampleRate != sampleRate ||
                    actual.channelCount != 2 ||
                    actual.encoding != AudioFormat.ENCODING_PCM_16BIT) {
                    record.stop()
                    record.release()
                    Log.e(TAG, "Malahit IQ format mismatch: ${actual.sampleRate} Hz, ${actual.channelCount} ch, encoding ${actual.encoding}")
                    return -10
                }
                // USB audio routing can settle asynchronously after startRecording().
                var routed = record.routedDevice
                var routeWaitMs = 0
                while ((routed == null || routed.id != device.id) && routeWaitMs < 1000) {
                    Thread.sleep(20)
                    routeWaitMs += 20
                    routed = record.routedDevice
                }
                if (routed == null || routed.id != device.id) {
                    record.stop()
                    record.release()
                    Log.e(TAG, "Malahit IQ USB route was not selected; requested ${device.productName}, routed ${routed?.productName}")
                    return -11
                }
                malachiteIqRecord = record
                malachiteIqDevice = device
                Log.i(TAG, "Malahit IQ input opened: ${device.productName}, routed USB, 192 kHz stereo PCM16")
                0
            }
        } catch (e: Exception) {
            Log.e(TAG, "Malahit IQ start failed", e)
            try { record.release() } catch (_: Exception) {}
            -12
        }
    }

    fun readMalachiteIq(maxShorts: Int): ShortArray? {
        val record = malachiteIqRecord ?: return ShortArray(0)
        val count = maxShorts.coerceIn(2, 16384)
        val samples = ShortArray(count - (count % 2))
        val read = record.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
        return when {
            read > 0 -> samples.copyOf(read - (read % 2))
            read == 0 -> ShortArray(0)
            else -> null
        }
    }

    fun closeMalachiteIq() {
        val record = malachiteIqRecord ?: return
        malachiteIqRecord = null
        malachiteIqDevice = null
        try { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() } catch (_: Exception) {}
        try { record.release() } catch (_: Exception) {}
    }

    @Synchronized
    fun closeMalachiteCat() {
        val conn = malachiteCatConnection ?: return
        try { malachiteCatDataInterface?.let { conn.releaseInterface(it) } } catch (_: Exception) {}
        try { malachiteCatControlInterface?.let { conn.releaseInterface(it) } } catch (_: Exception) {}
        malachiteCatConnection = null
        malachiteCatIn = null
        malachiteCatOut = null
        malachiteCatControlInterface = null
        malachiteCatDataInterface = null
    }

    val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.INTERNET,
        Manifest.permission.BATTERY_STATS,
        Manifest.permission.HIGH_SAMPLING_RATE_SENSORS);
    val PERMISSION_REQUEST_CODE = 1001;

    fun checkAndAsk(permission: String) {
        if (PermissionChecker.checkSelfPermission(
                this,
                permission
            ) != PermissionChecker.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(permission), 1);
        }
    }

    public fun hideSystemBars() {
        val decorView = getWindow().getDecorView();
        val uiOptions = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        decorView.setSystemUiVisibility(uiOptions);
    }

    var playStarted = 0L

    var recentz = ArrayList<Float>();

    var compx : Float = 0.0f
    var compy : Float = 0.0f
    var compz : Float = 0.0f
    var accx : Float = 0.0f
    var accy : Float = 0.0f
    var accz : Float = 0.0f

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_MAGNETIC_FIELD) {
            compx = event.values[0]
            compy = event.values[1]
            compz = event.values[2]
//            Log.w("SDR++", "Sensors: $accx $accy $accz $compx $compy $compz")
        }
        if (event?.sensor?.type == Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED) {
            compx = event.values[0]
            compy = event.values[1]
            compz = event.values[2]
//            Log.w("SDR++", "Sensors: $accx $accy $accz $compx $compy $compz")
        }
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            accx = event.values[0]
            accy = event.values[1]
            accz = event.values[2]
            if (recentz.size > 0) {
                val prev = recentz[recentz.size-1]
                if (Math.abs(prev) < 0.5 ) {
                    if (accz - prev > 0.5) {
                        if (System.currentTimeMillis() > playStarted + 70) {
                            playStarted = System.currentTimeMillis()
//                            toneG.startTone(ToneGenerator.TONE_DTMF_1, 50)
                        }
                    }
                    if (accz - prev < -0.5) {
                        if (System.currentTimeMillis() > playStarted + 170) {
                            playStarted = System.currentTimeMillis()
//                            toneG.startTone(ToneGenerator.TONE_DTMF_2, 150)
                        }
                    }
                }
            }
            recentz.add(accz);
            if (recentz.size > 50) {
                recentz.removeAt(0);
            }

//            Log.w("SDR++", "Sensors: $accx $accy $accz $compx $compy $compz")


            // handle accelerometer values
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var compass: Sensor? = null

    override fun onDestroy() {
        closeMalachiteIq()
        closeMalachiteCat()
        super.onDestroy()
        sensorManager.unregisterListener(this)
        if (usbPermissionReceiverRegistered) {
            try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
            usbPermissionReceiverRegistered = false
        }
        usbConnections.values.toSet().forEach { try { it.close() } catch (_: Exception) {} }
        usbConnections.clear()
        SDR_conn = null
        SDR_FD = -1
    }

    private fun loadAllowedUsbDevices(): Set<Pair<Int, Int>> {
        val allowed = HashSet<Pair<Int, Int>>()
        val parser = resources.getXml(R.xml.device_filter)
        try {
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "usb-device") {
                    val vid = parser.getAttributeValue(null, "vendor-id")?.toIntOrNull()
                    val pid = parser.getAttributeValue(null, "product-id")?.toIntOrNull()
                    if (vid != null && pid != null) {
                        allowed.add(Pair(vid, pid))
                    }
                }
                eventType = parser.next()
            }
        } finally {
            parser.close()
        }
        return allowed
    }

    fun proceedWithPermissions() {
        Log.w("SDR++", "PERM: Proceed with permissions...")
        val runtimePermissionsGranted = REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
        }
        if (runtimePermissionsGranted) {
            Log.w("SDR++", "PERM: All REQUIRED_PERMISSIONS granted")
            permissionsPassed.add(PERMISSION_REQUEST_CODE)
        } else if (!permissionsPassed.contains(PERMISSION_REQUEST_CODE)) {
            // Ask once. The callback records the result and continues startup;
            // do not loop forever when Android denies a protected/legacy permission.
            Log.w("SDR++", "PERM: Requesting runtime permissions")
            permissionsPassed.add(PERMISSION_REQUEST_CODE)
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST_CODE)
            return
        } else {
            Log.e("SDR++", "PERM: One or more runtime permissions remain denied")
        }
        if (!permissionsPassed.contains(PERMISSION_REQUEST_CODE + 1)) {
            Log.w("SDR++", "PERM: Requesting USB permissions for all supported radios")
            usbManager = getSystemService(USB_SERVICE) as UsbManager
            val allowedUsbDevices = loadAllowedUsbDevices()
            usbPermissionQueue.clear()

            for (dev in usbManager!!.deviceList.values) {
                val key = Pair(dev.vendorId, dev.productId)
                if (!allowedUsbDevices.contains(key)) continue
                if (usbManager!!.hasPermission(dev)) {
                    rememberUsbDevice(dev)
                } else {
                    usbPermissionQueue.addLast(dev)
                }
            }

            if (usbPermissionQueue.isNotEmpty()) {
                if (!usbPermissionReceiverRegistered) {
                    val permissionFilter = IntentFilter(ACTION_USB_PERMISSION)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        registerReceiver(usbReceiver, permissionFilter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        @Suppress("DEPRECATION")
                        registerReceiver(usbReceiver, permissionFilter)
                    }
                    usbPermissionReceiverRegistered = true
                }
                requestNextUsbPermission()
                return
            }
            permissionsPassed.add(PERMISSION_REQUEST_CODE + 1)
        }

        if (!permissionsPassed.contains(PERMISSION_REQUEST_CODE+2)) {
            // filesystem crap
            Log.w("SDR++", "PERM: Req ext storage.. testing")
            val externalStorageDirectory = Environment.getExternalStorageDirectory()
            val testFile = File(externalStorageDirectory, "sdrppbrown.test")
            Log.w("SDR++", "PERM Trying Test file: $testFile")
            var success = false;
            try {
                testFile.delete()
                success = testFile.createNewFile()
            } catch (e: java.lang.Exception) {
                Log.w("SDR++", "PERM Test file create: Exception: ${e.message}")
                // no luck
            }
            if (success) {
                testFile.delete()
            } else {
                Log.w("SDR++", "PERM: Requesting ext storage.")
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    val uri: Uri = Uri.fromParts("package", packageName, null)
                    intent.data = uri
                    startActivityForResult(intent, PERMISSION_REQUEST_CODE+2);
                    return;
                } catch (e: ActivityNotFoundException) {
                    Log.w("SDR++", "PERM: MANAGE_APP_ALL_FILES_ACCESS_PERMISSION not available, skipping");
                }
            }
            permissionsPassed.add(PERMISSION_REQUEST_CODE+2);

        }


    }

    var permissionsPassed = HashSet<Int>();

    var autoPermissionProceed = true;

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode > PERMISSION_REQUEST_CODE && requestCode < PERMISSION_REQUEST_CODE + 10) {
            Log.w("SDR++", "PERM: got perm response: $requestCode")
            this.permissionsPassed.add(requestCode);
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (autoPermissionProceed) {
            Log.w("SDR++", "PERM: auto proceed")
            proceedWithPermissions();
        }
    }

    public override fun onCreate(savedInstanceState: Bundle?) {
        // Hide bars
        hideSystemBars();

        // temporary directory for C++
        val cacheDir = cacheDir
        this.thisCacheDir = cacheDir.absolutePath

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        accelerometer?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }

        compass = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED)
        if (compass != null) {
            sensorManager.registerListener(this, compass, SensorManager.SENSOR_DELAY_FASTEST)
        } else {
            compass = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (compass != null) {
                sensorManager.registerListener(this, compass, SensorManager.SENSOR_DELAY_FASTEST)
            }
        }
        compass?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        compass = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED)
        compass?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }

        toneG = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100)




        val dm = resources.displayMetrics
        density = dm.density;
        Log.w("SDR++", "Display density: ${dm.density} scaled: ${dm.scaledDensity} densityDpi: ${dm.densityDpi} width: ${dm.widthPixels} height: ${dm.heightPixels} xdpi: ${dm.xdpi} ydpi: ${dm.ydpi} widthDp: ${dm.widthPixels/dm.density} heightDp: ${dm.heightPixels/dm.density}")

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE;

        //// cont here



        super.onCreate(savedInstanceState)


        registerReceiver(this.batteryBroadcastReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        batteryManager = getSystemService(BATTERY_SERVICE) as BatteryManager

        scanAudioDevices()

        proceedWithPermissions();
    }

    fun scanAudioDevices() : String {
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val adi = audioManager.getDevices(AudioManager.GET_DEVICES_ALL)
        _audioSinkIds = "";
        _audioSourceIds = "";
        adi.forEach {
            if (it.isSink)
                _audioSinkIds += "${it.id}\t${it.type}\t${it.productName}\t"
            if (it.isSource)
                _audioSourceIds += "${it.id}\t${it.type}\t${it.productName}\t"
        }
        if (_audioSinkIds.isNotEmpty()) _audioSinkIds =
            _audioSinkIds.substring(0, _audioSinkIds.length - 1)
        if (_audioSourceIds.isNotEmpty()) _audioSourceIds =
            _audioSourceIds.substring(0, _audioSourceIds.length - 1)
        return "OK";
    }

    var _audioSinkIds = "";
    var _audioSourceIds = "";

    fun getAudioSinkIds() = _audioSinkIds;
    fun getAudioSourceIds() = _audioSourceIds;

    fun startBtSco() : String {
        audioManager.isBluetoothScoOn = true
        audioManager.startBluetoothSco()
        audioManager.isMicrophoneMute = false;
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        return "OK";
    }

    fun stopBtSco() : String {
        audioManager.isBluetoothScoOn = false
        audioManager.stopBluetoothSco()
        audioManager.mode = AudioManager.MODE_NORMAL;
        return "OK";
    }

    var batteryStatusStr: String = "?";

    private val batteryBroadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        @SuppressLint("SetTextI18n")
        override fun onReceive(context: Context?, batteryStatus: Intent) {
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1

            // Handle cases when valid level isn't available
            if (level == -1 || scale == -1) {
                batteryStatusStr = "??"
                return
            }

            val batteryPercentage = level / scale.toFloat() * 100.0f
            batteryStatusStr = String.format("%d", batteryPercentage.toInt())
        }
    }

    public fun httpGet(url: String): String {
        var response = ""
        var connection : HttpURLConnection? = null
        try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_OK) {
                val reader = BufferedReader(InputStreamReader(connection.inputStream))
                response = reader.readText()
                reader.close()
            } else {
                throw Exception("HTTP error code: $responseCode")
            }
        } catch (e: RuntimeException) {
            response = "#ERROR: + "+e.toString();
        } finally {
            connection?.disconnect()
        }
        return response
    }

    private fun makeUsbPermissionIntent(): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(
            this@MainActivity,
            PERMISSION_REQUEST_CODE + 1,
            Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            flags
        )
    }

    fun getThisCacheDir(): String {
        return thisCacheDir;
    }

    fun getDisplayDensityStr(): String {
        return this.density.toString();
    }


    public override fun onResume() {
        // Hide bars again
        hideSystemBars();
        super.onResume();
    }

    fun showSoftInput() {
        val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager;
        inputMethodManager.showSoftInput(window.decorView, 0);
    }

    fun hideSoftInput() {
        val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager;
        inputMethodManager.hideSoftInputFromWindow(window.decorView.windowToken, 0);
        hideSystemBars();
    }

    // Queue for the Unicode characters to be polled from native code (via pollUnicodeChar())
    private var unicodeCharacterQueue: LinkedBlockingQueue<Int> = LinkedBlockingQueue()

    // We assume dispatchKeyEvent() of the NativeActivity is actually called for every
    // KeyEvent and not consumed by any View before it reaches here
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            unicodeCharacterQueue.offer(event.getUnicodeChar(event.metaState))
        }
        return super.dispatchKeyEvent(event)
    }

    fun pollUnicodeChar(): Int {
        return unicodeCharacterQueue.poll() ?: 0
    }

    public fun createIfDoesntExist(path: String) {
        // This is a directory, create it in the filesystem
        var folder = File(path);
        var success = true;
        if (!folder.exists()) {
            success = folder.mkdirs();
        }
        if (!success) {
            Log.e(TAG, "Could not create folder with path " + path);
        }
    }

    public fun extractDir(aman: AssetManager, local: String, rsrc: String): Int {
        val flist = aman.list(rsrc);
        var ecount = 0;
        if (flist != null) {
            for (fp in flist) {
                val lpath = local + "/" + fp;
                val rpath = rsrc + "/" + fp;

                Log.w(TAG, "Extracting '" + rpath + "' to '" + lpath + "'");

                // Create local path if non-existent
                createIfDoesntExist(local);

                // Create if directory
                val ext = extractDir(aman, lpath, rpath);

                // Extract if file
                if (ext == 0) {
                    // This is a file, extract it
                    val _os = FileOutputStream(lpath);
                    val _is = aman.open(rpath);
                    val ilen = _is.available();
                    var fbuf = ByteArray(ilen);
                    _is.read(fbuf, 0, ilen);
                    _os.write(fbuf);
                    _os.close();
                    _is.close();
                }

                ecount++;
            }
        }
        return ecount;
    }

    fun getArchitectureString(): String {
        return System.getProperty("os.arch");
    }

    fun getAppDir(): String {
        val fdir = getFilesDir().getAbsolutePath();

        // Extract all resources to the app directory
        val aman = getAssets();
        extractDir(aman, fdir + "/res", "res");
        createIfDoesntExist(fdir + "/modules");

        return fdir;
    }

    fun getBatteryLevel(): String {
        return batteryManager?.getIntProperty(BATTERY_PROPERTY_CAPACITY)?.toString()?:"n/a";
//        return batteryStatusStr;
    }


    fun doPermissionsDialogs() {
        autoPermissionProceed = false;
        proceedWithPermissions();
    }
    fun performHapticFeedback() {
        val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
        if (vibrator != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(
                        100,
                        VibrationEffect.DEFAULT_AMPLITUDE
                    )
                )
            } else {
                // Deprecated in API 26
                vibrator.vibrate(100)
            }
        }
    }
}
