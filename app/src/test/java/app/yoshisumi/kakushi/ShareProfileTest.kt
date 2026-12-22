package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ShareProfileTest {
    private val host = "example.invalid"

    @Test fun roundTripUtf8WithEscapes() {
        val url = "https://$host/测试?a=%2B%26&b=2"
        val code = shareProfileCode(host) { url } as ShareProfileResult.Code
        val side = code.modules.width * 6
        val pixels = IntArray(side * side) {
            if (code.modules[it % side / 6, it / side / 6]) 0 else -1
        }
        assertEquals(url, decodeQr(side, side, pixels))
    }

    @Test fun localProfilesSkipSource() {
        assertSame(ShareProfileResult.Unavailable, shareProfileCode(null) {
            throw AssertionError("unexpected read")
        })
    }

    @Test fun rejectInvalidChangedOrMissingSource() {
        for (url in listOf("http://$host/", "https://other.invalid/", "https://user@$host/", "")) {
            assertSame(ShareProfileResult.Unavailable, shareProfileCode(host) { url })
        }
        assertSame(ShareProfileResult.Unavailable, shareProfileCode(host) { error("missing") })
    }

    @Test fun rejectOversizedTextAndUtf8Payloads() {
        for (path in listOf("x".repeat(3000), "界".repeat(1000))) {
            assertSame(ShareProfileResult.TooLong, shareProfileCode(host) { "https://$host/$path" })
        }
    }

    @Test(expected = CancellationException::class)
    fun propagateCancellation() {
        shareProfileCode(host) { throw CancellationException() }
    }
}
