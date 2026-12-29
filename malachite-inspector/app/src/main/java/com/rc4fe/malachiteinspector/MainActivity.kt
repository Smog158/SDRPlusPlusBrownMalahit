package com.rc4fe.malachiteinspector

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.*
import android.media.*
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    companion object { init { System.loadLibrary("inspector_usbfs") } }
    private external fun probeIsoNative(fd:Int, iface:Int, alt:Int, endpoint:Int, packetSize:Int):String
    @Volatile private var running=false
    private lateinit var report: TextView
    private lateinit var status: TextView
    private lateinit var manager: UsbManager
    private val usbPermission = 4217
    private val audioPermission = 4218
    private val permissionAction = "com.rc4fe.malachiteinspector.USB_PERMISSION"
    private var permissionReceiverRegistered = false
    private val permissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == permissionAction) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                status.text = if (granted) "USB-разрешение получено. Запустите полную диагностику." else "USB-разрешение не предоставлено."
                findDevice()
            }
        }
    }
    private var lastReport = "Malachite DSP3 Inspector\n"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val filter = android.content.IntentFilter(permissionAction)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, filter)
        permissionReceiverRegistered = true
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
        }
        val heading = TextView(this).apply {
            text = "MALACHITE DSP3 INSPECTOR"
            textSize = 21f
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply { text = "Подключите DSP3 через USB-C OTG"; textSize = 14f }
        val scan = Button(this).apply { text = "Найти DSP3 / USB" }
        val run = Button(this).apply { text = "Полная диагностика" }
        val save = Button(this).apply { text = "Сохранить отчёт" }
        report = TextView(this).apply { textSize = 12f; setTextIsSelectable(true) }
        val scroll = ScrollView(this).apply { addView(report) }
        root.addView(heading)
        root.addView(status)
        root.addView(scan)
        root.addView(run)
        root.addView(save)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        scan.setOnClickListener { findDevice() }
        run.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), audioPermission)
            } else runDiagnostic()
        }
        save.setOnClickListener { saveReport() }
        findDevice()
    }

    private fun findDevice(): UsbDevice? {
        val devices = manager.deviceList.values.toList()
        val dsp = devices.firstOrNull { it.vendorId == 0xffff && it.productId == 0x0737 }
        status.text = if (dsp != null) "DSP3 обнаружен: VID FFFF / PID 0737, интерфейсов: ${dsp.interfaceCount}, разрешение: ${manager.hasPermission(dsp)}"
        else "DSP3 не найден. USB-устройств: ${devices.size}"
        if (dsp != null && !manager.hasPermission(dsp)) {
            val pi = android.app.PendingIntent.getBroadcast(this, 0, Intent(permissionAction), android.app.PendingIntent.FLAG_MUTABLE)
            manager.requestPermission(dsp, pi)
        }
        return dsp
    }

    private fun runDiagnostic() {
        if (running) return
        val device = findDevice()
        if (device == null) {
            report.text = "DSP3 не найден. Подключите приёмник и нажмите «Найти DSP3 / USB»."
            return
        }
        if (!manager.hasPermission(device)) {
            report.text = "Ожидается разрешение Android на доступ к USB. После разрешения нажмите «Полная диагностика»."
            return
        }
        running=true
        status.text = "Диагностика выполняется…"
        report.text = "Сбор USB-дескрипторов, CAT и Audio…"
        thread {
            val text = buildString {
                appendLine("MALACHITE DSP3 INSPECTOR")
                appendLine("Build: RC4FE Inspector v4 - USBFS claim and IQ statistics")
                appendLine("Дата: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("Модель: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine()
                appendLine("=== USB HOST ===")
                appendLine("Найдено устройств: ${manager.deviceList.size}")
                manager.deviceList.values.forEach { d ->
                    appendLine("Device: ${d.deviceName}, VID=%04X PID=%04X".format(d.vendorId, d.productId))
                    appendLine("  Manufacturer=${d.manufacturerName}, Product=${d.productName}, interfaces=${d.interfaceCount}")
                    appendLine("  USB permission=${manager.hasPermission(d)}")
                    for (i in 0 until d.interfaceCount) {
                        val intf = d.getInterface(i)
                        appendLine("  IF index=$i id=${intf.id} alt=${intf.alternateSetting} class=0x%02X subclass=0x%02X protocol=0x%02X endpoints=${intf.endpointCount}".format(intf.interfaceClass,intf.interfaceSubclass,intf.interfaceProtocol))
                        for (e in 0 until intf.endpointCount) {
                            val ep=intf.getEndpoint(e)
                            val type=when(ep.type){UsbConstants.USB_ENDPOINT_XFER_ISOC->"ISO";UsbConstants.USB_ENDPOINT_XFER_BULK->"BULK";UsbConstants.USB_ENDPOINT_XFER_INT->"INT";else->"CONTROL"}
                            appendLine("    EP 0x%02X %s %s maxPacket=${ep.maxPacketSize} interval=${ep.interval}".format(ep.address,if(ep.direction==UsbConstants.USB_DIR_IN)"IN" else "OUT",type))
                        }
                    }
                }
                val conn = manager.openDevice(device)
                if (conn != null) {
                    appendLine()
                    appendLine("=== RAW CONFIGURATION DESCRIPTOR ===")
                    appendLine(readRawDescriptors(conn))
                    appendLine()
                    appendLine("=== CAT READ-ONLY TEST ===")
                    appendLine(runCatTest(device, conn))
                    appendLine()
                    appendLine("=== NATIVE USBFS ISO IQ PROBE ===")
                    try {
                        val target=findIsoTarget(device, conn)
                        if(target==null) appendLine("EP 0x82 ISO IN target not found in Android interface descriptors or raw configuration descriptor")
                        else {
                            appendLine("Resolved from Android UsbInterface objects; USB interface ID is used for USBFS, not list index.")
                            appendLine("IF=${target.iface} alt=${target.alt} EP=0x82 packet=${target.packet}")
                            appendLine(probeIsoNative(conn.fileDescriptor,target.iface,target.alt,0x82,target.packet))
                        }
                    } catch(t:Throwable) { appendLine("Native ISO exception: ${t.javaClass.simpleName}: ${t.message}") }
                    conn.close()
                } else appendLine("USB openDevice failed")
                appendLine()
                appendLine("=== ANDROID USB AUDIO INPUTS ===")
                appendLine(audioInventory())
                appendLine()
                appendLine("=== PCM CAPTURE PROBE ===")
                appendLine(audioCaptureProbe())
                appendLine()
                appendLine("=== IMPORTANT LIMITATIONS ===")
                appendLine("PCM capture with AudioRecord is not proof that the samples are complex IQ.")
                appendLine("Android UsbDeviceConnection.bulkTransfer does not provide an isochronous transfer API.")
                appendLine("USBFS probe may detach the kernel driver only for the target IQ interface; reconnect receiver if audio disappears.")
            }
            lastReport=text
            runOnUiThread { running=false; report.text=text; status.text="Диагностика завершена. Сохраните отчёт." }
        }
    }

    private fun readRawDescriptors(c: UsbDeviceConnection): String {
        val b=ByteArray(4096)
        val n=c.controlTransfer(0x80,0x06,0x0200,0,b,b.size,1500)
        if(n<=0) return "Configuration descriptor read failed: $n"
        val out=StringBuilder("Bytes read: $n\n")
        var p=0
        while(p+2<=n) {
            val len=b[p].toInt() and 0xff
            val type=b[p+1].toInt() and 0xff
            if(len<2 || p+len>n) break
            if(type==4 && len>=9) {
                out.append("IF ${b[p+2].toInt() and 255} alt=${b[p+3].toInt() and 255} class=0x%02X sub=0x%02X proto=0x%02X\n".format(b[p+5].toInt() and 255,b[p+6].toInt() and 255,b[p+7].toInt() and 255))
            } else if(type==5 && len>=7) {
                val addr=b[p+2].toInt() and 255
                val attr=b[p+3].toInt() and 3
                val typ=when(attr){1->"ISO";2->"BULK";3->"INT";else->"CONTROL"}
                val packet=(b[p+4].toInt() and 255) or ((b[p+5].toInt() and 255) shl 8)
                out.append("  EP 0x%02X %s %s packet=$packet interval=${b[p+6].toInt() and 255}\n".format(addr,if(addr and 0x80!=0)"IN" else "OUT",typ))
            } else if(type==0x24 || type==0x25) {
                out.append("  Class-specific descriptor type=0x%02X length=$len raw=%s\n".format(type,(0 until len).joinToString(" "){ "%02X".format(b[p+it].toInt() and 255) }))
            }
            p+=len
        }
        return out.toString()
    }

    private data class IsoTarget(val iface:Int,val alt:Int,val packet:Int)

    private fun findIsoTarget(d:UsbDevice, c:UsbDeviceConnection):IsoTarget? {
        // Prefer Android's parsed UsbInterface objects. Their list index is NOT
        // the USB bInterfaceNumber; USBFS must receive UsbInterface.id.
        for (index in 0 until d.interfaceCount) {
            val intf = d.getInterface(index)
            for (ei in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(ei)
                if (ep.address == 0x82 &&
                    ep.direction == UsbConstants.USB_DIR_IN &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                    intf.alternateSetting > 0) {
                    return IsoTarget(intf.id, intf.alternateSetting, ep.maxPacketSize)
                }
            }
        }
        // Fallback to the raw configuration descriptor parser.
        val b=ByteArray(4096)
        val n=c.controlTransfer(0x80,0x06,0x0200,0,b,b.size,1500)
        var p=0; var iface=-1; var alt=-1
        while(p+2<=n) {
            val len=b[p].toInt() and 255; val type=b[p+1].toInt() and 255
            if(len<2 || p+len>n) break
            if(type==4 && len>=9) { iface=b[p+2].toInt() and 255; alt=b[p+3].toInt() and 255 }
            if(type==5 && len>=7 && iface>=0 && (b[p+2].toInt() and 255)==0x82 && (b[p+3].toInt() and 3)==1) {
                val raw=(b[p+4].toInt() and 255) or ((b[p+5].toInt() and 255) shl 8)
                val packet=(raw and 0x7ff)*(1+((raw shr 11) and 3))
                if(packet>0) return IsoTarget(iface,alt,packet)
            }
            p+=len
        }
        return null
    }

    private fun setLineCoding(c:UsbDeviceConnection, baud:Int, interfaceId:Int):Boolean {
        val data=byteArrayOf((baud and 255).toByte(),((baud shr 8) and 255).toByte(),((baud shr 16) and 255).toByte(),((baud shr 24) and 255).toByte(),0,0,8)
        return c.controlTransfer(0x21,0x20,0,interfaceId,data,7,1000)==7
    }

    private fun runCatTest(d:UsbDevice, c:UsbDeviceConnection):String {
        if(d.interfaceCount<2) return "Expected CDC interfaces IF0/IF1 not present"
        val comm=d.getInterface(0); val data=d.getInterface(1)
        var claimedComm=false; var claimedData=false
        val out=StringBuilder()
        try {
            claimedComm=c.claimInterface(comm,true)
            claimedData=c.claimInterface(data,true)
            out.append("claim IF0=$claimedComm IF1=$claimedData\n")
            if(!claimedComm || !claimedData) return out.append("CAT interface claim failed; skipped\n").toString()
            val epOut=(0 until data.endpointCount).map{data.getEndpoint(it)}.firstOrNull{it.direction==UsbConstants.USB_DIR_OUT && it.type==UsbConstants.USB_ENDPOINT_XFER_BULK}
            val epIn=(0 until data.endpointCount).map{data.getEndpoint(it)}.firstOrNull{it.direction==UsbConstants.USB_DIR_IN && it.type==UsbConstants.USB_ENDPOINT_XFER_BULK}
            if(epOut==null || epIn==null) return out.append("CDC bulk endpoints not found on IF1\n").toString()
            for(baud in listOf(19200,115200)) {
                val coding=setLineCoding(c,baud,comm.id)
                val dtr=c.controlTransfer(0x21,0x22,3,comm.id,null,0,1000)
                out.append("baud=$baud setLineCoding=$coding DTR_RTS=$dtr ")
                for(cmd in listOf("ID;","FA;")) {
                    val bytes=cmd.toByteArray(Charsets.US_ASCII)
                    val sent=c.bulkTransfer(epOut,bytes,bytes.size,1000)
                    val buf=ByteArray(128)
                    val reply=StringBuilder()
                    val deadline=System.currentTimeMillis()+1200
                    while(sent==bytes.size && System.currentTimeMillis()<deadline && !reply.contains(";")) {
                        val n=c.bulkTransfer(epIn,buf,buf.size,250)
                        if(n>0) reply.append(String(buf,0,n,Charsets.US_ASCII))
                    }
                    val rx=if(reply.isNotEmpty()) reply.toString().replace("\r","\\r").replace("\n","\\n") else "(no data)"
                    out.append("$cmd tx=$sent rx=$rx; ")
                }
                out.append("\n")
            }
            out.append("CAT tests are read-only queries; receiver frequency is not changed.\n")
        } catch(t:Throwable) { out.append("CAT exception: ${t.javaClass.simpleName}: ${t.message}\n") }
        finally { if(claimedData) c.releaseInterface(data); if(claimedComm) c.releaseInterface(comm) }
        return out.toString()
    }

    private fun audioInventory():String {
        val am=getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val out=StringBuilder()
        if(Build.VERSION.SDK_INT>=23) {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { dev ->
                out.append("id=${dev.id} type=${dev.type} product=${dev.productName}\n")
                if(Build.VERSION.SDK_INT>=31) {
                    dev.audioProfiles.forEach { profile ->
                        out.append("  profile format=0x%X rates=%s channelMasks=%s\n".format(
                            profile.format, profile.sampleRates.contentToString(), profile.channelMasks.contentToString()))
                    }
                }
            }
        } else out.append("Audio device enumeration requires API 23+")
        return out.toString()
    }

    private fun audioCaptureProbe():String {
        val am=getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inputs=am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type==AudioDeviceInfo.TYPE_USB_DEVICE || it.type==AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if(inputs.isEmpty()) return "No Android USB audio input devices"
        val out=StringBuilder()
        for(dev in inputs) {
            out.append("Input id=${dev.id} product=${dev.productName}\n")
            for(rate in listOf(48000,96000,192000)) {
                val min=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT)
                if(min<=0) { out.append("  $rate Hz unsupported (minBuffer=$min)\n"); continue }
                var rec:AudioRecord?=null
                try {
                    rec=AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(min*2).build()
                    val preferred=rec.setPreferredDevice(dev)
                    rec.startRecording()
                    val data=ShortArray(min.coerceAtMost(8192))
                    var read=0
                    val deadline=System.currentTimeMillis()+2000
                    while(read==0 && System.currentTimeMillis()<deadline) {
                        read=rec.read(data,0,data.size,AudioRecord.READ_NON_BLOCKING)
                        if(read==0) Thread.sleep(20)
                    }
                    val channels=rec.channelCount
                    var left=0; var right=0
                    if(channels==2) {
                        for(i in 0 until (if(read>0) read else 0)-1 step 2) {
                            if(data[i].toInt()!=0) left++
                            if(data[i+1].toInt()!=0) right++
                        }
                    }
                    val routed=rec.routedDevice
                    var identical=0; var pairs=0; var sumL=0.0; var sumR=0.0; var sumLL=0.0; var sumRR=0.0; var sumLR=0.0
                    if(channels==2 && read>1) {
                        for(i in 0 until read-1 step 2) {
                            val l=data[i].toDouble(); val r=data[i+1].toDouble()
                            if(l==r) identical++; pairs++; sumL+=l; sumR+=r; sumLL+=l*l; sumRR+=r*r; sumLR+=l*r
                        }
                    }
                    val count=pairs.coerceAtLeast(1)
                    val cov=sumLR-sumL*sumR/count
                    val denom=kotlin.math.sqrt((sumLL-sumL*sumL/count)*(sumRR-sumR*sumR/count))
                    val corr=if(denom>0) "%.6f".format(Locale.US,cov/denom) else "n/a"
                    out.append("  $rate Hz preferred=$preferred state=${rec.recordingState} channels=$channels samples=$read leftNonZero=$left rightNonZero=$right pairs=$pairs identical=$identical correlation=$corr routed=${routed?.id}:${routed?.productName} matches=${routed?.id==dev.id}\n")
                } catch(t:Throwable) { out.append("  $rate Hz exception=${t.javaClass.simpleName}: ${t.message}\n") }
                finally { try { rec?.stop() } catch(_:Throwable){}; rec?.release() }
            }
        }
        return out.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (permissionReceiverRegistered) {
            try { unregisterReceiver(permissionReceiver) } catch (_:Throwable) {}
        }
    }

    private fun saveReport() {
        if(lastReport.isBlank()) return
        val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type="text/plain"
            putExtra(Intent.EXTRA_TITLE,"Malachite-DSP3-diagnostic4.txt")
        }
        try { startActivityForResult(intent,4219) }
        catch(t:Throwable) { Toast.makeText(this,"Ошибка экспорта: ${t.message}",Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==4219 && resultCode==Activity.RESULT_OK) {
            val uri=data?.data ?: return
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(lastReport.toByteArray(Charsets.UTF_8)) }
                    ?: throw java.io.IOException("Output stream unavailable")
                Toast.makeText(this,"Отчёт сохранён",Toast.LENGTH_LONG).show()
            } catch(t:Throwable) { Toast.makeText(this,"Ошибка сохранения: ${t.message}",Toast.LENGTH_LONG).show() }
        }
    }

    override fun onRequestPermissionsResult(requestCode:Int, permissions:Array<out String>, grantResults:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if(requestCode==audioPermission && grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED) runDiagnostic()
        else if(requestCode==audioPermission) { report.text="Для проверки Android Audio нужно разрешение на запись аудио. USB/CAT диагностика также доступна без этого теста." }
    }
}
