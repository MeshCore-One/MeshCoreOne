package one.meshcore.crypto

import java.security.MessageDigest
import java.security.SecureRandom

private val secureRandom = SecureRandom()

fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also(secureRandom::nextBytes)

fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)
