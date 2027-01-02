package app.yoshisumi.kakushi

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DualKernelTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun choicesMigrateOnceAndNeverLeakAnUnsupportedPickBack() {
        val profile = temp.newFolder("old")
        fun choices(kernel: Kernel) = CoreSelections(temp.root, profile, kernel = kernel).apply {
            open { JSONObject().put("Pick", "initial") }
        }
        choices(Kernel.CONCORD).select("Pick", "existing")
        val other = choices(Kernel.KAKUSU)
        assertEquals("existing", other.current().getString("Pick"))
        other.select("Pick", "naive")
        assertEquals("existing", choices(Kernel.CONCORD).current().getString("Pick"))
        choices(Kernel.CONCORD).reset()
        assertEquals("naive", choices(Kernel.KAKUSU).current().getString("Pick"))
        choices(Kernel.KAKUSU).reset()
        assertEquals(0, choices(Kernel.KAKUSU).current().length())
    }

    @Test fun kernelAffectsLaunchStampEvenInLocalMode() {
        fun stamp(kernel: Kernel) = ConnectionSettings(NetworkSettings(routeSystemTraffic = false),
            CoreOptions(kernel = kernel), JSONObject(), null, false).stamp("profile", 37)
        assertNotEquals(stamp(Kernel.CONCORD), stamp(Kernel.KAKUSU))
    }

    @Test fun switchingOfflineValidatorsPreservesYamlAndChecksUdpReference() {
        assumeTrue(System.getenv("KAKUSHI_TEST_DUAL") == "1" && !System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val source = temp.newFolder("source")
        val file = File(source, CONFIG)
        val yaml = """
            proxies:
              - {name: web, type: naive, server: localhost, port: 443, udp: false, udp-proxy: dual}
              - {name: packets, type: socks5, server: localhost, port: 1080, udp: true}
            proxy-groups:
              - {name: dual, type: url-test, proxies: [packets], url: 'http://127.0.0.1:1/test'}
              - {name: pick, type: select, proxies: [web, packets]}
            rules: ['MATCH,pick']
        """.trimIndent()
        file.writeText(yaml)
        for (kernel in listOf(Kernel.KAKUSU, Kernel.CONCORD, Kernel.KAKUSU)) {
            validateProfile(file, ProfileValidation(false), kernel)
            val result = ProfileBridge.query("preview",
                JSONObject().put("kernel", kernel.id).put("directory", source.canonicalPath)).checkedCoreResult()
            assertEquals(if (kernel == Kernel.KAKUSU) 2 else 1, result.getInt("nodes"))
            assertEquals(yaml, file.readText())
        }
        file.writeText(yaml.replace("udp-proxy: dual", "udp-proxy: missing"))
        assertThrows(ProfileRejected::class.java) { validateProfile(file, ProfileValidation(false), Kernel.KAKUSU) }
        file.writeText(file.readText().replace("udp: false", "udp: true"))
        validateProfile(file, ProfileValidation(false), Kernel.KAKUSU)
    }

    @Test(timeout = 30_000) fun concurrentImportsKeepTheirOwnValidatorAndTheOriginalLinks() {
        assumeTrue(System.getenv("KAKUSHI_TEST_DUAL") == "1" && !System.getenv("KAKUSHI_HOST_JNI").isNullOrBlank())
        val file = temp.newFile(CONFIG)
        file.writeText("naive+https://localhost:443#A\nnaive+quic://localhost:443#B")
        val args = JSONObject().put("directory", file.canonicalPath).put("kernel", Kernel.CONCORD.id)
        assertEquals(2, ProfileBridge.query("links", args).checkedCoreResult().getInt("count"))
        val source = file.readText()
        for (kernel in Kernel.entries) {
            validateProfile(file, ProfileValidation(true), kernel)
            val summary = ProfileBridge.query("preview", JSONObject().put("directory", temp.root.canonicalPath)
                .put("kernel", kernel.id)).checkedCoreResult()
            assertEquals(if (kernel == Kernel.CONCORD) 0 else 2, summary.getInt("nodes"))
            assertEquals(source, file.readText())
        }
        // Only Kakusu will see the broken reference. Concord must still be
        // able to validate the other node without starting either JNI session.
        file.writeText("""
            proxies:
              - {name: broken, type: naive, server: localhost, port: 443, udp-proxy: absent}
              - {name: other, type: direct}
            rules: ['MATCH,other']
        """.trimIndent())
        runBlocking {
            Kernel.entries.map { kernel ->
                async(Dispatchers.IO) {
                    repeat(10) {
                        val result = ProfileBridge.query("validate", JSONObject().put("directory", file.canonicalPath)
                            .put("kernel", kernel.id))
                        assertEquals(kernel == Kernel.KAKUSU, result.has("error"))
                    }
                }
            }.awaitAll()
        }
    }
}
