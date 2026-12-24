package one.meshcore.urlsafety

// Only answers private/reserved or unrecognized (never public), so mis-parses defer to DNS.
// Strict inet_pton dotted-quad IPv4 (no octal/hex/leading zeros) and IPv6.
object IpAddressClassifier {
    private const val UNSPECIFIED_V4: Int = 0
    private const val CGNAT_V4: Int = 0x191
    private const val LOOPBACK_V4: Int = 127
    private const val PRIVATE_A_V4: Int = 10
    private const val PRIVATE_B_V4: Int = 0xAC1
    private const val IETF_PROTOCOL_V4: Int = 0xC00000
    private const val TEST_NET_1_V4: Int = 0xC00002
    private const val PRIVATE_C_V4: Int = 0xC0A8
    private const val LINK_LOCAL_V4: Int = 0xA9FE
    private const val BENCHMARKING_V4: Int = 0x6309
    private const val TEST_NET_2_V4: Int = 0xC63364
    private const val TEST_NET_3_V4: Int = 0xCB0071
    private const val MULTICAST_V4: Int = 0xE
    private const val RESERVED_V4: Int = 0xF

    private const val SHIFT_OCTET: Int = 8
    private const val SHIFT_SLASH8: Int = 24
    private const val SHIFT_SLASH10: Int = 22
    private const val SHIFT_SLASH12: Int = 20
    private const val SHIFT_SLASH15: Int = 17
    private const val SHIFT_SLASH16: Int = 16
    private const val SHIFT_SLASH24: Int = 8
    private const val SHIFT_SLASH4: Int = 28

    private const val BYTE_MASK: Int = 0xFF
    private const val V4_OCTETS: Int = 4
    private const val V6_BYTES: Int = 16
    private const val V6_GROUPS: Int = 8
    private const val MAX_OCTET: Int = 255
    private const val MAX_OCTET_DIGITS: Int = 3
    private const val HEXTET_MAX_DIGITS: Int = 4

    private const val V6_LINK_LOCAL_B0: Int = 0xFE
    private const val V6_LINK_LOCAL_B1_MASK: Int = 0xC0
    private const val V6_LINK_LOCAL_B1: Int = 0x80
    private const val V6_SITE_LOCAL_B1: Int = 0xC0
    private const val V6_UNIQUE_LOCAL_MASK: Int = 0xFE
    private const val V6_UNIQUE_LOCAL: Int = 0xFC
    private const val V6_MAPPED_MARKER: Int = 0xFF
    private const val V6_MAPPED_PREFIX: Int = 10
    private const val V6_MAPPED_V4_OFFSET: Int = 12
    private const val V6_MAPPED_HEXTETS: Int = 2
    private const val V6_NAT64_B1: Int = 0x64
    private const val V6_NAT64_B2: Int = 0xFF
    private const val V6_NAT64_B3: Int = 0x9B
    private const val V6_NAT64_PREFIX_BYTES: Int = 4
    private const val V6_NAT64_LOCAL_SLASH48_B5: Int = 0x01
    private const val V6_DISCARD_B0: Int = 0x01
    private const val V6_200X_B0: Int = 0x20
    private const val V6_2001_B1: Int = 0x01
    private const val V6_2002_B1: Int = 0x02
    private const val V6_DOC_B2: Int = 0x0D
    private const val V6_DOC_B3: Int = 0xB8
    private const val V6_MULTICAST_B0: Int = 0xFF

    fun isIpLiteral(address: String): Boolean {
        val normalized = if (address.length >= 2 && address.startsWith('[') && address.endsWith(']')) {
            return parseIpv6(address.substring(1, address.length - 1)) != null
        } else {
            address
        }
        return parseIpv4(normalized) != null || parseIpv6(normalized) != null
    }

    fun isPrivateOrReserved(address: String): Boolean {
        val normalized = if (address.length >= 2 && address.startsWith('[') && address.endsWith(']')) {
            return parseIpv6(address.substring(1, address.length - 1))?.let { isPrivateIpv6(it) } ?: false
        } else {
            address
        }
        return parseIpv4(normalized)?.let { isPrivateIpv4(it) }
            ?: parseIpv6(normalized)?.let { isPrivateIpv6(it) }
            ?: false
    }

    fun isPrivateOrReserved(bytes: ByteArray): Boolean = when (bytes.size) {
        V4_OCTETS -> isPrivateIpv4(bytes)
        V6_BYTES -> isPrivateIpv6(bytes)
        else -> true
    }

    private fun isPrivateIpv4(bytes: ByteArray): Boolean {
        var value = 0
        for (byte in bytes) value = (value shl SHIFT_OCTET) or (byte.toInt() and BYTE_MASK)
        return when {
            value ushr SHIFT_SLASH8 == UNSPECIFIED_V4 -> true
            value ushr SHIFT_SLASH10 == CGNAT_V4 -> true
            value ushr SHIFT_SLASH8 == LOOPBACK_V4 -> true
            value ushr SHIFT_SLASH8 == PRIVATE_A_V4 -> true
            value ushr SHIFT_SLASH12 == PRIVATE_B_V4 -> true
            value ushr SHIFT_SLASH24 == IETF_PROTOCOL_V4 -> true
            value ushr SHIFT_SLASH24 == TEST_NET_1_V4 -> true
            value ushr SHIFT_SLASH16 == PRIVATE_C_V4 -> true
            value ushr SHIFT_SLASH16 == LINK_LOCAL_V4 -> true
            value ushr SHIFT_SLASH15 == BENCHMARKING_V4 -> true
            value ushr SHIFT_SLASH24 == TEST_NET_2_V4 -> true
            value ushr SHIFT_SLASH24 == TEST_NET_3_V4 -> true
            value ushr SHIFT_SLASH4 == MULTICAST_V4 -> true
            value ushr SHIFT_SLASH4 == RESERVED_V4 -> true
            else -> false
        }
    }

    private fun isPrivateIpv6(bytes: ByteArray): Boolean =
        isV6SpecialOrScopedPrefix(bytes) || isV6TransitionOrDocPrefix(bytes) || isV6EmbeddedIpv4(bytes)

    private fun isV6SpecialOrScopedPrefix(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and BYTE_MASK
        val b1 = bytes[1].toInt() and BYTE_MASK
        val isZeroPrefix96 = (0 until V6_MAPPED_V4_OFFSET).all { bytes[it].toInt() == 0 }
        val isLinkOrSiteLocal = b0 == V6_LINK_LOCAL_B0 &&
            (b1 and V6_LINK_LOCAL_B1_MASK == V6_LINK_LOCAL_B1 || b1 and V6_LINK_LOCAL_B1_MASK == V6_SITE_LOCAL_B1)
        val isUniqueLocalOrMulticast = b0 and V6_UNIQUE_LOCAL_MASK == V6_UNIQUE_LOCAL || b0 == V6_MULTICAST_B0
        val isDiscardPrefix = b0 == V6_DISCARD_B0 && (1 until V6_GROUPS).all { bytes[it].toInt() == 0 }
        return isZeroPrefix96 || isLinkOrSiteLocal || isUniqueLocalOrMulticast || isDiscardPrefix
    }

    private fun isV6TransitionOrDocPrefix(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and BYTE_MASK
        val b1 = bytes[1].toInt() and BYTE_MASK
        val b2 = bytes[2].toInt() and BYTE_MASK
        val b3 = bytes[3].toInt() and BYTE_MASK
        val is2001Prefix = b0 == V6_200X_B0 && b1 == V6_2001_B1
        val isTeredo = is2001Prefix && b2 == 0 && b3 == 0
        val isDocumentation = is2001Prefix && b2 == V6_DOC_B2 && b3 == V6_DOC_B3
        return isTeredo || isDocumentation || isNat64Prefix(bytes)
    }

    private fun isNat64Prefix(bytes: ByteArray): Boolean {
        val matchesHeader = bytes[0].toInt() == 0 &&
            (bytes[1].toInt() and BYTE_MASK) == V6_NAT64_B1 &&
            (bytes[2].toInt() and BYTE_MASK) == V6_NAT64_B2 &&
            (bytes[3].toInt() and BYTE_MASK) == V6_NAT64_B3
        if (!matchesHeader) return false
        val isWellKnownSlash96 = (V6_NAT64_PREFIX_BYTES until V6_MAPPED_V4_OFFSET).all { bytes[it].toInt() == 0 }
        val isLocalUseSlash48 = bytes[V6_NAT64_PREFIX_BYTES].toInt() == 0 &&
            (bytes[V6_NAT64_PREFIX_BYTES + 1].toInt() and BYTE_MASK) == V6_NAT64_LOCAL_SLASH48_B5
        return isWellKnownSlash96 || isLocalUseSlash48
    }

    private fun isV6EmbeddedIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and BYTE_MASK
        val b1 = bytes[1].toInt() and BYTE_MASK
        val isPrivate6to4 =
            b0 == V6_200X_B0 &&
                b1 == V6_2002_B1 &&
                isPrivateIpv4(bytes.copyOfRange(2, 2 + V4_OCTETS))
        val isMappedPrefix = (0 until V6_MAPPED_PREFIX).all { bytes[it].toInt() == 0 } &&
            (bytes[V6_MAPPED_PREFIX].toInt() and BYTE_MASK) == V6_MAPPED_MARKER &&
            (bytes[V6_MAPPED_PREFIX + 1].toInt() and BYTE_MASK) == V6_MAPPED_MARKER
        val isPrivateMapped = isMappedPrefix &&
            isPrivateIpv4(bytes.copyOfRange(V6_MAPPED_V4_OFFSET, V6_BYTES))
        return isPrivate6to4 || isPrivateMapped
    }

    private fun parseIpv4(address: String): ByteArray? {
        val parts = address.split('.')
        if (parts.size != V4_OCTETS) return null
        return packedIpv4(parts)
    }

    private fun packedIpv4(parts: List<String>): ByteArray? {
        val out = ByteArray(V4_OCTETS)
        for (i in 0 until V4_OCTETS) {
            out[i] = ipv4Octet(parts[i])?.toByte() ?: return null
        }
        return out
    }

    private fun ipv4Octet(part: String): Int? {
        if (part.isEmpty() || part.length > MAX_OCTET_DIGITS) return null
        if (part.length > 1 && part[0] == '0') return null
        val value = decimalOctet(part) ?: return null
        if (value > MAX_OCTET) return null
        return value
    }

    private fun decimalOctet(part: String): Int? {
        var value = 0
        for (char in part) {
            if (char !in '0'..'9') return null
            value = value * DECIMAL_RADIX + (char - '0')
        }
        return value
    }

    private fun parseIpv6(address: String): ByteArray? {
        if (address.isEmpty() || '%' in address) return null
        var text = address
        val lastColon = text.lastIndexOf(':')
        if (lastColon >= 0 && '.' in text.substring(lastColon + 1)) {
            val embedded = parseIpv4(text.substring(lastColon + 1)) ?: return null
            val hextets = IntArray(V6_MAPPED_HEXTETS) { h ->
                ((embedded[h * 2].toInt() and BYTE_MASK) shl SHIFT_OCTET) or (embedded[h * 2 + 1].toInt() and BYTE_MASK)
            }
            text = text.substring(0, lastColon + 1) +
                hextets[0].toString(HEX_RADIX) + ":" + hextets[1].toString(HEX_RADIX)
        }
        return parseHextets(text)
    }

    private fun parseHextets(text: String): ByteArray? = Hextets.parse(text)

    private object Hextets {
        fun parse(text: String): ByteArray? {
            val groups = groups(text) ?: return null
            return bytes(groups)
        }

        private fun groups(text: String): IntArray? {
            val sides = sides(text) ?: return null
            return fill(sides)
        }

        private fun sides(text: String): Sides? {
            val split = splitAtDoubleColon(text) ?: return null
            val left = groupsOf(split.left) ?: return null
            val right = groupsOf(split.right) ?: return null
            return Sides(left, right, split.compressed)
        }

        private fun splitAtDoubleColon(text: String): Split? {
            val at = text.indexOf(DOUBLE_COLON)
            if (at >= 0 && text.indexOf(DOUBLE_COLON, at + 1) >= 0) return null
            return if (at < 0) {
                Split(text, "", compressed = false)
            } else {
                Split(
                    left = text.substring(0, at),
                    right = text.substring(at + DOUBLE_COLON.length),
                    compressed = true,
                )
            }
        }

        private fun groupsOf(text: String): List<String>? {
            if (text.isEmpty()) return emptyList()
            val groups = text.split(':')
            if (groups.any { it.isEmpty() }) return null
            return groups
        }

        private fun fill(sides: Sides): IntArray? {
            if (sides.compressed) return fillCompressed(sides, sides.left.size + sides.right.size)
            if (sides.left.size + sides.right.size != V6_GROUPS) return null
            return writeGroups(sides.left)
        }

        private fun fillCompressed(sides: Sides, total: Int): IntArray? {
            if (total > V6_GROUPS - 1) return null
            val groups = IntArray(V6_GROUPS)
            val rightStart = V6_GROUPS - sides.right.size
            if (!writeInto(groups, sides.left, start = 0) || !writeInto(groups, sides.right, rightStart)) {
                return null
            }
            return groups
        }

        private fun writeGroups(parts: List<String>): IntArray? {
            val groups = IntArray(V6_GROUPS)
            if (!writeInto(groups, parts, start = 0)) return null
            return groups
        }

        private fun writeInto(groups: IntArray, parts: List<String>, start: Int): Boolean {
            for ((offset, part) in parts.withIndex()) {
                groups[start + offset] = parseHextet(part) ?: return false
            }
            return true
        }

        private fun bytes(groups: IntArray): ByteArray {
            val out = ByteArray(V6_BYTES)
            for (i in 0 until V6_GROUPS) {
                out[i * 2] = (groups[i] ushr SHIFT_OCTET).toByte()
                out[i * 2 + 1] = (groups[i] and BYTE_MASK).toByte()
            }
            return out
        }

        private class Split(val left: String, val right: String, val compressed: Boolean)

        private class Sides(val left: List<String>, val right: List<String>, val compressed: Boolean)

        private const val DOUBLE_COLON = "::"
    }

    private fun parseHextet(group: String): Int? {
        if (group.length !in 1..HEXTET_MAX_DIGITS) return null
        var value = 0
        for (char in group) {
            val digit = when (char) {
                in '0'..'9' -> char - '0'
                in 'a'..'f' -> char - 'a' + DECIMAL_RADIX
                in 'A'..'F' -> char - 'A' + DECIMAL_RADIX
                else -> return null
            }
            value = value * HEX_RADIX + digit
        }
        return value
    }

    private const val HEX_RADIX: Int = 16
    private const val DECIMAL_RADIX: Int = 10
}
