package one.meshcore.pathedit

import one.meshcore.model.toUppercaseHex

data class PathHop(val hashBytes: ByteArray, val publicKey: ByteArray? = null, val resolvedName: String? = null) {
    val hashHex: String get() = hashBytes.toUppercaseHex()

    val displayText: String get() = resolvedName?.let { "$it ($hashHex)" } ?: hashHex

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PathHop) return false
        return hashBytes.contentEquals(other.hashBytes) &&
            contentEqualsNullable(publicKey, other.publicKey) &&
            resolvedName == other.resolvedName
    }

    override fun hashCode(): Int {
        var result = hashBytes.contentHashCode()
        result = 31 * result + (publicKey?.contentHashCode() ?: 0)
        result = 31 * result + (resolvedName?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = "PathHop(hashHex=$hashHex, resolved=$resolvedName)"

    private fun contentEqualsNullable(a: ByteArray?, b: ByteArray?): Boolean =
        if (a == null || b == null) a === b else a.contentEquals(b)
}
