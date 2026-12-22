package app.yoshisumi.kakushi

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal data class BackupAppearance(val theme: Int, val dynamic: Boolean, val nothing: Boolean)

internal const val BACKUP_LIMIT = 18 * 1024 * 1024
internal const val MAX_PROFILES = 128
private const val MAX_FILES = 512
private const val MAGIC = 0x4b414b01
private const val PAYLOAD_V2 = 0x4b425002
private const val MAX_RULE_BYTES = 64 * 1024
private val resourceTypes = setOf("yaml", "yml", "mrs", "list", "txt", "json")

// Fixed parameters, including on API 24. Never let a remote file specify KDF cost.
internal fun protectBackup(input: File, output: File, password: CharArray, encrypt: Boolean) {
    require(input.length() in 1L..BACKUP_LIMIT.toLong())
    require(password.size in 12..256)
    val random = SecureRandom()
    DataInputStream(input.inputStream().buffered()).use { source ->
        DataOutputStream(output.outputStream().buffered()).use { target ->
            if (encrypt) target.writeInt(MAGIC) else require(source.readInt() == MAGIC)
            fun parameter(size: Int) = ByteArray(size).also {
                if (encrypt) {
                    random.nextBytes(it)
                    target.write(it)
                } else source.readFully(it)
            }
            val salt = parameter(16)
            val nonce = parameter(12)
            val spec = PBEKeySpec(password, salt, 1_300_000, 256)
            val key = try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            try {
                cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                    SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            } finally {
                key.fill(0)
            }
            val buffer = ByteArray(32768)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                cipher.update(buffer, 0, n)?.let { target.write(it) }
            }
            // Always verify the tag before returning the private staging file to the parser.
            target.write(cipher.doFinal())
        }
    }
    require(output.length() in 1L..BACKUP_LIMIT.toLong())
}

private fun transfer(source: InputStream, target: OutputStream, size: Int, buffer: ByteArray) {
    var left = size
    while (left > 0) {
        val n = source.read(buffer, 0, minOf(left, buffer.size))
        require(n > 0)
        target.write(buffer, 0, n)
        left -= n
    }
}

internal class BackupPathException : IllegalArgumentException()

private fun allowedPath(path: String): Boolean {
    if (path == CONFIG) return true
    if (path.length !in 1..512 || ':' in path || path.equals(CONFIG, true)) return false
    val parts = path.split('/')
    return parts.size <= 8 && parts.all { validLeaf(it) && it.encodeToByteArray(throwOnInvalidSequence = true).size <= 255 } &&
        path.substringAfterLast('.').lowercase() in resourceTypes
}

// Length-delimited, uncompressed records. No ZIP reader, symlink entries or attacker-controlled expansion.
internal fun ProfileStore.writeBackup(
    target: File, profiles: List<ProfileInfo>, appearance: BackupAppearance?, resources: Boolean,
    generate: (JSONObject, (File) -> Unit) -> Unit = { _, _ -> error("Composite generator required") },
) = exclusiveSnapshot {
    require(profiles.size <= MAX_PROFILES && (profiles.isNotEmpty() || appearance != null))
    val current = list().associateBy { it.id }
    val buffer = ByteArray(32768)
    var remaining = MAX_FILES
    DataOutputStream(target.outputStream().buffered()).use { out ->
        out.writeInt(PAYLOAD_V2)
        out.writeInt(appearance?.let { it.theme + (if (it.dynamic) 4 else 0) + (if (it.nothing) 8 else 0) } ?: -1)
        out.writeInt(profiles.size)
        for (profile in profiles) {
            if (current[profile.id] != profile) throw ProfileConflict()
            out.writeUTF(profile.name)
            val rules = extraRuleLines(extraRules(profile).joinToString("\n"))
                .joinToString("\n").encodeToByteArray(throwOnInvalidSequence = true)
            require(rules.size <= MAX_RULE_BYTES)
            out.writeInt(rules.size)
            out.write(rules)
            fun record(path: String, file: File = resolve(profile, path)) {
                require(remaining-- > 0)
                val length = file.length()
                require(file.isFile && length in 1L..YAML_LIMIT.toLong())
                out.writeUTF(path)
                out.writeInt(length.toInt())
                require(out.size() + length <= BACKUP_LIMIT - 64)
                file.inputStream().use { transfer(it, out, length.toInt(), buffer) }
            }
            val metadata = composite(profile)
            if (metadata == null) record(CONFIG) else {
                val plan = ComposeProfilePlan.decode(metadata)
                checkCompositeSources(plan.sources, profile)
                var written = false
                generate(plan.encode()) { staged ->
                    check(!written && staged.canonicalFile != resolve(profile, CONFIG))
                    validateGenerated(staged, ProfileValidation(false, rules = extraRules(profile)))
                    record(CONFIG, staged)
                    written = true
                }
                check(written)
            }
            if (resources) {
                // Look beyond the archive limits: only an actual resource makes a deep tree invalid.
                val directories = ArrayDeque<String>()
                directories.addLast("")
                while (directories.isNotEmpty()) {
                    val parent = directories.removeLast()
                    for (child in files(profile, parent)) {
                        val path = if (parent.isEmpty()) child.name else "$parent/${child.name}"
                        if (child.isDirectory) directories.addLast(path)
                        else if (path != CONFIG && child.extension.lowercase() in resourceTypes) {
                            if (!allowedPath(path)) throw BackupPathException()
                            record(path)
                        }
                    }
                }
            }
            out.writeUTF("")
        }
        require(out.size() <= BACKUP_LIMIT - 48)
    }
}

internal data class BackupResult(val count: Int, val appearance: BackupAppearance?)
internal class PendingProfile(val directory: File, val name: String, val rules: String)

internal fun ProfileStore.mergeBackup(
    source: File, work: File, beforePublish: () -> Unit = {}, checkActive: () -> Unit = {},
): BackupResult {
    require(source.length() in 1L..BACKUP_LIMIT.toLong())
    checkBackupWork(work)
    val pending = mutableListOf<PendingProfile>()
    val buffer = ByteArray(32768)
    var remaining = MAX_FILES
    val appearance = DataInputStream(source.inputStream().buffered()).use { input ->
        // V1 starts directly with appearance flags, and has no rule field.
        val first = input.readInt()
        val flags = if (first == PAYLOAD_V2) input.readInt() else first
        require(flags == -1 || (flags in 0..14 && (flags and 3) <= 2))
        val count = input.readInt()
        require(count in 0..MAX_PROFILES && (count > 0 || flags != -1))
        repeat(count) { index ->
            checkActive()
            val name = input.readUTF()
            require(name == cleanProfileName(name))
            val rules = if (first == PAYLOAD_V2) {
                val length = input.readInt()
                require(length in 0..MAX_RULE_BYTES)
                val bytes = ByteArray(length)
                input.readFully(bytes)
                extraRuleLines(bytes.decodeToString(throwOnInvalidSequence = true)).joinToString("\n")
            } else ""
            val dir = File(work, "profile-$index")
            check(dir.mkdir())
            var path = input.readUTF()
            require(path == CONFIG)
            while (path.isNotEmpty()) {
                require(remaining-- > 0 && allowedPath(path))
                val file = File(dir, path)
                require(file.canonicalFile == file.absoluteFile)
                val size = input.readInt()
                require(size in 1..YAML_LIMIT)
                val parent = checkNotNull(file.parentFile)
                check(parent.isDirectory || parent.mkdirs())
                check(file.createNewFile())
                file.outputStream().use { transfer(input, it, size, buffer) }
                path = input.readUTF()
            }
            // Restores are local and unselected. Preserve legacy ciphertext as
            // opaque bytes; never send it to the YAML parser or restore keys.
            val config = File(dir, CONFIG)
            if (!config.isEncryptedProfile()) {
                val extra = if (rules.isEmpty()) emptyList() else rules.lines()
                validateGenerated(config, ProfileValidation(false, rules = extra))
            }
            pending += PendingProfile(dir, name, rules)
        }
        require(input.read() == -1)
        if (flags == -1) null else BackupAppearance(flags and 3, flags and 4 != 0, flags and 8 != 0)
    }
    checkActive()
    if (pending.isNotEmpty()) {
        beforePublish()
        publishBackup(pending, checkActive)
    }
    return BackupResult(pending.size, appearance)
}
