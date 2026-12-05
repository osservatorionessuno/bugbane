package org.osservatorionessuno.bugbane.ios

import android.content.Context
import android.hardware.usb.UsbDevice
import org.osservatorionessuno.libidevice.usbmux.UsbMux
import org.osservatorionessuno.usb.UsbBulkDevice

/** The usbmux interface of an attached iPhone. */
object IosUsb {
    private const val VENDOR_APPLE = 0x05ac
    // The "Apple USB Multiplexor" interface: vendor class, subclass 0xfe, protocol 2.
    private val MUX = UsbBulkDevice.Kind(0xff, 0xfe, 2)

    fun isAppleDevice(device: UsbDevice): Boolean = device.vendorId == VENDOR_APPLE && UsbBulkDevice.exposes(device, MUX)

    /** USB permission already granted. */
    fun open(context: Context, device: UsbDevice): UsbMux = UsbMux.open(UsbBulkDevice.open(context, device, MUX).mux())
}
