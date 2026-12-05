package org.osservatorionessuno.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

private const val TAG = "UsbBulkDevice"

/**
 * One vendor-class bulk interface of an attached USB device, with this phone as the host: what ADB (libadb) and
 * usbmux (libidevice) both run on. Both libraries take the raw chunk mover as an interface; [adb] and [mux] adapt
 * this one to each. Transfers are queued requests on direct buffers so nothing on the Java heap is pinned while
 * a transfer waits, and a pulled cable fails the pending transfer at once through the detach broadcast.
 */
class UsbBulkDevice private constructor(
    context: Context,
    device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) : Closeable {
    /** An interface to look for: class, subclass and protocol of its descriptor. */
    data class Kind(val interfaceClass: Int, val subclass: Int, val protocol: Int)

    companion object {
        /** usbfs no longer caps a request at 16 KiB from API 28: one request per payload. */
        const val MAX_BULK_SIZE = 1 shl 20
        // One wait on a queued request; it stays queued across timeouts, this only re-checks close().
        private const val WAIT_SLICE_MS = 1_000L
        // The other side drains a write at once; one it does not accept within this is a dead link.
        private const val WRITE_TIMEOUT_MS = 10_000L

        /**
         * Where [kind] is exposed on [device]: the configuration and interface, highest-numbered configuration
         * first (an iPhone's default configuration lacks usbmux; the ADB one is in every configuration).
         */
        fun find(device: UsbDevice, kind: Kind): Pair<UsbConfiguration, UsbInterface>? {
            for (c in device.configurationCount - 1 downTo 0) {
                val config = device.getConfiguration(c)
                for (i in 0 until config.interfaceCount) {
                    val iface = config.getInterface(i)
                    if (iface.interfaceClass == kind.interfaceClass && iface.interfaceSubclass == kind.subclass && iface.interfaceProtocol == kind.protocol) {
                        return config to iface
                    }
                }
            }
            return null
        }

        fun exposes(device: UsbDevice, kind: Kind): Boolean = find(device, kind) != null

        /**
         * USB permission already granted: selects the configuration exposing [kind], claims its interface and
         * discards whatever a previous session left queued on the IN endpoint.
         */
        fun open(context: Context, device: UsbDevice, kind: Kind): UsbBulkDevice {
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IOException("USB host service is unavailable")
            val (config, iface) = find(device, kind) ?: throw IOException("${device.deviceName} exposes no $kind interface")
            val bulk = (0 until iface.endpointCount).map(iface::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val epIn = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: throw IOException("$kind interface lacks a bulk IN endpoint")
            val epOut = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: throw IOException("$kind interface lacks a bulk OUT endpoint")
            val connection = usbManager.openDevice(device) ?: throw IOException("Could not open ${device.deviceName}; USB permission granted?")
            try {
                // Android has no getter for the active configuration; selecting the active one again is refused
                // on some kernels, so a refusal is only fatal if the claim below fails too.
                if (!connection.setConfiguration(config)) Log.w(TAG, "setConfiguration(${config.id}) refused")
                if (!connection.claimInterface(iface, true)) throw IOException("Could not claim the $kind interface")
                drainStaleInput(connection, epIn)
                return UsbBulkDevice(context, device, connection, iface, epIn, epOut)
            } catch (t: Throwable) {
                connection.close()
                throw t
            }
        }

        /** Best-effort and time-bounded: bytes a session torn down mid-transfer left buffered. */
        private fun drainStaleInput(connection: UsbDeviceConnection, epIn: UsbEndpoint) {
            // Packet-aligned buffer and a short timeout, so a full IN packet can never overflow the request.
            val scratch = ByteArray(16 * 1024)
            val deadline = System.currentTimeMillis() + 250
            while (System.currentTimeMillis() < deadline) {
                if (connection.bulkTransfer(epIn, scratch, scratch.size, 50) <= 0) return
            }
        }
    }

    private val appContext = context.applicationContext
    private val inRequest = UsbRequest()
    private val outRequest = UsbRequest()
    private val inBuffer: ByteBuffer = ByteBuffer.allocateDirect(MAX_BULK_SIZE)
    private val outBuffer: ByteBuffer = ByteBuffer.allocateDirect(MAX_BULK_SIZE)
    // requestWait() hands back whichever request finished, so the reader may reap the writer's completion and
    // vice versa; they pass them to each other here.
    private val reaped = Object()
    private var inDone = false
    private var outDone = false
    private var reaping = false
    private var failed = false
    @Volatile private var closed = false
    private var detachReceiver: BroadcastReceiver?

    /** wMaxPacketSize of the OUT endpoint: 512 on high-speed, 1024 on SuperSpeed devices. */
    val maxPacketSize: Int = epOut.maxPacketSize
    val isOpen: Boolean get() = !closed

    init {
        if (!inRequest.initialize(connection, epIn) || !outRequest.initialize(connection, epOut)) {
            connection.close()
            throw IOException("Could not initialize the USB requests")
        }
        val name = device.deviceName
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val gone = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (gone?.deviceName == name) close()
            }
        }
        detachReceiver = receiver
        ContextCompat.registerReceiver(appContext, receiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Reads one chunk into `buffer[offset, offset+length)`; blocks until data arrives or the device is gone. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val len = minOf(length, MAX_BULK_SIZE)
        while (true) {
            inBuffer.clear()
            inBuffer.limit(len)
            if (!inRequest.queue(inBuffer)) throw IOException(if (closed) "USB device closed" else "USB bulk read failed to queue")
            await(inRequest, 0)
            val n = inBuffer.position()
            if (n > 0) {
                inBuffer.flip()
                inBuffer.get(buffer, offset, n)
                return n
            }
            // A zero-length packet terminates a transfer; read on.
        }
    }

    /** Writes exactly [length] bytes; `length == 0` sends a zero-length packet. */
    fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (length == 0) {
            // usbmux ends a packet that fills its last USB packet with a ZLP; a plain transfer is the known way to send one.
            if (connection.bulkTransfer(epOut, buffer, offset, 0, WRITE_TIMEOUT_MS.toInt()) < 0) throw IOException("USB zero-length write failed")
            return
        }
        // Callers hand over at most MAX_BULK_SIZE bytes.
        outBuffer.clear()
        outBuffer.put(buffer, offset, length)
        outBuffer.flip()
        if (!outRequest.queue(outBuffer)) throw IOException(if (closed) "USB device closed" else "USB bulk write failed to queue")
        await(outRequest, System.currentTimeMillis() + WRITE_TIMEOUT_MS)
        val n = outBuffer.position()
        if (n != length) throw IOException(if (closed) "USB device closed" else "USB bulk write failed ($n/$length)")
    }

    /**
     * Blocks until [request] has completed. One thread at a time reaps completions for both requests
     * (requestWait hands back whichever finished); the other waits on the monitor and is woken the moment its
     * request is reaped. [deadline] 0 waits forever.
     */
    private fun await(request: UsbRequest, deadline: Long) {
        val isIn = request === inRequest
        while (true) {
            synchronized(reaped) {
                if (if (isIn) inDone else outDone) {
                    if (isIn) inDone = false else outDone = false
                    return
                }
                if (closed) throw IOException("USB device closed")
                if (failed) throw IOException("USB transfer failed")
                if (deadline != 0L && System.currentTimeMillis() >= deadline) {
                    request.cancel()
                    throw IOException("USB bulk write timed out after $WRITE_TIMEOUT_MS ms")
                }
                if (reaping) {
                    val wait = if (deadline == 0L) WAIT_SLICE_MS else maxOf(1, minOf(WAIT_SLICE_MS, deadline - System.currentTimeMillis()))
                    try {
                        reaped.wait(wait)
                    } catch (e: InterruptedException) {
                        throw InterruptedIOException("interrupted waiting for a USB transfer")
                    }
                    continue
                }
                reaping = true
            }
            var done: UsbRequest? = null
            var timedOut = false
            try {
                done = connection.requestWait(WAIT_SLICE_MS)
            } catch (e: TimeoutException) {
                timedOut = true
            } finally {
                synchronized(reaped) {
                    reaping = false
                    when {
                        done === inRequest -> inDone = true
                        done === outRequest -> outDone = true
                        done == null && !timedOut && !closed -> failed = true
                    }
                    reaped.notifyAll()
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        // Cancelling the requests and closing the connection unblock a waiting read or write.
        closed = true
        synchronized(reaped) { reaped.notifyAll() }
        detachReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        detachReceiver = null
        inRequest.cancel()
        outRequest.cancel()
        try {
            connection.releaseInterface(iface)
        } finally {
            connection.close()
            inRequest.close()
            outRequest.close()
        }
    }

    /** This device as libadb sees it. */
    fun adb(): io.github.muntashirakon.adb.UsbBulkIo = object : io.github.muntashirakon.adb.UsbBulkIo {
        override fun bulkRead(buffer: ByteArray, offset: Int, length: Int) = read(buffer, offset, length)
        override fun bulkWrite(buffer: ByteArray, offset: Int, length: Int) = write(buffer, offset, length)
        override fun getMaxBulkSize() = MAX_BULK_SIZE
        override fun isConnected() = isOpen
        override fun close() = this@UsbBulkDevice.close()
    }

    /** This device as libidevice sees it. */
    fun mux(): org.osservatorionessuno.libidevice.usbmux.UsbBulkIo = object : org.osservatorionessuno.libidevice.usbmux.UsbBulkIo {
        override fun bulkRead(buffer: ByteArray, offset: Int, length: Int) = read(buffer, offset, length)
        override fun bulkWrite(buffer: ByteArray, offset: Int, length: Int) = write(buffer, offset, length)
        override val maxBulkSize = MAX_BULK_SIZE
        override val maxPacketSize = this@UsbBulkDevice.maxPacketSize
        override fun close() = this@UsbBulkDevice.close()
    }
}
