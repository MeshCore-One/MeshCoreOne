package one.meshcore.urlsafety

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrlSafetyCheckerTest {
    private fun resolverOf(vararg addresses: String): HostResolver = HostResolver { addresses.toList() }

    private val failingResolver = HostResolver { null }
    private val unreachedResolver = HostResolver { error("resolver must not be called") }

    @Test
    fun allowsHttpsAndHttp() = runTest {
        assertTrue(UrlSafetyChecker.isSafe("https://example.com/page", resolverOf("93.184.216.34")))
        assertTrue(UrlSafetyChecker.isSafe("http://example.com/page", resolverOf("93.184.216.34")))
    }

    @Test
    fun rejectsNonHttpSchemes() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("ftp://example.com/file", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("file:///etc/passwd", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("javascript:alert(1)", unreachedResolver))
    }

    @Test
    fun rejectsUrlWithNoHost() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("https://", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("https:///path-only", unreachedResolver))
    }

    @Test
    fun allowsGiphyHostsWithoutResolving() = runTest {
        assertTrue(UrlSafetyChecker.isSafe("https://media.giphy.com/media/abc/giphy.gif", unreachedResolver))
        assertTrue(UrlSafetyChecker.isSafe("https://i.giphy.com/media/abc/giphy.gif", unreachedResolver))
    }

    @Test
    fun rejectsPrivateIpLiterals() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("http://192.168.1.1/admin", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://127.0.0.1:8080/api", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://169.254.169.254/latest/meta-data/", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://10.0.0.1:3000/api", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://[::1]:8080/api", unreachedResolver))
    }

    @Test
    fun allowsPublicIpLiteral() = runTest {
        assertTrue(UrlSafetyChecker.isSafe("https://8.8.8.8/", resolverOf("8.8.8.8")))
    }

    @Test
    fun allowsHostResolvingToPublicAddresses() = runTest {
        assertTrue(UrlSafetyChecker.isSafe("https://example.com/", resolverOf("93.184.216.34", "2606:2800::1")))
    }

    @Test
    fun rejectsHostResolvingToAnyPrivateAddress() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("https://rebind.example/", resolverOf("93.184.216.34", "127.0.0.1")))
        assertFalse(UrlSafetyChecker.isSafe("https://internal.example/", resolverOf("169.254.169.254")))
        assertFalse(UrlSafetyChecker.isSafe("https://scoped.example/", resolverOf("fe80::1%eth0")))
    }

    @Test
    fun failsClosedOnResolutionFailure() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("https://nxdomain.example/", failingResolver))
        assertFalse(UrlSafetyChecker.isSafe("https://empty.example/", resolverOf()))
    }

    @Test
    fun failsClosedOnResolutionTimeout() = runTest {
        val slowResolver = HostResolver {
            delay(UrlSafetyChecker.DNS_TIMEOUT_MS + 1_000)
            listOf("93.184.216.34")
        }
        assertFalse(UrlSafetyChecker.isSafe("https://slow.example/", slowResolver))
    }

    @Test
    fun revalidatesRedirectLocationPerHop() = runTest {
        val publicHop = "https://cdn.example.com/image.png"
        val privateHop = "http://169.254.169.254/latest/meta-data/"
        assertTrue(UrlSafetyChecker.isSafe(publicHop, resolverOf("93.184.216.34")))
        assertFalse(UrlSafetyChecker.isSafe(privateHop, unreachedResolver))
    }

    @Test
    fun stripsUserInfoBeforeHostCheck() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("http://public.example@127.0.0.1/", unreachedResolver))
    }

    @Test
    fun rejectsAdversarialAndMalformedUrls() = runTest {
        assertFalse(UrlSafetyChecker.isSafe("/image.png", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("//127.0.0.1/x", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://media.giphy.com\\@127.0.0.1/", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://127.0.0.1\\@media.giphy.com/", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://example%ZZ.com/", unreachedResolver))
        assertFalse(UrlSafetyChecker.isSafe("http://%FF%FE.com/", unreachedResolver))
        assertTrue(
            UrlSafetyChecker.isSafe(
                "https://%C3%BCber.example/",
                resolverOf("93.184.216.34"),
            ),
        )
        assertFalse(
            UrlSafetyChecker.isSafe(
                "https://%C3%BCber.example/",
                resolverOf("127.0.0.1"),
            ),
        )
    }

    @Test
    fun rejectsNormalizedMalwareHostsAndControlOrZoneCharacters() = runTest {
        val blocked = setOf("blocked-host.example")
        val check: suspend (String) -> Boolean = { it in blocked }
        val publicResolver = resolverOf("93.184.216.34")

        assertFalse(UrlSafetyChecker.isSafe("https://BLOCKED-HOST.EXAMPLE./payload", publicResolver, check))
        assertFalse(UrlSafetyChecker.isSafe("https://%62locked-host.example/payload", publicResolver, check))
        assertFalse(UrlSafetyChecker.isSafe("https://%2562locked-host.example/payload", publicResolver, check))
        assertFalse(UrlSafetyChecker.isSafe("https://blocked-host.example%00.safe.test/", publicResolver, check))
        assertFalse(UrlSafetyChecker.isSafe("https://.../path", publicResolver, check))
        assertFalse(UrlSafetyChecker.isSafe("https://[fe80::1%25en0]/", unreachedResolver, check))
        assertTrue(UrlSafetyChecker.isSafe("https://MEDIA.GIPHY.COM./media/abc/giphy.gif", unreachedResolver, check))
    }
}
