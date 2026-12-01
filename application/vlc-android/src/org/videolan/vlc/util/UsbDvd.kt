/*
 * ************************************************************************
 *  UsbDvd.kt
 * *************************************************************************
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 */

package org.videolan.vlc.util

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.system.Os
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.vlc.BuildConfig

/**
 * DVD playback from USB drives on devices without a CD-ROM driver, such as
 * Android TVs.
 *
 * The app opens the drive with Android's USB API and keeps the connection
 * while playing. VLC's DVD module gets "usbdvd:<fd>" as its device, and
 * libdvdcss talks to the drive itself over USB (libdvdcss src/usb.c).
 */
object UsbDvd {
    val MRL: Uri = Uri.parse("dvd://")

    /** Location of the "USB DVD drive" entry in the storage browser */
    const val BROWSER_SCHEME = "usbdvd"
    const val BROWSER_ENTRY = "$BROWSER_SCHEME://"

    private const val SUBCLASS_ATAPI = 0x02 // CD/DVD command set; USB sticks use 0x06
    private const val PROTOCOL_BULK_ONLY = 0x50

    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var device: UsbDevice? = null

    /** The mass-storage interface of USB DVD drives, told apart from USB sticks by its subclass */
    private fun storageInterface(device: UsbDevice): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && it.interfaceSubclass == SUBCLASS_ATAPI &&
                it.interfaceProtocol == PROTOCOL_BULK_ONLY
        }

    fun isDrive(device: UsbDevice) = storageInterface(device) != null

    fun findDrives(usbManager: UsbManager) = usbManager.deviceList.values.filter { isDrive(it) }

    /** dvd:// with no location (a title may follow): the drive, not an ISO or a folder */
    private fun isDriveMrl(uri: Uri?) = uri != null && uri.scheme == MRL.scheme &&
        uri.authority.isNullOrEmpty() && uri.path.isNullOrEmpty()

    /** Whether [uri] is a disc being read from the open drive */
    fun isOpen(uri: Uri?) = connection != null && isDriveMrl(uri)

    /** Opens the drive and takes it from Android's storage driver. Needs the USB permission. */
    @Synchronized
    fun open(usbManager: UsbManager, device: UsbDevice): Boolean {
        // Already open, maybe playing: keep the descriptor libdvdcss is reading
        if (connection != null && this.device?.deviceName == device.deviceName) return true
        close()
        val usbInterface = storageInterface(device) ?: return false
        val newConnection = usbManager.openDevice(device) ?: return false
        if (!newConnection.claimInterface(usbInterface, true)) {
            newConnection.close()
            return false
        }
        connection = newConnection
        this.device = device
        // libdvdcss logs to logcat (tag "libdvdcss"); show its debug messages too
        if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            Os.setenv("DVDCSS_VERBOSE", "2", true)
        return true
    }

    @Synchronized
    fun close() {
        connection?.close()
        connection = null
        device = null
    }

    fun onDetached(detached: UsbDevice) {
        if (detached.deviceName == device?.deviceName) close()
    }

    /** Points VLC's DVD module to the open drive */
    fun addMediaOptions(media: IMedia, uri: Uri) {
        val fd = connection?.fileDescriptor ?: return
        if (isDriveMrl(uri)) media.addOption(":dvd=usbdvd:$fd")
    }
}
