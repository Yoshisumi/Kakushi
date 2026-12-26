package app.yoshisumi.kakushi

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.security.auth.x500.X500Principal
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

private const val DEVICE_KEY = "app.yoshisumi.kakushi.device.v1"
internal val localDeviceName get() = deviceName(Build.MODEL.orEmpty())

internal val deviceIdentity by lazy {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!store.containsAlias(DEVICE_KEY)) {
        val spec = KeyGenParameterSpec.Builder(DEVICE_KEY, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setCertificateSubject(X500Principal("CN=Kakushi"))
            .setCertificateNotBefore(Date(0))
            .setCertificateNotAfter(Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(365 * 25L)))
            // Android TLS providers can hash the handshake themselves before
            // delegating the signature to a non-exportable Keystore key.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec)
        }.generateKeyPair()
    }
    DeviceIdentity(store.getKey(DEVICE_KEY, null) as PrivateKey, store.getCertificate(DEVICE_KEY) as X509Certificate)
}

// Always encode direction explicitly. A missing outbound address must never
// turn a saved destination into an inbound authorization.
internal class DeviceRecords(private val file: File) {
    fun read(): List<DevicePeer> {
        if (!file.exists()) return emptyList()
        require(file.isFile && file.length() in 2..65536)
        val data = JSONArray(file.readText())
        require(data.length() <= DEVICE_LIMIT)
        return List(data.length()) { index ->
            val item = data.getJSONObject(index)
            val endpoint = when (item.getString("direction")) {
                "in" -> {
                    require(!item.has("address"))
                    null
                }
                "out" -> PairAddress.parse(item.getString("address"))
                else -> throw IllegalArgumentException()
            }
            // Missing in 0.5.0. Never coerce the string "true", a number or
            // a damaged outbound record into an inbound management grant.
            val full = if (item.has("fullAccess")) item.get("fullAccess") as Boolean else false
            DevicePeer(item.getString("pin"), item.getString("name"), endpoint, full)
        }.also { list -> require(list.distinctBy { it.id }.size == list.size) }
    }

    fun write(peers: List<DevicePeer>) {
        require(peers.size <= DEVICE_LIMIT && peers.distinctBy { it.id }.size == peers.size)
        val data = JSONArray()
        for (item in peers) {
            data.put(JSONObject().put("pin", item.pin).put("name", item.name)
                .put("direction", if (item.endpoint == null) "in" else "out")
                .put("fullAccess", item.fullAccess)
                .put("address", item.endpoint?.text))
        }
        file.atomicWrite { it.write(data.toString().encodeToByteArray()) }
    }
}

// Records are immutable. A pending acknowledgement is only valid for the
// exact record (including absence) that preceded the pairing request.
internal fun List<DevicePeer>.changedDevice(id: String, peer: DevicePeer?, expected: DevicePeer?): List<DevicePeer> {
    require(peer == null || peer.id == id)
    check(firstOrNull { it.id == id } === expected)
    return filterNot { it.id == id } + listOfNotNull(peer)
}

// A request can start with *no* record, then outlive another grant and its
// revocation. Keep a revision even for a deleted direction until process exit.
// Only successful, locally authorized mutations create entries.
internal class DeviceLedger(
    private val file: File, val current: MutableStateFlow<List<DevicePeer>> = MutableStateFlow(emptyList()),
    private val replaced: (DevicePeer) -> Unit = {},
) {
    class Before(val id: String, val peer: DevicePeer?, val revision: Long)
    private val revisions = mutableMapOf<String, Long>()
    private val records = DeviceRecords(file)
    init { current.value = records.read() }

    @Synchronized fun beforePairing(id: String): Before {
        val list = current.value
        val saved = list.firstOrNull { it.id == id }
        check(saved != null || list.size < DEVICE_LIMIT)
        return Before(id, saved, revisions[id] ?: 0L)
    }

    private fun publish(id: String, next: List<DevicePeer>) {
        val prior = current.value.firstOrNull { it.id == id }
        revisions[id] = (revisions[id] ?: 0L) + 1L
        current.value = next
        if (prior != null) replaced(prior)
    }

    @Synchronized fun change(id: String, peer: DevicePeer?, expected: DevicePeer?) {
        val next = current.value.changedDevice(id, peer, expected)
        records.write(next)
        publish(id, next)
    }

    @Synchronized fun grant(before: Before, peer: DevicePeer) {
        check(peer.endpoint == null && before.id == peer.id && (revisions[peer.id] ?: 0L) == before.revision)
        change(peer.id, peer, before.peer)
    }

    // Save and fsync a candidate before acknowledging the receiver, but don't
    // replace a working route until the final receipt. The candidate is inside
    // a leased no-backup directory; a crash or disconnect never activates it.
    @Synchronized fun prepare(before: Before, peer: DevicePeer, dir: File): () -> Unit {
        check(peer.endpoint != null && before.id == peer.id && (revisions[peer.id] ?: 0L) == before.revision)
        val original = current.value
        val next = original.changedDevice(peer.id, peer, before.peer)
        val staged = File(dir, "candidate")
        check(!staged.exists())
        DeviceRecords(staged).write(next)
        return {
            synchronized(this) {
                check((revisions[peer.id] ?: 0L) == before.revision)
                if (current.value === original) {
                    check(staged.renameTo(file))
                    publish(peer.id, next)
                } else {
                    // An unrelated direction changed during the handshake.
                    change(peer.id, peer, before.peer)
                }
            }
        }
    }
}

// Only public identities and routes enter the no-backup directory. Preferences
// remember the listener settings, never grants or the current enabled state.
internal object DeviceStore {
    val peers = MutableStateFlow<List<DevicePeer>>(emptyList())
    @Volatile private var loaded: DeviceLedger? = null
    private val ledger get() = checkNotNull(loaded)
    private fun prefs(context: Context) = context.getSharedPreferences("paired-devices", Context.MODE_PRIVATE)
    fun port(context: Context) = prefs(context).getInt("port", PAIR_PORT).takeIf { it in 1024..65535 } ?: PAIR_PORT
    fun published(context: Context) = prefs(context).getString("public", null).orEmpty()
    fun preferredLan(context: Context) = prefs(context).getString("preferredLan", null)
    fun saveHost(context: Context, port: Int, published: String?, preferredLan: String?) =
        prefs(context).edit {
            putInt("port", port)
            putString("public", published)
            putString("preferredLan", preferredLan)
        }

    @Synchronized fun load(context: Context) {
        if (loaded != null) return
        loaded = DeviceLedger(File(context.noBackupFilesDir, "paired-devices.json"), peers,
            DeviceHost.operations::replaced)
    }

    fun change(context: Context, id: String, peer: DevicePeer?, expected: DevicePeer?) {
        load(context)
        ledger.change(id, peer, expected)
    }

    fun inbound(pin: String) = peers.value.firstOrNull { it.endpoint == null && it.pin == pin }
    fun beforePairing(id: String) = ledger.beforePairing(id)

    fun grant(before: DeviceLedger.Before, peer: DevicePeer) = ledger.grant(before, peer)
    fun prepare(before: DeviceLedger.Before, peer: DevicePeer, dir: File) = ledger.prepare(before, peer, dir)
}
