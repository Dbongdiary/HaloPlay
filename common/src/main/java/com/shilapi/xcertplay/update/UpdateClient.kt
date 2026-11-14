package com.shilapi.xcertplay.update

import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLConnection

/** HaloPlay private builds are updated manually; this client never opens a network connection. */
internal object UpdateClient {
    internal const val RELEASES_URL = ""
    internal const val MAXIMUM_DOWNLOAD_BYTES = 64L * 1024 * 1024

    internal fun fetchText(
        url: String,
        accept: String?,
        userAgent: String,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
    ): String = throw IOException("Online update checks are disabled in HaloPlay")

    internal fun download(url: String, destination: File, onProgress: (Long, Long?) -> Unit): Unit =
        throw IOException("Online APK downloads are disabled in HaloPlay")
}
