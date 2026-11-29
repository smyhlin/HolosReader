package com.holos.reader.remote

@Suppress("UNUSED_PARAMETER")
internal object ReaderLanDiagnostics {
    const val active = false

    inline fun browse(mode: String, phase: String, announced: Int, resolved: Int, errorCode: Int) = Unit
    inline fun route(phase: String, defaultVpn: Boolean, local: Int, onLink: Int) = Unit
    inline fun transport(phase: String, family: Int) = Unit
}
