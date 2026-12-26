package com.lunaexplorer.app.storage

import okhttp3.HttpUrl

// Compare server names across accounts and protocols without resolving DNS or opening a socket.
internal fun storageHost(host: String): String {
    val name = host.trimEnd('.')
    return try {
        HttpUrl.Builder().scheme("https").host(name).build().host
    } catch (_: IllegalArgumentException) {
        name.lowercase()
    }
}
