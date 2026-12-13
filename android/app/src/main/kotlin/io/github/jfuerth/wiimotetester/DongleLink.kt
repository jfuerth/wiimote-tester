package io.github.jfuerth.wiimotetester

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import org.json.JSONObject

/**
 * USB serial link to the ESP32 dongle. Callbacks arrive on background threads.
 *
 * DTR and RTS are left as the driver opens them (both inactive). On ESP32 dev
 * boards only "RTS active, DTR inactive" resets the chip, so never touch them.
 */
class DongleLink(
    context: Context,
    private val onLink: (Link, String) -> Unit,
    private val onMessage: (JSONObject) -> Unit,
) : SerialInputOutputManager.Listener {
    private val app = context.applicationContext
    private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prober = UsbSerialProber(
        UsbSerialProber.getDefaultProbeTable()
            // ESP32-S3/C3 built-in USB-Serial/JTAG (CDC ACM).
            .addProduct(0x303A, 0x1001, CdcAcmSerialDriver::class.java),
    )

    private var port: UsbSerialPort? = null
    private var io: SerialInputOutputManager? = null
    private var assembler: LineAssembler? = null
    private var permissionAsked: UsbDevice? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
                    else onLink(Link.NEEDS_PERMISSION, "USB access to the dongle was denied")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val gone = intent.usbDevice()
                    if (gone == null || gone.deviceName == port?.device?.deviceName) {
                        close()
                        onLink(Link.NO_DONGLE, "Dongle unplugged")
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    val isOpen get() = port != null

    /** Find the dongle and open it, asking for permission first if needed. */
    @Synchronized
    fun connect() {
        if (port != null) return
        val driver: UsbSerialDriver = prober.findAllDrivers(usb).firstOrNull() ?: run {
            onLink(Link.NO_DONGLE, "")
            return
        }
        val device = driver.device
        if (!usb.hasPermission(device)) {
            if (permissionAsked?.deviceName != device.deviceName) {
                permissionAsked = device
                val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
                // Mutable: the system adds EXTRA_PERMISSION_GRANTED to it.
                val pi = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_MUTABLE)
                usb.requestPermission(device, pi)
            }
            onLink(Link.NEEDS_PERMISSION, "")
            return
        }
        permissionAsked = null
        val connection = usb.openDevice(device) ?: run {
            onLink(Link.ERROR, "could not open ${device.productName ?: "USB device"}")
            return
        }
        val p = driver.ports[0]
        try {
            p.open(connection)
            p.setParameters(BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (e: Exception) {
            runCatching { p.close() }
            onLink(Link.ERROR, e.message ?: e.javaClass.simpleName)
            return
        }
        port = p
        val lines = LineAssembler(onMessage)
        assembler = lines
        io = SerialInputOutputManager(p, this).also { it.start() }
        onLink(Link.OPEN, "Dongle connected (${device.productName ?: driver.javaClass.simpleName})")
        send("hello")
    }

    fun send(command: String) {
        io?.writeAsync((command + "\n").toByteArray())
    }

    @Synchronized
    fun close() {
        io?.setListener(null)
        io?.stop()
        io = null
        runCatching { port?.close() }
        port = null
        assembler = null
    }

    fun release() {
        close()
        runCatching { app.unregisterReceiver(receiver) }
    }

    override fun onNewData(data: ByteArray) {
        assembler?.feed(data)
    }

    override fun onRunError(e: Exception) {
        close()
        // Unplugging shows up here first, before ACTION_USB_DEVICE_DETACHED.
        if (prober.findAllDrivers(usb).isEmpty()) onLink(Link.NO_DONGLE, "Dongle unplugged")
        else onLink(Link.ERROR, e.message ?: e.javaClass.simpleName)
    }

    companion object {
        const val BAUD = 921600
        private const val ACTION_PERMISSION = "io.github.jfuerth.wiimotetester.USB_PERMISSION"

        @Suppress("DEPRECATION")
        private fun Intent.usbDevice(): UsbDevice? = getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
}
