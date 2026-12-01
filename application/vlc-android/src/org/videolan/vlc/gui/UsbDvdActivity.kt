/*
 * ************************************************************************
 *  UsbDvdActivity.kt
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

package org.videolan.vlc.gui

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.resources.util.parcelable
import org.videolan.tools.AppScope
import org.videolan.vlc.R
import org.videolan.vlc.gui.video.VideoPlayerActivity
import org.videolan.vlc.util.UsbDvd

/**
 * Plays the DVD in a USB drive. Android starts it when a USB mass-storage
 * device is plugged in; it can also be started by hand:
 * adb shell am start -n <package>/org.videolan.vlc.gui.UsbDvdActivity
 */
class UsbDvdActivity : Activity() {

    private var permissionReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val usbManager = getSystemService<UsbManager>()
        usbManager?.let { UsbDvd.logDevices(it, "UsbDvdActivity, ${intent.action ?: "started"}") }
        val device = intent.parcelable<UsbDevice>(UsbManager.EXTRA_DEVICE)
            ?: usbManager?.let { UsbDvd.findDrives(it).firstOrNull() }
        when {
            usbManager == null -> fail(R.string.usb_dvd_no_drive)
            device == null -> showDevices(usbManager)
            usbManager.hasPermission(device) -> play(usbManager, device)
            else -> requestPermission(usbManager, device)
        }
    }

    /** No drive: show what Android does report, to tell a USB problem from a VLC one */
    private fun showDevices(usbManager: UsbManager) {
        val devices = UsbDvd.describeDevices(usbManager)
        val message = getString(R.string.usb_dvd_devices) + "\n\n" +
            (devices.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: getString(R.string.usb_dvd_no_devices))
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.usb_dvd_no_drive)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private fun requestPermission(usbManager: UsbManager, device: UsbDevice) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                unregisterPermissionReceiver()
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.i(TAG, "USB permission ${if (granted) "granted" else "refused"} for ${UsbDvd.describe(device)}")
                if (granted) play(usbManager, device) else fail(R.string.usb_dvd_permission_denied)
            }
        }
        permissionReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        // Android adds the result to the intent, so it must be mutable
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, flags))
    }

    private fun play(usbManager: UsbManager, device: UsbDevice) {
        if (!UsbDvd.open(usbManager, device)) return fail(R.string.usb_dvd_open_failed)
        AppScope.launch {
            val disc = withContext(Dispatchers.IO) { UsbDvd.probe(usbManager, device) }
            Log.i(TAG, "play: $disc")
            if (isFinishing || isDestroyed) return@launch
            if (disc == UsbDvd.Disc.Empty) return@launch fail(R.string.usb_dvd_no_disc)
            // Every disc has the same MRL: never resume at another disc's position
            VideoPlayerActivity.start(this@UsbDvdActivity, UsbDvd.MRL, fromStart = true)
            finish()
        }
    }

    private fun fail(@StringRes message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun unregisterPermissionReceiver() {
        permissionReceiver?.let { unregisterReceiver(it) }
        permissionReceiver = null
    }

    override fun onDestroy() {
        unregisterPermissionReceiver()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VLC/UsbDvd"
        private const val ACTION_USB_PERMISSION = "org.videolan.vlc.USB_DVD_PERMISSION"
    }
}
