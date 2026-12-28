package one.meshcore.urlsafety

import uniffi.mc1_codecs.IpLiteralClassification
import uniffi.mc1_ffi.classifyIpLiteral
import uniffi.mc1_ffi.isPrivateOrReservedIpBytes

object IpAddressClassifier {
    fun isIpLiteral(address: String): Boolean = classifyIpLiteral(address) != IpLiteralClassification.NOT_IP_LITERAL

    fun isPrivateOrReserved(address: String): Boolean =
        classifyIpLiteral(address) == IpLiteralClassification.PRIVATE_OR_RESERVED

    fun isPrivateOrReserved(bytes: ByteArray): Boolean = isPrivateOrReservedIpBytes(bytes)
}
