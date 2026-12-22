package app.yoshisumi.kakushi

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteTransportTest {
    private val pin = ByteArray(32) { it.toByte() }.hexText()

    private fun temp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("management-").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun oldPairsRemainLimitedUnlessLocallyApprovedAgain() = temp { dir ->
        val file = dir.resolve("devices.json")
        val records = DeviceRecords(file)
        val old = JSONObject().put("pin", pin).put("name", "Phone").put("direction", "in")
        file.writeText(JSONArray().put(old).toString())
        val legacy = records.read().single()
        assertFalse(legacy.fullAccess)
        assertFalse(canManage(legacy, legacy))
        val trusted = DevicePeer(pin, "Phone", null, true)
        records.write(listOf(trusted))
        val reloaded = records.read().single()
        assertTrue(canManage(reloaded, reloaded))
        assertFalse(canManage(legacy, reloaded))
        assertFalse(canManage(trusted, reloaded))
        assertFalse(canManage(reloaded, null))
        assertFalse(canManage(null, null))
        for (wrong in listOf("true", 1, JSONObject.NULL)) {
            file.writeText(JSONArray().put(old.put("fullAccess", wrong)).toString())
            assertTrue(runCatching { records.read() }.isFailure)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DevicePeer(pin, "Phone", PairAddress.local("192.168.1.7", 8080), true)
        }
    }

    @Test fun legacyStatusDoesNotExposeManagement() {
        val old = JSONObject().put("phase", "idle").put("view", pin).put("busy", false)
            .put("canStart", false).put("down", 0).put("up", 0)
        assertFalse(DeviceControlStatus(old).management)
        assertFalse(DeviceControlStatus(old.put("management", "true")).management)
        assertTrue(DeviceControlStatus(old.put("management", true)).management)
    }

    @Test fun initiallyMissingRecordCannotBeRegrantedByALateReceipt() = temp { dir ->
        val ledger = DeviceLedger(dir.resolve("peers"))
        val peer = DevicePeer(pin, "Phone", null, true)
        val first = ledger.beforePairing(peer.id)
        val later = ledger.beforePairing(peer.id)
        ledger.grant(later, peer)
        ledger.change(peer.id, null, peer)
        assertThrows(IllegalStateException::class.java) { ledger.grant(first, peer) }
        assertTrue(ledger.current.value.isEmpty())
        assertTrue(DeviceRecords(dir.resolve("peers")).read().isEmpty())
        ledger.grant(ledger.beforePairing(peer.id), peer)
        assertSame(peer, ledger.current.value.single())
    }

    @Test fun replacingAGrantEndsOldOperationsWithoutCancellingTheOppositeDirection() = temp { dir ->
        val operations = DeviceOperations()
        val ledger = DeviceLedger(dir.resolve("peers"), replaced = operations::replaced)
        val first = DevicePeer(pin, "Phone", null, true)
        val reverse = DevicePeer(pin, "TV", PairAddress.local("192.168.1.2", PAIR_PORT))
        ledger.grant(ledger.beforePairing(first.id), first)
        ledger.change(reverse.id, reverse, null)
        runBlocking {
            fun watch(p: DevicePeer) = launch(start = CoroutineStart.UNDISPATCHED) {
                operations.run(p, { ledger.current.value.any { it === p } }) { awaitCancellation() }
            }
            val opposite = watch(reverse)
            try {
                var current = first
                for (name in listOf("Renamed", "Paired again")) {
                    val job = watch(current)
                    try {
                        val replacement = DevicePeer(pin, name, null, true)
                        if (name == "Renamed") ledger.change(current.id, replacement, current)
                        else ledger.grant(ledger.beforePairing(current.id), replacement)
                        assertTrue(job.isCancelled)
                        assertTrue(opposite.isActive)
                        current = replacement
                    } finally {
                        job.cancel()
                    }
                }
            } finally {
                opposite.cancel()
            }
        }
    }

    @Test fun unconfirmedRouteIsNeverPublishedOrUsedInPlaceOfAnExistingRoute() = temp { dir ->
        val file = dir.resolve("peers")
        val ledger = DeviceLedger(file)
        val address = PairAddress.local("192.168.10.11", 42570)
        val original = DevicePeer(pin, "Old", PairAddress.local("192.168.10.12", 42570))
        ledger.change(original.id, original, null)
        for (receipt in listOf(-1, 0, 1)) {
            val target = PairTarget.issue(address, pin)
            val ack = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeBoolean(true)
                    writeUTF("New")
                    if (receipt != -1) writeByte(receipt)
                }
            }
            val channel = DeviceChannel(ack.toByteArray().inputStream(), ByteArrayOutputStream(), pin)
            val before = ledger.beforePairing(original.id)
            val error = runCatching {
                runBlocking {
                    withRemoteWork(dir) { work ->
                        lateinit var publish: () -> Unit
                        channel.requestPairing(target, "Controller") {
                            publish = ledger.prepare(before, it, work)
                            assertSame(original, ledger.current.value.single())
                            assertEquals("Old", DeviceRecords(file).read().single().name)
                        }
                        // Changing the opposite direction does not lose either update.
                        val inbound = DevicePeer(pin, "Other", null, true)
                        ledger.grant(ledger.beforePairing(inbound.id), inbound)
                        publish()
                    }
                }
            }.exceptionOrNull()
            when (receipt) {
                -1 -> assertTrue(error is PairReceiptMissing)
                0 -> assertTrue(error is IllegalStateException)
                else -> assertNull(error)
            }
            val saved = DeviceRecords(file).read()
            if (receipt == 1) assertEquals(setOf("New", "Other"), saved.map { it.name }.toSet())
            else assertEquals("Old", saved.single().name)
            assertTrue(dir.listFiles()!!.none { it.isDirectory })
        }
    }

    @Test fun closeWhileRevokingCancelsOnlyAffectedJobsAndFinishesTheDiskCommit() = runBlocking {
        val operations = DeviceOperations()
        val inbound = DevicePeer(pin, "Controller", null, true)
        val outbound = DevicePeer(pin, "Other", PairAddress.local("192.168.10.12", 42570))
        val until = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        var removed = false
        val affected = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.run(inbound, { true }) { awaitCancellation() }
        }
        val other = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.run(outbound, { true }) { awaitCancellation() }
        }
        val removal = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.revoke(inbound) {
                started.complete(Unit)
                check(until.await(10, TimeUnit.SECONDS))
                removed = true
            }
        }
        try {
            withTimeout(5000) { started.await() }
            removal.cancel()
            assertTrue(affected.isCancelled)
            assertTrue(other.isActive)
            val denied = runCatching { operations.run(inbound, { true }) { fail("revocation in progress") } }
            assertEquals("denied", (denied.exceptionOrNull() as DeviceControlFailure).code)
        } finally {
            until.countDown()
            other.cancel()
            removal.join()
        }
        assertTrue(removed)
    }

    @Test fun onlyExplicitlyBoundedAttachmentsAreAllowed() {
        for (limit in listOf(EDIT_LIMIT, YAML_LIMIT, BACKUP_LIMIT, REMOTE_GEO_LIMIT)) {
            assertEquals(limit, remoteSize(limit.toLong(), limit))
            for (size in listOf(-1L, 0, limit + 1L, Long.MAX_VALUE))
                assertThrows(DeviceControlFailure::class.java) { remoteSize(size, limit) }
        }
        assertEquals(0, remoteSize(0, 0))
        assertThrows(DeviceControlFailure::class.java) { remoteSize(1, 0) }
        assertThrows(DeviceControlFailure::class.java) { remoteSize(256L * 1024 * 1024 + 1, Int.MAX_VALUE) }
    }

    private fun frame(json: JSONObject, body: ByteArray = byteArrayOf()) = ByteArrayOutputStream().apply {
        DataOutputStream(this).deviceFrame(json, MANAGEMENT_FRAME)
        write(body)
    }.toByteArray()

    @Test fun largerManagementFramesDoNotWeakenTheOriginalProtocol() {
        val data = JSONObject().put("body", "x".repeat(DEVICE_FRAME + 1))
        val wire = frame(data)
        assertThrows(IllegalArgumentException::class.java) { DataInputStream(wire.inputStream()).deviceFrame() }
        assertEquals(data.toString(), DataInputStream(wire.inputStream()).deviceFrame(MANAGEMENT_FRAME).toString())
        assertThrows(IllegalArgumentException::class.java) { frame(JSONObject().put("body", "x".repeat(MANAGEMENT_FRAME))) }
    }

    @Test fun rejectUnknownFieldsPathsAndTypesBeforeAuthorizingUpload() = temp { dir ->
        fun request(op: String, size: Any = 0) = JSONObject().put("op", op).put("bytes", size).put("args", JSONObject())
        for (header in listOf(request("shell.run"), request("tools.logs", 8), request("profiles.add", 5),
            request("profiles.list", "0"), request("profiles.list").put("path", "/"),
            request("settings.install", 1), request("profiles.restore", BACKUP_LIMIT + 1))) {
            val response = ByteArrayOutputStream()
            runBlocking {
                DeviceChannel(frame(header).inputStream(), response, pin).serveRemote(dir, { true },
                    { fail("Unexpected ready") }) { _, _, _, _, _ -> throw AssertionError() }
            }
            assertEquals("invalid", DataInputStream(response.toByteArray().inputStream()).deviceFrame().getString("error"))
        }
        assertTrue(dir.listFiles()!!.none { it.isDirectory })
    }

    @Test fun noPayloadSentUntilPeerAcceptsAndNoStalePeerResumption() = temp { dir ->
        val upload = dir.resolve("input").apply { writeBytes(ByteArray(92130)) }
        for (reply in listOf(JSONObject().put("error", "denied"), JSONObject().put("ready", "true"),
            JSONObject().put("ready", true).put("unknown", 4))) {
            val sink = ByteArrayOutputStream()
            val channel = DeviceChannel(frame(reply).inputStream(), sink, pin)
            assertThrows(DeviceControlFailure::class.java) {
                runBlocking { channel.requestRemote("profiles.add", JSONObject(), upload, null) { true } }
            }
            DataInputStream(sink.toByteArray().inputStream()).use {
                assertEquals(MANAGE_DEVICE, it.readInt())
                assertEquals(upload.length(), it.deviceFrame().getLong("bytes"))
                assertEquals(-1, it.read())
            }
        }
        val sent = ByteArrayOutputStream()
        val channel = DeviceChannel(frame(JSONObject().put("ready", true)).inputStream(), sent, pin)
        var checks = 0
        assertThrows(DeviceControlFailure::class.java) {
            runBlocking { channel.requestRemote("profiles.add", JSONObject(), upload, null) { ++checks <= 3 } }
        }
        assertTrue(sent.size() in 32768..34000)
    }

    @Test fun failedDownloadsNeverReplaceExistingFilesOrExposePartialOnes() = temp { dir ->
        val output = dir.resolve("file")
        val reply = JSONObject().put("data", JSONObject()).put("bytes", 200)
        fun download() = runBlocking {
            DeviceChannel(frame(reply, ByteArray(199)).inputStream(), ByteArrayOutputStream(), pin)
                .requestRemote("profiles.read", JSONObject(), null, output) { true }
        }
        assertThrows(EOFException::class.java) { download() }
        assertFalse(output.exists())
        output.writeText("existing")
        assertThrows(DeviceControlFailure::class.java) { download() }
        assertEquals("existing", output.readText())
    }

    @Test fun validatedImportsOnlyPublishAfterAnExplicitSameSocketReceipt() = temp { dir ->
        val body = ByteArray(50000) { it.toByte() }
        for (op in listOf("profiles.restore", "settings.install")) {
            val args = if (op == "profiles.restore") JSONObject().put("view", pin)
            else JSONObject().put("section", "GEO").put("key", "Country.mmdb").put("version", pin).put("confirm", true)
            val header = JSONObject().put("op", op).put("args", args).put("bytes", body.size)
            for (ack in listOf(null, 0, 2, 1)) {
                val wire = frame(header, body) + if (ack == null) byteArrayOf() else byteArrayOf(ack.toByte())
                val out = ByteArrayOutputStream()
                var committed = false
                runBlocking {
                    DeviceChannel(wire.inputStream(), out, pin).serveRemote(dir, { true }, {}) { _, _, input, _, commit ->
                        assertArrayEquals(body, input!!.readBytes())
                        commit()
                        committed = true
                        JSONObject()
                    }
                }
                val response = DataInputStream(out.toByteArray().inputStream())
                assertEquals(true, response.deviceFrame().get("ready"))
                assertEquals(true, response.deviceFrame().get("validated"))
                assertEquals(ack == 1, committed)
                assertEquals(committed, response.deviceFrame().has("data"))
                assertEquals(-1, response.read())
                assertTrue(dir.listFiles()!!.none { it.isDirectory })
            }
        }
    }

    @Test fun rejectedValidationOrLostReceiptNeverReplaysAnImport() = temp { dir ->
        val upload = dir.resolve("input").apply { writeBytes(byteArrayOf(7)) }
        val ready = frame(JSONObject().put("ready", true))
        fun attempt(validation: JSONObject, expected: String, ack: Boolean) {
            val sent = ByteArrayOutputStream()
            val channel = DeviceChannel((ready + frame(validation)).inputStream(), sent, pin)
            val error = assertThrows(DeviceControlFailure::class.java) {
                runBlocking { channel.requestRemote("profiles.restore", JSONObject().put("view", pin), upload, null) { true } }
            }
            assertEquals(expected, error.code)
            val request = DataInputStream(sent.toByteArray().inputStream())
            assertEquals(MANAGE_DEVICE, request.readInt())
            assertEquals("profiles.restore", request.deviceFrame().getString("op"))
            assertEquals(7, request.readUnsignedByte())
            if (ack) assertEquals(1, request.readUnsignedByte())
            assertEquals(-1, request.read())
        }
        attempt(JSONObject().put("error", "stale"), "stale", false)
        attempt(JSONObject().put("validated", "true"), "invalid", false)
        attempt(JSONObject().put("validated", true).put("other", 7), "invalid", false)
        attempt(JSONObject().put("validated", true), "unconfirmed", true)
        assertEquals(R.string.remote_unconfirmed, remoteError(DeviceControlFailure("unconfirmed")))
    }

    @Test fun ambiguousReceiptsAfterCommitAreNotReportedAsRejections() = temp { dir ->
        val input = dir.resolve("input").apply { writeBytes(byteArrayOf(42)) }
        val prefix = frame(JSONObject().put("ready", true)) + frame(JSONObject().put("validated", true))
        fun response(data: JSONObject) = JSONObject().put("bytes", 0).put("data", data)
        for (op in listOf("profiles.restore", "settings.install")) {
            fun attempt(reply: JSONObject, expected: String?) {
                val sent = ByteArrayOutputStream()
                val channel = DeviceChannel((prefix + frame(reply)).inputStream(), sent, pin)
                val result = runCatching { runBlocking { channel.requestRemote(op, JSONObject(), input, null) { true } } }
                if (expected == null) assertEquals(reply.getJSONObject("data").toString(), result.getOrThrow().toString())
                else assertEquals(expected, (result.exceptionOrNull() as DeviceControlFailure).code)
                DataInputStream(sent.toByteArray().inputStream()).use {
                    assertEquals(MANAGE_DEVICE, it.readInt())
                    assertEquals(op, it.deviceFrame().getString("op"))
                    assertEquals(42, it.readUnsignedByte())
                    assertEquals(1, it.readUnsignedByte())
                    assertEquals(-1, it.read())
                }
            }
            for (reason in listOf("unknown", "timeout", JSONObject.NULL, 1))
                attempt(JSONObject().put("error", reason), "unconfirmed")
            attempt(JSONObject().put("error", "stale").put("extra", 0), "unconfirmed")
            attempt(JSONObject().put("error", "stale"), "stale")
            for (data in listOf(JSONObject(), JSONObject().put("count", 0), JSONObject().put("count", MAX_PROFILES + 1),
                JSONObject().put("count", "1"), JSONObject().put("restart", "false"),
                JSONObject().put("count", 1).put("restart", true))) attempt(response(data), "unconfirmed")
            val restore = op == "profiles.restore"
            attempt(response(JSONObject().put("count", 1)), if (restore) null else "unconfirmed")
            attempt(response(JSONObject().put("restart", false)), if (restore) "unconfirmed" else null)
        }
    }

    @Test fun commandDeadlineInterruptsBlockedCommitAndRejectsALateAcknowledgement() = temp { dir ->
        val header = JSONObject().put("op", "profiles.restore").put("bytes", 1)
            .put("args", JSONObject().put("view", pin))
        val released = CountDownLatch(1)
        val stream = object : java.io.ByteArrayInputStream(frame(header, byteArrayOf(7))) {
            override fun read(): Int {
                if (available() > 0) return super.read()
                // Simulate a late valid byte racing with the socket being closed.
                check(released.await(5, TimeUnit.SECONDS))
                return 1
            }
        }
        val out = ByteArrayOutputStream()
        var committed = false
        runBlocking {
            DeviceChannel(stream, out, pin).serveRemote(dir, { true }, {}, released::countDown, 350L) {
                _, _, _, _, commit ->
                commit()
                committed = true
                JSONObject().put("count", 1)
            }
        }
        assertEquals(0L, released.count)
        assertFalse(committed)
        val response = DataInputStream(out.toByteArray().inputStream())
        assertEquals(true, response.deviceFrame().get("ready"))
        assertEquals(true, response.deviceFrame().get("validated"))
        assertEquals("timeout", response.deviceFrame().getString("error"))
        assertEquals(-1, response.read())
        assertTrue(dir.listFiles()!!.none { it.isDirectory })
    }

    @Test fun truncationCancellationAndExceptionsReleasePrivateWork() = temp { dir ->
        val header = JSONObject().put("op", "profiles.add").put("bytes", 20)
            .put("args", JSONObject().put("name", "sample.yaml"))
        for (count in listOf(5, 20)) {
            val output = ByteArrayOutputStream()
            runBlocking {
                DeviceChannel(frame(header, ByteArray(count)).inputStream(), output, pin)
                    .serveRemote(dir, { true }, {}) { _, _, input, _, _ ->
                        assertEquals(20, count)
                        assertEquals(20L, input!!.length())
                        throw DeviceControlFailure("private exception text")
                    }
            }
            val result = DataInputStream(output.toByteArray().inputStream())
            assertTrue(result.deviceFrame().getBoolean("ready"))
            assertEquals("failed", result.deviceFrame().getString("error"))
            assertTrue(dir.listFiles()!!.none { it.isDirectory })
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                withRemoteWork(dir) { work ->
                    work.resolve("payload").writeBytes(ByteArray(128))
                    cleanupBackupWork(dir)
                    assertTrue(work.isDirectory)
                    throw CancellationException()
                }
            }
        }
        assertTrue(dir.listFiles()!!.none { it.isDirectory })
    }
}
