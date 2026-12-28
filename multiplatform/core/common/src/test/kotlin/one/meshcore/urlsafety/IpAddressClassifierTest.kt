package one.meshcore.urlsafety

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IpAddressClassifierTest {
    private fun assertPrivate(address: String) =
        assertTrue(IpAddressClassifier.isPrivateOrReserved(address), "$address should be private/reserved")

    private fun assertPublic(address: String) =
        assertFalse(IpAddressClassifier.isPrivateOrReserved(address), "$address should be public / not a literal")

    @Test
    fun detectsLoopbackV4() {
        assertPrivate("127.0.0.1")
        assertPrivate("127.255.255.255")
    }

    @Test
    fun detectsPrivateClassA() {
        assertPrivate("10.0.0.1")
        assertPrivate("10.255.255.255")
    }

    @Test
    fun detectsPrivateClassB() {
        assertPrivate("172.16.0.1")
        assertPrivate("172.31.255.255")
        assertPublic("172.32.0.1")
        assertPublic("172.15.255.255")
    }

    @Test
    fun detectsPrivateClassC() {
        assertPrivate("192.168.0.1")
        assertPrivate("192.168.255.255")
    }

    @Test
    fun detectsLinkLocalV4() {
        assertPrivate("169.254.1.1")
        assertPrivate("169.254.169.254")
    }

    @Test
    fun detectsUnspecifiedV4() {
        assertPrivate("0.0.0.0")
    }

    @Test
    fun detectsMulticastV4() {
        assertPrivate("224.0.0.1")
        assertPrivate("239.255.255.255")
    }

    @Test
    fun detectsReservedV4() {
        assertPrivate("240.0.0.1")
        assertPrivate("255.255.255.254")
        assertPrivate("255.255.255.255")
    }

    @Test
    fun allowsPublicV4() {
        assertPublic("8.8.8.8")
        assertPublic("1.1.1.1")
        assertPublic("93.184.216.34")
    }

    @Test
    fun detectsLoopbackV6() {
        assertPrivate("::1")
    }

    @Test
    fun detectsUnspecifiedV6() {
        assertPrivate("::")
    }

    @Test
    fun detectsLinkLocalV6() {
        assertPrivate("fe80::1")
        assertPrivate("fe80::abcd:ef01:2345:6789")
        assertPrivate("febf::1")
    }

    @Test
    fun detectsUniqueLocalV6() {
        assertPrivate("fc00::1")
        assertPrivate("fd00::1")
    }

    @Test
    fun detectsMappedV4() {
        assertPrivate("::ffff:127.0.0.1")
        assertPrivate("::ffff:192.168.1.1")
        assertPrivate("::ffff:10.0.0.1")
        assertPublic("::ffff:8.8.8.8")
    }

    @Test
    fun detectsMulticastV6() {
        assertPrivate("ff02::1")
        assertPrivate("ff05::2")
    }

    @Test
    fun allowsPublicV6() {
        assertPublic("2001:4860:4860::8888")
        assertPublic("2606:4700:4700::1111")
    }

    @Test
    fun nonIpStringsAreNotLiterals() {
        assertPublic("example.com")
        assertPublic("localhost")
        assertPublic("")
    }

    @Test
    fun detectsExpandedReservedRangesAndBracketedV6() {
        assertPrivate("192.0.0.1")
        assertPrivate("192.0.2.1")
        assertPrivate("198.18.0.1")
        assertPrivate("198.19.255.254")
        assertPublic("198.20.0.1")
        assertPrivate("198.51.100.42")
        assertPrivate("203.0.113.7")
        assertPrivate("[::1]")
        assertPrivate("[fe80::1]")
        assertPrivate("fec0::1")
        assertPrivate("64:ff9b::127.0.0.1")
        assertPrivate("64:ff9b:1::1")
        assertPrivate("100::1")
        assertPrivate("2001:db8::1")
        assertPrivate("2001::1")
        assertPrivate("2002:7f00:1::1")
        assertPrivate("::127.0.0.1")
        assertPublic("2002:0808:0808::1")
    }

    @Test
    fun obfuscatedFormsAreNotTreatedAsLiterals() {
        assertPublic("2130706433")
        assertPublic("0x7f000001")
        assertPublic("0177.0.0.1")
        assertPublic("127.1")
        assertPublic("127.0.0.1.5")
        assertPublic("256.0.0.1")
        assertPublic("192.168.1.-1")
        assertPrivate("fe80::1%eth0")
        assertPublic("1:2:3:4:5:6:7:8:9")
        assertPublic("gggg::1")
    }

    @Test
    fun detectsIpv4TranslatedIsatapAndUnwrapsNat64PublicAddress() {
        assertPrivate("::ffff:0:127.0.0.1")
        assertPrivate("::ffff:0:8.8.8.8")
        assertPublic("64:ff9b::93.184.216.34")
        assertPrivate("64:ff9b::127.0.0.1")
        assertPrivate("::5efe:127.0.0.1")
    }
}
