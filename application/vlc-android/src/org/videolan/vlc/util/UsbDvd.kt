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
import android.util.Log
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.vlc.BuildConfig
import org.videolan.vlc.PlaybackService
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    /** "0e8d:1887 Mass Storage Device [08/02/50]" for each USB device Android reports, for diagnostics */
    fun describeDevices(usbManager: UsbManager): List<String> = usbManager.deviceList.values.map { describe(it) }

    fun describe(device: UsbDevice): String {
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
            .joinToString(" ") { "[%02x/%02x/%02x]".format(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol) }
        val drive = if (isDrive(device)) " ← USB DVD drive" else ""
        return "%04x:%04x %s %s%s".format(device.vendorId, device.productId, device.productName ?: "", interfaces, drive)
    }

    /** Logs what Android reports, to diagnose a drive that is not detected */
    fun logDevices(usbManager: UsbManager, reason: String) {
        val devices = describeDevices(usbManager)
        Log.i(TAG, "USB devices ($reason): ${devices.size}")
        devices.forEach { Log.i(TAG, "  $it") }
    }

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
        val newConnection = usbManager.openDevice(device) ?: return false.also { Log.w(TAG, "cannot open ${describe(device)}") }
        if (!newConnection.claimInterface(usbInterface, true)) {
            Log.w(TAG, "cannot claim interface ${usbInterface.id} of ${describe(device)}")
            newConnection.close()
            return false
        }
        Log.i(TAG, "opened ${describe(device)}, fd ${newConnection.fileDescriptor}")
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
        if (detached.deviceName == device?.deviceName) {
            close()
            forgetDisc()
        }
    }

    /** Points VLC's DVD module to the open drive */
    fun addMediaOptions(media: IMedia, uri: Uri) {
        val fd = connection?.fileDescriptor ?: return
        if (isDriveMrl(uri)) media.addOption(":dvd=usbdvd:$fd")
    }

    /** What a USB DVD drive holds, as far as VLC can tell */
    sealed class Disc {
        /** No USB permission yet: VLC cannot ask the drive */
        object Unknown : Disc()
        object Empty : Disc()
        /** [label] is the disc's volume name, when it could be read */
        data class Inserted(val label: String?) : Disc()
    }

    /** Last result of [probe], shared by the TV home and the browser */
    @Volatile var disc: Disc = Disc.Unknown
        private set

    private fun isPlaying() = PlaybackService.instance?.let { it.hasMedia() && isDriveMrl(it.currentMediaWrapper?.uri) } == true

    /**
     * Asks [device] whether it holds a disc and reads the disc's name. Only
     * with the USB permission (it never asks for it), and never while the
     * drive plays: libdvdcss uses it then. Blocking: call it off the main thread.
     */
    @Synchronized
    fun probe(usbManager: UsbManager, device: UsbDevice): Disc {
        if (isPlaying()) return disc
        val usbInterface = storageInterface(device)
        val result = if (usbInterface == null || !usbManager.hasPermission(device) || !open(usbManager, device)) Disc.Unknown
        else {
            val drive = Bot(connection ?: return disc, usbInterface)
            when (drive.isReady()) {
                false -> Disc.Empty
                true -> Disc.Inserted(drive.readSector(ISO9660_DESCRIPTOR)?.let(::volumeName))
                null -> Disc.Inserted(null) // spinning up: the name comes with a later probe
            }
        }
        if (result != disc) Log.d(TAG, "USB DVD drive: $result")
        disc = result
        return result
    }

    fun forgetDisc() {
        disc = Disc.Unknown
    }

    /** "HP_PRISONER_OF_AZKABAN_DISC2" → "Hp Prisoner Of Azkaban Disc2", from the ISO 9660 descriptor */
    private fun volumeName(sector: ByteArray): String? {
        if (String(sector, 1, 5, Charsets.US_ASCII) != "CD001") return null
        return String(sector, 40, 32, Charsets.US_ASCII).replace('_', ' ').split(' ').filter { it.isNotEmpty() }
            .joinToString(" ") { word -> word.lowercase().replaceFirstChar { it.uppercase() } }.ifEmpty { null }
    }

    /**
     * Minimal USB mass-storage Bulk-Only Transport, only to probe the drive:
     * playback goes through libdvdcss. Commands are padded to 12 bytes, as
     * drives with the CD/DVD command set expect.
     */
    private class Bot(private val connection: UsbDeviceConnection, private val usbInterface: UsbInterface) {
        private val endpoints = (0 until usbInterface.endpointCount).map { usbInterface.getEndpoint(it) }
            .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        private val input = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
        private val output = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }

        /** Sends [cdb] and reads up to [length] bytes back; null if the command failed */
        fun command(cdb: ByteArray, length: Int): ByteArray? {
            val input = input ?: return null
            val output = output ?: return null
            val tag = ++lastTag
            val cbw = ByteBuffer.allocate(CBW_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(CBW_SIGNATURE).putInt(tag).putInt(length)
                .put(if (length > 0) 0x80.toByte() else 0.toByte()).put(0).put(12).put(cdb.copyOf(16)).array()
            if (connection.bulkTransfer(output, cbw, cbw.size, TIMEOUT) != cbw.size) return reset()
            val data = ByteArray(length)
            var received = 0
            if (length > 0) {
                received = connection.bulkTransfer(input, data, length, TIMEOUT)
                if (received < 0) {
                    clearHalt(input.address) // the status tells what happened
                    received = 0
                }
            }
            val csw = ByteArray(CSW_SIZE)
            var size = connection.bulkTransfer(input, csw, csw.size, TIMEOUT)
            if (size < 0) {
                clearHalt(input.address)
                size = connection.bulkTransfer(input, csw, csw.size, TIMEOUT)
            }
            val status = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
            if (size != CSW_SIZE || status.getInt(0) != CSW_SIGNATURE || status.getInt(4) != tag) return reset()
            return if (csw[12].toInt() == 0) data.copyOf(received) else null
        }

        /** true: a disc is ready, false: no disc, null: not ready yet or unknown */
        fun isReady(): Boolean? {
            repeat(3) {
                if (command(byteArrayOf(0x00), 0) != null) return true // TEST UNIT READY
                val sense = command(byteArrayOf(0x03, 0, 0, 0, 18), 18) // REQUEST SENSE
                if (sense == null || sense.size < 14) return null
                val key = sense[2].toInt() and 0x0f
                if (key == 0x02 && sense[12].toInt() and 0xff == 0x3a) return false // medium not present
                if (key != 0x06) return null // anything but "unit attention" (disc changed): try later
            }
            return null
        }

        fun readSector(lba: Int) = command(byteArrayOf(0x28, 0, (lba shr 24).toByte(), (lba shr 16).toByte(),
            (lba shr 8).toByte(), lba.toByte(), 0, 0, 1), SECTOR_SIZE)?.takeIf { it.size == SECTOR_SIZE }

        private fun clearHalt(endpoint: Int) {
            connection.controlTransfer(0x02, 0x01 /* CLEAR_FEATURE */, 0 /* ENDPOINT_HALT */, endpoint, null, 0, TIMEOUT)
        }

        /** Bulk-Only Mass Storage Reset after a transport error */
        private fun reset(): ByteArray? {
            connection.controlTransfer(0x21, 0xff, 0, usbInterface.id, null, 0, TIMEOUT)
            input?.let { clearHalt(it.address) }
            output?.let { clearHalt(it.address) }
            return null
        }
    }

    private const val TAG = "VLC/UsbDvd"
    private const val ISO9660_DESCRIPTOR = 16
    private const val SECTOR_SIZE = 2048
    private const val CBW_SIGNATURE = 0x43425355
    private const val CSW_SIGNATURE = 0x53425355
    private const val CBW_SIZE = 31
    private const val CSW_SIZE = 13
    private const val TIMEOUT = 5000
    private var lastTag = 0
}
