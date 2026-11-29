package com.holos.reader.remote

import android.util.Log

internal object ReaderLanDiagnostics {
    const val active = true

    fun browse(mode: String, phase: String, announced: Int, resolved: Int, errorCode: Int) {
        Log.i("HolosReaderLan", "v=1 nsd mode=$mode phase=$phase announced=$announced resolved=$resolved error=$errorCode")
    }

    fun route(phase: String, defaultVpn: Boolean, local: Int, onLink: Int) {
        Log.i("HolosReaderLan", "v=1 lan phase=$phase default_vpn=$defaultVpn local_networks=$local on_link=$onLink")
    }

    fun transport(phase: String, family: Int) {
        Log.i("HolosReaderLan", "v=1 lan phase=$phase ip_family=$family")
    }
}
