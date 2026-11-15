package com.eternallite.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Runtime permissions Nearby Connections needs on this Android version, from the official
 * "Get started" page (manifest ranges: location up to API 32, Bluetooth from 31, Wi-Fi devices from 33).
 */
object NearbyPermissions {
    fun required(): Array<String> {
        val list = mutableListOf<String>()
        val sdk = Build.VERSION.SDK_INT
        if (sdk <= 32) list += Manifest.permission.ACCESS_COARSE_LOCATION
        if (sdk in 29..32) list += Manifest.permission.ACCESS_FINE_LOCATION
        if (sdk >= 31) {
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.BLUETOOTH_CONNECT
            list += Manifest.permission.BLUETOOTH_SCAN
        }
        if (sdk >= 33) list += Manifest.permission.NEARBY_WIFI_DEVICES
        return list.toTypedArray()
    }

    /** Asked for together with the Nearby ones, but the relay works without it. */
    fun optional(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

    fun missing(context: Context): List<String> =
        required().filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

    fun granted(context: Context): Boolean = missing(context).isEmpty()
}
