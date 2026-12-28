package app.yoshisumi.kakushi

import android.content.Context
import android.net.Uri
import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import kotlinx.coroutines.*
import org.json.JSONObject

private const val GEO_MAGIC = 0x4b504701
private const val GEO_MAX = 128 shl 20

internal fun DataOutputStream.geoHeader(target: PairTarget) {
    writeInt(GEO_MAGIC)
    write((target.nonce + target.code).encodeToByteArray())
}

internal fun DataInputStream.checkGeoHeader(target: PairTarget) {
    require(readInt() == GEO_MAGIC)
    val expected = (target.nonce + target.code).encodeToByteArray()
    val actual = ByteArray(expected.size)
    readFully(actual)
    require(MessageDigest.isEqual(expected, actual))
}

internal fun PairTarget.geoLink() = link().replaceFirst("kakushi://pair/", "kakushi://geo/")

internal fun parseGeoLink(text: String): PairTarget? {
    if (!text.startsWith("kakushi://geo/#") || text.length > 180) return null
    return PairTarget.parse(text.replaceFirst("kakushi://geo/", "kakushi://pair/"))
        ?.takeIf { it.endpoint.address != null && it.geoLink() == text }
}

internal fun verifyDatabase(file: File, name: String) {
    require(name in geoFiles && file.length() in 1L..GEO_MAX.toLong())
    require(!ProfileBridge.query("verifyGeo", JSONObject().put("directory", file.path)
        .put("operation", name)).has("error"))
}

internal fun DataInputStream.readDatabase(out: OutputStream, active: () -> Unit) {
    var left = readInt()
    require(left in 1..GEO_MAX)
    val buffer = ByteArray(32768)
    while (left > 0) {
        active()
        val n = minOf(left, buffer.size)
        readFully(buffer, 0, n)
        out.write(buffer, 0, n)
        left -= n
    }
}

// A separate ephemeral LAN socket has no dispatch path to device management.
// Accept one authenticated upload only. Closing the dialog cancels both sockets.
internal suspend fun Context.receiveGeo(show: (String?) -> Unit, progress: (String) -> Unit) =
    withContext(Dispatchers.IO) {
        val lan = deviceLans().first()
        val identity = deviceIdentity
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(lan.address, 0), 2)
            listener.soTimeout = 500
            val target = PairTarget.issue(PairAddress.local(checkNotNull(lan.address.hostAddress), listener.localPort), identity.pin)
            withTimeoutOrNull(INVITE_LIFETIME) {
                show(target.geoLink())
                while (isActive) {
                    val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    socket.use {
                        val peer = PairAddress.local(checkNotNull(it.inetAddress.hostAddress), listener.localPort)
                        require(peer.reachableFrom(lan.address, lan.prefix) && lan in deviceLans())
                        socket.bounded(180_000) {
                            socket.soTimeout = 8000
                            val channel = identity.secure(socket.inputStream, socket.outputStream, true) { true }
                            val input = DataInputStream(channel.input)
                            input.checkGeoHeader(target)
                            listener.close()
                            show(null)
                            socket.soTimeout = 30000
                            GeoUpdates.receive(this@receiveGeo, input, progress)
                            DataOutputStream(channel.output).apply { writeInt(GEO_MAGIC); flush() }
                            Unit
                        }
                    }
                    return@withTimeoutOrNull true
                }
                false
            }.let { check(it == true) }
        }
    }

internal fun Context.availableGeo() = profileStore().let { store ->
    store.geoResources()?.installed ?: store.globalGeoStore().installed()
}

private fun Context.openDatabase(name: String, uri: Uri?): InputStream {
    if (uri != null) {
        require(uri.scheme == "content")
        return requireNotNull(contentResolver.openInputStream(uri))
    }
    val store = profileStore()
    return store.snapshot {
        val geo = store.geoResources()
        val file = geo?.installed?.get(name)
        if (geo == null || file == null || file.global) return@snapshot store.globalGeoStore().open(name)
        val dir = if (file.cached) store.concordGeoHome(geo.profile) else store.resolve(geo.profile, "")
        val path = dir.resolve(file.name)
        require(path.canonicalFile == path && geoKind(path.name) == name)
        path.inputStream()
    }
}

internal suspend fun Context.sendGeo(target: PairTarget, selected: Map<String, Uri>, progress: (String) -> Unit) =
    withContext(Dispatchers.IO) {
        require(target.endpoint.address != null)
        withRemoteWork(noBackupFilesDir) { directory ->
            val files = geoFiles.map { name ->
                progress(name)
                val file = directory.resolve(name)
                openDatabase(name, selected[name]).use { input ->
                    file.outputStream().use { out -> input.copyBounded(out, GEO_MAX) { ensureActive() } }
                }
                verifyDatabase(file, name)
                file
            }
            contact(target.endpoint, target.pin, joining = false, managing = true) { channel ->
                val out = DataOutputStream(BufferedOutputStream(channel.output))
                out.geoHeader(target)
                for (file in files) {
                    progress(file.name)
                    out.writeInt(file.length().toInt())
                    file.inputStream().use { it.copyTo(out, 32768) }
                }
                out.flush()
                check(DataInputStream(channel.input).readInt() == GEO_MAGIC)
            }
        }
    }
