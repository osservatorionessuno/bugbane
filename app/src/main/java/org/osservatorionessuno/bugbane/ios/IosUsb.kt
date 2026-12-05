package org.osservatorionessuno.bugbane.ios

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import org.osservatorionessuno.libidevice.usbmux.UsbBulkIo
import org.osservatorionessuno.libidevice.usbmux.UsbMux
import java.io.IOException

private const val TAG = "IosUsb"

/** The usbmux interface of an attached iPhone, through Android's USB host API (this phone is the host). */
object IosUsb {
    private const val VENDOR_APPLE = 0x05ac
    // The "Apple USB Multiplexor" interface: vendor class, subclass 0xfe, protocol 2.
    private const val MUX_CLASS = 0xff
    private const val MUX_SUBCLASS = 0xfe
    private const val MUX_PROTOCOL = 2
    // Shorter than the mux's own timeouts; only here so a close() can unblock the reader.
    private const val READ_SLICE_MS = 500
    private const val WRITE_TIMEOUT_MS = 10_000

    fun isAppleDevice(device: UsbDevice): Boolean = device.vendorId == VENDOR_APPLE && muxInterface(device) != null

    /** The highest-numbered configuration exposing the mux interface, the one usbmuxd picks; the default one usually lacks it. */
    private fun muxInterface(device: UsbDevice): Pair<UsbConfiguration, UsbInterface>? {
        for (c in device.configurationCount - 1 downTo 0) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                val iface = config.getInterface(i)
                if (iface.interfaceClass == MUX_CLASS && iface.interfaceSubclass == MUX_SUBCLASS && iface.interfaceProtocol == MUX_PROTOCOL) {
                    return config to iface
                }
            }
        }
        return null
    }

    /** USB permission already granted: selects the configuration, claims the interface and opens the mux. */
    fun open(usbManager: UsbManager, device: UsbDevice): UsbMux {
        val (config, iface) = muxInterface(device) ?: throw IOException("No usbmux interface on ${device.deviceName}")
        val bulk = (0 until iface.endpointCount).map(iface::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val epIn = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: throw IOException("usbmux interface lacks a bulk IN endpoint")
        val epOut = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: throw IOException("usbmux interface lacks a bulk OUT endpoint")
        val connection = usbManager.openDevice(device) ?: throw IOException("Could not open ${device.deviceName}; USB permission granted?")
        try {
            // Fails when this configuration is already the active one; the claim below tells whether it is.
            if (!connection.setConfiguration(config)) Log.w(TAG, "setConfiguration(${config.id}) refused")
            if (!connection.claimInterface(iface, true)) throw IOException("Could not claim the usbmux interface")
            return UsbMux.open(BulkIo(connection, iface, epIn, epOut))
        } catch (t: Throwable) {
            connection.close()
            throw t
        }
    }

    private class BulkIo(
        private val connection: UsbDeviceConnection,
        private val iface: UsbInterface,
        private val epIn: UsbEndpoint,
        private val epOut: UsbEndpoint,
    ) : UsbBulkIo {
        override val maxBulkSize = UsbMux.USB_MTU
        override val maxPacketSize = epOut.maxPacketSize
        @Volatile private var open = true

        override fun bulkRead(buffer: ByteArray, offset: Int, length: Int): Int {
            while (open) {
                val n = connection.bulkTransfer(epIn, buffer, offset, minOf(length, UsbMux.USB_MRU), READ_SLICE_MS)
                if (n >= 0) return n
                // bulkTransfer returns -1 for both a timeout and a pulled cable; the mux's own timeouts catch the latter.
            }
            throw IOException("closed")
        }

        override fun bulkWrite(buffer: ByteArray, offset: Int, length: Int) {
            val n = connection.bulkTransfer(epOut, buffer, offset, length, WRITE_TIMEOUT_MS)
            if (n != length) throw IOException("bulk write: $n of $length bytes")
        }

        override fun close() {
            if (!open) return
            open = false
            runCatching { connection.releaseInterface(iface) }
            connection.close()
        }
    }
}
