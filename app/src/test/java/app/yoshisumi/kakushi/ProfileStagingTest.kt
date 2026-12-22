package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileStagingTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root

    private fun stage(id: String): List<File> {
        val preview = File(root, ".preview-$id").apply { check(mkdir()) }
        File(root, "profiles").mkdir()
        return listOf(File(root, ".composite-$id"), File(preview, "config.yaml"),
            File(root, "profiles/.incoming-$id.tmp")).onEach { it.writeText("test") } + preview
    }

    @Test fun nestedFailureAndConcurrentSweepRespectOuterOwner() {
        val outer = ProfileStaging.withOperation(root) { id ->
            val files = stage(id)
            lateinit var nested: List<File>
            val failure = assertThrows(IllegalStateException::class.java) {
                ProfileStaging.withOperation(root) { next ->
                    assertNotEquals(id, next)
                    nested = stage(next)
                    val sweep = FutureTask { ProfileStaging.cleanup(root) }
                    Thread(sweep).start()
                    sweep.get(5, TimeUnit.SECONDS)
                    assertTrue((files + nested).all { it.exists() })
                    error("cancel")
                }
            }
            assertEquals("cancel", failure.message)
            assertFalse(nested.any { it.exists() })
            assertTrue(files.all { it.exists() })
            files
        }
        assertFalse(outer.any { it.exists() })
    }

    @Test fun sweepOnlyRemovesKnownNamesAndTypes() {
        val abandoned = stage(UUID.randomUUID().toString())
        val legacy = File.createTempFile(".incoming-", null, File(root, "profiles"))
        val preview = temp.newFolder(".preview-${UUID.randomUUID()}")
        val config = File(preview, "config.yaml").apply { writeText("old") }
        val keep = listOf(temp.newFile(".composite-123"), temp.newFile(".incoming-123.tmp"),
            temp.newFolder(".composite-${UUID.randomUUID()}"), temp.newFile(".preview-${UUID.randomUUID()}"),
            File(preview, "other"), File(root, "profiles/.incoming-unknown.tmp"),
            File(root, "profiles/.incoming-${UUID.randomUUID()}.tmp.bak"))
        keep.filterNot { it.exists() }.forEach { it.writeText("keep") }
        repeat(2) { ProfileStaging.cleanup(root) }
        assertFalse((abandoned + legacy + config).any { it.exists() })
        assertTrue(keep.all { it.exists() })
    }

    @Test fun linksAndDanglingLockAreNeverUsed() {
        val outside = temp.newFolder("other")
        val target = File(outside, "config.yaml").apply { writeText("keep") }
        val incoming = File(outside, ".incoming-123.tmp").apply { writeText("keep") }
        val preview = temp.newFolder(".preview-${UUID.randomUUID()}")
        val links = listOf(
            File(root, "profiles") to outside, File(root, ".preview-${UUID.randomUUID()}") to outside,
            File(root, ".composite-${UUID.randomUUID()}") to target, File(preview, "config.yaml") to target,
        ).map { (file, dest) -> Files.createSymbolicLink(file.toPath(), dest.toPath()) }
        val missing = File(outside, "missing")
        val lock = Files.createSymbolicLink(File(root, ".profile-staging.lock").toPath(), missing.toPath())
        ProfileStaging.cleanup(root)
        assertFalse(missing.exists())
        Files.delete(lock)
        ProfileStaging.cleanup(root)
        assertTrue(links.all { Files.isSymbolicLink(it) })
        assertEquals("keep", target.readText())
        assertEquals("keep", incoming.readText())
    }

    @Test fun otherProcessCanSweepAndStageUntilKilled() {
        ProfileStaging.withOperation(root) { id ->
            val local = stage(id)
            // Releasing a nested lock must not drop the outer process lock.
            ProfileStaging.withOperation(root) { ProfileStaging.cleanup(root) }
            val classpath = listOf(StagingPeer::class.java, ProfileStaging::class.java, Unit::class.java)
                .joinToString(File.pathSeparator) { File(checkNotNull(it.protectionDomain).codeSource.location.toURI()).path }
            val peer = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-cp", classpath, StagingPeer::class.java.name, root.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val remote = try {
                val ready = FutureTask { peer.inputStream.bufferedReader().readLine() }
                Thread(ready).start()
                val file = File(root, checkNotNull(ready.get(10, TimeUnit.SECONDS)))
                ProfileStaging.cleanup(root)
                assertTrue(file.isFile)
                assertTrue(local.all { it.exists() })
                file
            } finally {
                peer.destroyForcibly()
                assertTrue(peer.waitFor(10, TimeUnit.SECONDS))
            }
            ProfileStaging.cleanup(root)
            assertFalse(remote.exists())
            assertTrue(local.all { it.exists() })
        }
    }
}

private object StagingPeer {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single())
        ProfileStaging.cleanup(root)
        ProfileStaging.withOperation(root) { id ->
            val file = File(root, ".composite-$id")
            file.writeText("active")
            println(file.name)
            System.`in`.read()
        }
    }
}
