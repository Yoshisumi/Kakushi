package app.yoshisumi.kakushi

import android.util.Base64
import java.io.File
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal fun backupUrl(text: String): URL {
    require(text.length in 1..2048 && '\\' !in text)
    val uri = URI(text).parseServerAuthority()
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && '%' !in uri.host && uri.rawUserInfo == null)
    require(uri.port == -1 || uri.port in 1..65535)
    require(uri.rawQuery == null && uri.rawFragment == null && uri.normalize() == uri)
    require(uri.rawAuthority == uri.host + if (uri.port == -1) "" else ":${uri.port}")
    require(uri.rawPath.endsWith(".kakushi") && !uri.rawPath.contains('%'))
    // URI.normalize() preserves leading /../ components on the JDK.
    require(uri.rawPath.split('/').none { it == "." || it == ".." })
    return uri.toURL()
}

internal class BackupDav(
    private val endpoint: String, private val user: String, private val password: CharArray,
) {
    fun transfer(file: File, upload: Boolean, checkActive: () -> Unit) {
        require(user.isNotBlank() && ':' !in user && user.none(Char::isISOControl))
        require(password.isNotEmpty())
        val request = backupUrl(endpoint).openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 15000
            request.readTimeout = 30000
            request.requestMethod = if (upload) "PUT" else "GET"
            request.setRequestProperty("Accept-Encoding", "identity")
            val bytes = "$user:${String(password)}".encodeToByteArray()
            try {
                request.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(bytes, Base64.NO_WRAP))
            } finally {
                bytes.fill(0)
            }
            checkActive()
            if (upload) {
                require(file.length() in 1L..BACKUP_LIMIT.toLong())
                request.doOutput = true
                request.setFixedLengthStreamingMode(file.length())
                request.setRequestProperty("Content-Type", "application/octet-stream")
                request.setRequestProperty("If-None-Match", "*")
                request.outputStream.use { out ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(32768)
                        while (true) {
                            checkActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
                check(request.responseCode in setOf(200, 201, 204))
            } else {
                check(request.responseCode == 200)
                require(request.contentLengthLong <= BACKUP_LIMIT)
                request.inputStream.use { input ->
                    val start = System.nanoTime()
                    file.outputStream().use { out ->
                        val buffer = ByteArray(32768)
                        var remaining = BACKUP_LIMIT
                        while (true) {
                            checkActive()
                            check(System.nanoTime() - start < 120_000_000_000L)
                            val n = input.read(buffer)
                            if (n < 0) break
                            require(n in 1..remaining)
                            remaining -= n
                            out.write(buffer, 0, n)
                        }
                        require(remaining < BACKUP_LIMIT)
                    }
                }
            }
        } finally {
            request.disconnect()
        }
    }
}
