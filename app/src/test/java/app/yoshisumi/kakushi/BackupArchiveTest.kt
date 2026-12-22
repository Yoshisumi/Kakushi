package app.yoshisumi.kakushi

import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = ProfileStore(temp.root) { "Legacy" }

    @Test fun mixed032BackupRestoresCiphertextOnlyAsAnInactiveExportableCopy() {
        val original = store
        val encrypted = "-----BEGIN AGE ENCRYPTED FILE-----\r\nYWdl\r\n-----END AGE ENCRYPTED FILE-----\r\n"
            .encodeToByteArray()
        File(temp.newFolder("mihomo"), CONFIG).writeBytes(encrypted)
        val sentinel = File(temp.newFolder("identities"), "placeholder").apply { writeText("synthetic-marker") }
        original.stage("mode: rule".byteInputStream(), true) { original.install(it, "Plain") }
        val backup = temp.newFile()
        original.writeBackup(backup, original.list(), null, true)
        assertFalse(backup.readBytes().decodeToString().contains("synthetic-marker"))

        val base = temp.newFolder("restored")
        val identities = File(base, "identities").apply { check(mkdir()) }
        val before = File(identities, "untouched").apply { writeText("local-marker") }
        var validations = 0
        val restored = ProfileStore(base, validate = { file, _ ->
            assertFalse(file.isEncryptedProfile())
            validations++
        }) { "Empty" }
        val work = File(base, "work").apply { check(mkdir()) }
        assertThrows(IllegalArgumentException::class.java) { restored.mergeBackup(backup, identities) }
        assertEquals(BackupResult(2, null), restored.mergeBackup(backup, work))
        assertEquals(1, validations)
        val rows = restored.list()
        assertTrue(rows.none { it.active || it.host != null || it.minutes != 0 })
        val opaque = rows.single { it.encrypted }
        val plain = rows.single { !it.encrypted }
        assertFalse(opaque.batchEligible)
        assertThrows(EncryptedProfile::class.java) { restored.select(opaque) }
        assertThrows(EncryptedProfile::class.java) { restored.checkCompositeSources(listOf(opaque.id)) }
        assertThrows(EncryptedProfile::class.java) { restored.read(opaque, CONFIG) }
        assertThrows(EncryptedProfile::class.java) {
            restored.write(opaque, CONFIG, "mode: direct".byteInputStream(), false)
        }
        restored.select(plain)
        assertEquals("mode: rule", restored.read(plain, CONFIG))
        assertEquals(plain.id, restored.list().single { it.active }.id)
        restored.openForExport(opaque, CONFIG).use { assertArrayEquals(encrypted, it.readBytes()) }
        assertEquals("synthetic-marker", sentinel.readText())
        assertEquals(listOf(before), identities.listFiles()!!.toList())
        assertEquals("local-marker", before.readText())
    }

    @Test fun selectedProfilesMergeWithoutReplacingOrScheduling() {
        val original = store
        original.stage("mode: rule".byteInputStream(), true) {
            original.install(it, "First", "https://example.invalid/source")
        }
        val first = original.list().single()
        val home = original.resolve(first, "")
        File(home, "rules").mkdir()
        File(home, "rules/local.yaml").writeText("payload: []")
        File(home, "cache.db").writeText("cache")
        File(home, "private.key").writeText("excluded")
        original.stage("mode: direct".byteInputStream(), true) { original.install(it, "Other") }
        val before = original.list()
        val file = temp.newFile()
        val appearance = BackupAppearance(2, true, false)
        original.writeBackup(file, before.filter { it.id == first.id }, appearance, true)
        assertFalse(file.readBytes().decodeToString().contains("example.invalid"))
        assertFalse(file.readBytes().decodeToString().contains("excluded"))
        assertEquals(BackupResult(1, appearance), original.mergeBackup(file, temp.newFolder()))
        val after = original.list()
        assertTrue(after.containsAll(before))
        val added = after.single { it !in before }
        assertFalse(added.active)
        assertNull(added.host)
        assertEquals(0, added.minutes)
        assertEquals("mode: rule", original.read(added, CONFIG))
        assertEquals("payload: []", original.read(added, "rules/local.yaml"))
        assertFalse(File(original.resolve(added, ""), "cache.db").exists())
    }

    private fun resourceProfile(): ProfileInfo {
        val target = store
        target.stage("mode: rule".byteInputStream(), true) { target.install(it, "Resources") }
        return target.list().single()
    }

    private fun resource(home: File, path: String) = File(home, path).apply {
        parentFile!!.mkdirs()
        writeText("payload")
    }

    private fun longPath(length: Int) = ("a".repeat(159) + "/").repeat(3) + "x".repeat(length - 484) + ".txt"

    @Test fun pickerRequiresTheOriginalSelectedProfilesAfterRecreation() {
        val original = resourceProfile()
        val selected = BackupSelection(listOf(original), BackupAppearance(1, false, true), true)
        assertTrue(selected.matches(store.list()))
        assertFalse(selected.matches(emptyList()))
        assertFalse(selected.matches(listOf(original.copy(revision = "changed"))))
        assertFalse(selected.matches(listOf(original.copy(id = "replacement"))))
        assertTrue(BackupSelection(emptyList(), selected.appearance, false).matches(emptyList()))
        assertFalse(BackupSelection(emptyList(), null, true).matches(store.list()))
    }

    @Test fun sevenDirectoriesAnd512CharacterResourcesRoundTrip() {
        val profile = resourceProfile()
        val home = store.resolve(profile, "")
        val paths = listOf("d/".repeat(7) + "rules.MRS", longPath(512))
        paths.forEach { resource(home, it) }
        val file = temp.newFile()
        store.writeBackup(file, listOf(profile), null, true)
        store.mergeBackup(file, temp.newFolder())
        val added = store.list().single { it.id != profile.id }
        paths.forEach { assertEquals("payload", store.read(added, it)) }
    }

    @Test fun unsupportedResourcePathsAbortExportAndImport() {
        val original = resourceProfile()
        val home = store.resolve(original, "")
        val file = temp.newFile()
        for (path in listOf("d/".repeat(8) + "a.yml", "d/".repeat(12) + "b.JSON",
            longPath(513), "dir:name/rules.list", "CONFIG.YAML")) {
            val bad = resource(home, path)
            assertThrows(BackupPathException::class.java) {
                store.writeBackup(file, listOf(original), null, true)
            }
            store.writeBackup(file, listOf(original), null, false)
            assertTrue(bad.delete())
            val archive = raw { profile(); writeUTF(path); writeInt(1); writeByte(1); writeUTF("") }
            assertThrows(IllegalArgumentException::class.java) { store.mergeBackup(archive, temp.newFolder()) }
            assertEquals(listOf(original), store.list())
        }
    }

    @Test fun excludedFilesDoNotTriggerPathLimitsOrEnterBackup() {
        val profile = resourceProfile()
        val home = store.resolve(profile, "")
        for (path in listOf("d/".repeat(9) + "private.key", longPath(513) + ".db",
            "cache.db", ".hidden.yaml", "dir:name/file.pem", "yaml")) resource(home, path)
        val file = temp.newFile()
        store.writeBackup(file, listOf(profile), null, true)
        assertFalse(file.readBytes().decodeToString().contains("payload"))
        resource(home, "empty.yaml").writeText("")
        assertThrows(IllegalArgumentException::class.java) { store.writeBackup(file, listOf(profile), null, true) }
    }

    @Test fun appearanceOnlyDoesNotSelectAProfile() {
        val file = temp.newFile()
        val style = BackupAppearance(0, false, true)
        store.writeBackup(file, emptyList(), style, false)
        assertEquals(BackupResult(0, style), store.mergeBackup(file, temp.newFolder()))
        assertTrue(store.list().isEmpty())
    }

    @Test fun extraRulesSurviveAsLocalMetadataWithoutCompositeSources() {
        val target = store
        target.stage("mode: rule".byteInputStream(), true) {
            target.install(it, "Source", url = "https://sources.invalid/synthetic")
        }
        val originalId = target.list().single().id
        target.stage("name: stale-node".byteInputStream(), true) {
            target.install(it, "Snapshot", composite = ComposeProfilePlan(sources = listOf(originalId)).encode().toString())
        }
        val remote = target.list().single { it.id == originalId }
        target.stage("name: fresh-node".byteInputStream(), true) {
            target.refresh(remote, it, target.source(remote), null, remote.name, 0)
        }
        val rules = listOf("DOMAIN,one.invalid,DIRECT", "IP-CIDR,192.0.2.0/24,REJECT,no-resolve")
        target.setExtraRules(target.list().single { it.active }, rules)
        val source = target.list().single { it.active }
        val file = temp.newFile()
        target.writeBackup(file, listOf(source), null, true) { args, commit ->
            assertEquals(originalId, args.getJSONArray("sources").getString(0))
            assertThrows(ProfileBusy::class.java) { target.select(source) }
            val latest = target.list().single { it.id == originalId }
            val generated = temp.newFile().apply { writeText(target.read(latest, CONFIG)) }
            commit(generated)
            assertTrue(generated.delete())
        }
        assertFalse(file.readBytes().decodeToString().contains("stale-node"))
        assertEquals("name: stale-node", target.read(source, CONFIG))
        assertFalse(file.readBytes().decodeToString().contains("sources.invalid"))
        assertFalse(file.readBytes().decodeToString().contains(originalId))
        target.mergeBackup(file, temp.newFolder())
        val restored = target.list().single { !it.active && it.id != originalId }
        assertEquals(rules, target.extraRules(restored))
        assertEquals("name: fresh-node", target.read(restored, CONFIG))
        assertNull(target.composite(restored))
        assertNull(restored.host)
        assertEquals(source, target.list().single { it.active })
    }

    @Test fun compositeExportFailsClosedWithoutAValidGeneratedSnapshot() {
        val target = store
        target.stage("mode: rule".byteInputStream(), true) { target.install(it, "Source") }
        val plan = ComposeProfilePlan(sources = listOf(target.list().single().id))
        target.stage("name: stale-node".byteInputStream(), true) {
            target.install(it, "Plan", composite = plan.encode().toString())
        }
        val before = target.list()
        val selected = before.filter { it.active }
        val file = temp.newFile()
        val strict = ProfileStore(temp.root, validate = { _, _ -> error("Invalid YAML") }) { "Legacy" }
        assertThrows(IllegalStateException::class.java) { target.writeBackup(file, selected, null, false) }
        assertThrows(IllegalStateException::class.java) {
            target.writeBackup(file, selected, null, false) { _, _ -> }
        }
        assertThrows(IllegalStateException::class.java) {
            strict.writeBackup(file, selected, null, false) { _, commit ->
                commit(temp.newFile().apply { writeText("proxies: [") })
            }
        }
        assertFalse(file.readBytes().decodeToString().contains("stale-node"))
        assertEquals(before, target.list())
        assertEquals("name: stale-node", target.read(selected.single(), CONFIG))
        val source = before.single { !it.active }
        check(target.resolve(source, "").renameTo(File(temp.root, ".lost")))
        assertThrows(IllegalArgumentException::class.java) {
            target.writeBackup(file, selected, null, false) { _, _ -> fail("Missing source") }
        }
        assertFalse(file.readBytes().decodeToString().contains("stale-node"))
    }

    @Test fun v1StillReadsWithoutExtraRules() {
        val target = store
        val old = raw { profile(); writeUTF("") }
        target.mergeBackup(old, temp.newFolder())
        val restored = target.list().single()
        assertTrue(target.extraRules(restored).isEmpty())
        assertEquals("mode: rule", target.read(restored, CONFIG))
        assertFalse(restored.active)
    }

    @Test fun full64KiBRuleFieldIsNotLimitedByModifiedUtf() {
        val target = store
        target.stage("mode: rule".byteInputStream(), true) { target.install(it, "Boundary") }
        val rules = List(256) { i ->
            val prefix = "DOMAIN-KEYWORD,$i"
            prefix.padEnd(if (i == 0) 249 else 248, 'a') + ",DIRECT"
        }
        assertEquals(65536, rules.joinToString("\n").encodeToByteArray().size)
        target.setExtraRules(target.list().single(), rules)
        val file = temp.newFile()
        target.writeBackup(file, target.list(), null, false)
        target.mergeBackup(file, temp.newFolder())
        assertEquals(rules, target.extraRules(target.list().single { !it.active }))
    }

    private fun withRules(bytes: ByteArray, size: Int = bytes.size) = temp.newFile().also { file ->
        DataOutputStream(file.outputStream()).use { out ->
            out.writeInt(0x4b425002)
            out.writeInt(-1)
            out.writeInt(1)
            out.writeUTF("Example")
            out.writeInt(size)
            out.write(bytes)
            out.writeUTF(CONFIG)
            val yaml = "mode: rule".encodeToByteArray()
            out.writeInt(yaml.size)
            out.write(yaml)
            out.writeUTF("")
        }
    }

    @Test fun rejectMalformedRuleMetadataBeforePublishing() {
        val target = store
        val bad = listOf(
            "SCRIPT,anything,DIRECT", "RULE-SET,https://invalid.example/rules,REJECT",
            "DOMAIN,one.invalid,DIRECT\nurl=https://invalid.example/",
            "DOMAIN,one.invalid,DIRECT\n".repeat(257),
        ).map { withRules(it.encodeToByteArray()) } + listOf(
            withRules(byteArrayOf(-1)), withRules(byteArrayOf(), -1), withRules(byteArrayOf(), 65537),
        )
        for (file in bad) {
            assertThrows(Exception::class.java) { target.mergeBackup(file, temp.newFolder()) }
            assertTrue(target.list().isEmpty())
        }
        val normalized = withRules("  DOMAIN, one.invalid, DIRECT  \n".encodeToByteArray())
        target.mergeBackup(normalized, temp.newFolder())
        assertEquals(listOf("DOMAIN,one.invalid,DIRECT"), target.extraRules(target.list().single()))
    }

    private fun raw(count: Int = 1, write: DataOutputStream.() -> Unit) = temp.newFile().also {
        DataOutputStream(it.outputStream()).use { out ->
            out.writeInt(-1)
            out.writeInt(count)
            write(out)
        }
    }

    private fun DataOutputStream.profile(text: String = "mode: rule") {
        writeUTF("Example")
        writeUTF(CONFIG)
        val bytes = text.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    @Test fun rejectsTraversalDuplicatesTruncationAndUnboundedRecords() {
        val malformed = listOf("../outside.txt", "/outside.txt", "a\\b.txt", "a/../x.yml", ".hidden.txt",
            "cache.db", CONFIG, "rules/key.pem").map { path ->
            raw { profile(); writeUTF(path); writeInt(1); writeByte(1); writeUTF("") }
        } + listOf(
            raw(129) {},
            raw { profile(); writeUTF("extra.yaml"); writeInt(Int.MAX_VALUE) },
            raw { profile(); writeUTF("extra.yaml"); writeInt(3); writeByte(1) },
            raw { profile(); writeUTF(""); writeByte(1) },
            raw { profile(); repeat(512) { writeUTF("$it.txt"); writeInt(1); writeByte(1) }; writeUTF("") },
        )
        val target = store
        for (file in malformed) {
            assertThrows(Exception::class.java) { target.mergeBackup(file, temp.newFolder()) }
            assertTrue(target.list().isEmpty())
        }
        val huge = temp.newFile()
        RandomAccessFile(huge, "rw").use { it.setLength(BACKUP_LIMIT + 1L) }
        assertThrows(IllegalArgumentException::class.java) { target.mergeBackup(huge, temp.newFolder()) }
    }

    @Test fun entireBatchValidatedBeforePublishing() {
        val target = ProfileStore(temp.root, validate = { file, context ->
            assertFalse(context.subscription)
            require(file.readText() == "mode: rule")
        }) { "Legacy" }
        val file = raw(2) { profile(); writeUTF(""); profile("mode: bad"); writeUTF("") }
        assertThrows(IllegalArgumentException::class.java) { target.mergeBackup(file, temp.newFolder()) }
        assertTrue(target.list().isEmpty())
    }

    @Test fun restoreConfirmsOnceAfterValidationAndBeforePublishingAnything() {
        var validated = 0
        val target = ProfileStore(temp.root, validate = { file, _ ->
            require(file.readText() == "mode: rule")
            validated++
        }) { "Legacy" }
        val file = raw(2) { repeat(2) { profile(); writeUTF("") } }
        val malformed = raw { profile("mode: bad"); writeUTF("") }
        var permits = 0
        assertThrows(IllegalArgumentException::class.java) {
            target.mergeBackup(malformed, temp.newFolder(), beforePublish = { permits++ })
        }
        assertEquals(0, permits)
        assertThrows(CancellationException::class.java) {
            target.mergeBackup(file, temp.newFolder(), beforePublish = {
                assertEquals(2, validated)
                assertTrue(target.list().isEmpty())
                permits++
                throw CancellationException()
            })
        }
        assertEquals(1, permits)
        assertTrue(target.list().isEmpty())
        target.mergeBackup(file, temp.newFolder(), beforePublish = { permits++ })
        assertEquals(2, permits)
        assertEquals(2, target.list().size)
    }

    @Test fun interruptedBatchRollsBackOnlyNewProfilesAndRetryCommitsAll() {
        val target = store
        target.stage("mode: global".byteInputStream(), true) { target.install(it, "Existing") }
        val before = target.list()
        val root = File(temp.root, "profiles")
        val names = root.list()!!.toSet()
        val file = raw(2) { repeat(2) { profile(); writeUTF("") } }
        assertThrows(IllegalStateException::class.java) {
            target.mergeBackup(file, temp.newFolder()) {
                if (File(root, ".transaction/ready").exists() &&
                    root.listFiles()!!.any { it.isDirectory && it.name !in names && !it.name.startsWith('.') })
                    error("Interrupted after first profile")
            }
        }
        assertEquals(names, root.list()!!.toSet())
        assertEquals(before, target.list())
        assertEquals(2, target.mergeBackup(file, temp.newFolder()).count)
        assertEquals(3, target.list().size)
        assertEquals(before.single(), target.list().single { it.active })
    }

    @Test fun cancellationAfterLastPublicationRollsBackSingleAndMultipleProfiles() {
        val target = store
        target.stage("mode: global".byteInputStream(), true) { target.install(it, "Existing") }
        val before = target.list()
        val root = File(temp.root, "profiles")
        val names = root.list()!!.toSet()
        for (count in listOf(1, 3)) {
            val file = raw(count) { repeat(count) { profile(); writeUTF("") } }
            assertThrows(CancellationException::class.java) {
                target.mergeBackup(file, temp.newFolder()) {
                    if (File(root, ".transaction/ready").exists() &&
                        root.listFiles()!!.count { it.name !in names && File(it, CONFIG).isFile } == count)
                        throw CancellationException()
                }
            }
            assertEquals(names, root.list()!!.toSet())
            assertEquals(before, target.list())
        }
    }

    @Test fun mergeRejectsProfileHomesAsWorkDirectoriesBeforeExtraction() {
        val target = store
        val legacy = temp.newFolder("mihomo")
        File(legacy, CONFIG).writeText("mode: global")
        val file = raw { profile(); writeUTF("") }
        for (work in listOf(legacy, File(temp.root, "profiles"))) {
            assertThrows(IllegalArgumentException::class.java) { target.mergeBackup(file, work) }
            assertFalse(File(work, "profile-0").exists())
        }
        assertEquals("mode: global", target.read(target.list().single(), CONFIG))
    }

    @Test fun encryptedRoundTripAndTampering() {
        val source = temp.newFile().apply { writeText("mode: rule") }
        val encrypted = temp.newFile()
        val decoded = temp.newFile()
        val key = UUID.randomUUID().toString().toCharArray()
        protectBackup(source, encrypted, key, true)
        protectBackup(encrypted, decoded, key, false)
        assertArrayEquals(source.readBytes(), decoded.readBytes())
        encrypted.appendBytes(byteArrayOf(1))
        assertThrows(GeneralSecurityException::class.java) { protectBackup(encrypted, decoded, key, false) }
    }

    @Test fun davRequiresAnExplicitHttpsFileWithoutEmbeddedCredentials() {
        assertEquals("example.invalid", backupUrl("https://example.invalid:8443/a.kakushi").host)
        for (url in listOf("http://example.invalid/a.kakushi", "https://user@example.invalid/a.kakushi",
            "https://example.invalid/a.kakushi?q", "https://example.invalid/a.kakushi#part",
            "https://example.invalid/../a.kakushi", "https://example.invalid/%2e%2e/a.kakushi",
            "https://example.invalid:99999/a.kakushi", "https://example.invalid/")) {
            assertThrows(Exception::class.java) { backupUrl(url) }
        }
    }
}
