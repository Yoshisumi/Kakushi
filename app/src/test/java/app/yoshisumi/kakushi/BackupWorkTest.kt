package app.yoshisumi.kakushi

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupWorkTest {
    @get:Rule val temp = TemporaryFolder()
    private fun workName() = ".backup-${UUID.randomUUID()}"

    @Test fun startupCleansOnlyAbandonedScratchDirectoriesAndNeverFollowsLinks() {
        val legacy = temp.newFolder(workName())
        File(legacy, "data").writeText("synthetic")
        val abandoned = temp.newFolder(workName())
        File(abandoned, ".lease").createNewFile()
        val keep = temp.newFolder(".backup-not-a-uuid")
        val unrelated = temp.newFile(workName())
        val outside = temp.newFolder("profiles")
        val marker = File(outside, "marker").apply { writeText("keep") }
        val link = File(temp.root, workName())
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        Files.createSymbolicLink(File(abandoned, "profile-0").toPath(), outside.toPath())
        cleanupBackupWork(temp.root)
        assertFalse(legacy.exists())
        assertFalse(abandoned.exists())
        assertTrue(keep.exists())
        assertTrue(unrelated.isFile)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("keep", marker.readText())
    }

    @Test fun preparationAndFailureBothRemoveScratchFiles() {
        val abandoned = temp.newFolder(workName())
        lateinit var active: File
        assertThrows(IllegalStateException::class.java) {
            withBackupWork(temp.root) {
                active = it
                assertFalse(abandoned.exists())
                File(it, "data").writeText("synthetic")
                error("cancel")
            }
        }
        assertFalse(active.exists())
    }

    @Test fun concurrentStartupAndBackupLeaveActiveWorkAlone() {
        val entered = CountDownLatch(1)
        val done = CountDownLatch(1)
        val task = FutureTask<File> {
            withBackupWork(temp.root) { work ->
                val data = File(work, "data").apply { writeText("active") }
                entered.countDown()
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals("active", data.readText())
                work
            }
        }
        Thread(task).start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val second = withBackupWork(temp.root) { work ->
                cleanupBackupWork(temp.root)
                assertTrue(work.isDirectory)
                work
            }
            assertFalse(second.exists())
        } finally {
            done.countDown()
        }
        assertFalse(task.get(10, TimeUnit.SECONDS).exists())
    }
}
