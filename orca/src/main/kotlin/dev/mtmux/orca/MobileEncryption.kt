package dev.mtmux.orca

import com.iwebpp.crypto.TweetNaclFast
import kotlinx.serialization.json.*
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)
internal fun String.keyBytes(): ByteArray = Base64.getDecoder().decode(this).also {
    require(it.size == 32 && it.base64() == this)
}

private const val suite = "aes-256-gcm"
private val kinds = JsonArray(listOf(JsonPrimitive("text"), JsonPrimitive("binary")))
private val context = buildJsonObject {
    put("protocol", "orca-mobile-e2ee")
    put("initiator", "mobile")
    put("responder", "desktop")
    put("transport", "direct")
}

internal fun deriveSessionKeys(boxKey: ByteArray, nonce: ByteArray, remoteNonce: ByteArray, hash: ByteArray): ByteArray {
    require(listOf(boxKey, nonce, remoteNonce, hash).all { it.size == 32 })
    val salt = MessageDigest.getInstance("SHA-256").digest(
        "orca-mobile-e2ee/v2/salt\u0000".toByteArray() + nonce + remoteNonce
    )
    val info = "orca-mobile-e2ee/v2/session\u0000".toByteArray() + hash
    val hkdf = HKDFBytesGenerator(SHA256Digest())
    hkdf.init(HKDFParameters(boxKey, salt, info))
    return ByteArray(96).also { hkdf.generateBytes(it, 0, it.size) }
}

// Orca v1.4.309 mobile-e2ee-v2-contract: hash the ordered, length-prefixed fields.
internal class MobileHandshake(private val serverKey: String) {
    private val random = SecureRandom()
    private val secret = X25519PrivateKeyParameters(random)
    private val publicKey = secret.generatePublicKey().encoded
    private val nonce = ByteArray(32).also(random::nextBytes)
    private val peer = serverKey.keyBytes()
    private var used = false

    val hello = buildJsonObject {
        put("type", "e2ee_hello")
        put("v", 2)
        put("clientPublicKeyB64", publicKey.base64())
        put("clientNonceB64", nonce.base64())
        put("context", context)
        putJsonObject("capabilities") {
            putJsonArray("framing") { add(2) }
            put("payloadKinds", kinds)
            putJsonArray("ciphers") { add(suite) }
        }
    }

    fun finish(reply: JsonObject): MobileEncryption {
        check(!used)
        used = true
        val remoteNonce = requireNotNull(
            (reply["desktopNonceB64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ) { "Unexpected Orca E2EE negotiation" }.keyBytes()
        require(reply == buildJsonObject {
            put("type", "e2ee_ready")
            put("v", 2)
            put("desktopPublicKeyB64", serverKey)
            put("clientNonceB64", nonce.base64())
            put("desktopNonceB64", remoteNonce.base64())
            put("context", context)
            putJsonObject("selection") {
                put("framing", 2)
                put("payloadKinds", kinds)
                put("cipher", suite)
            }
        }) { "Unexpected Orca E2EE negotiation" }

        val hash = transcript(remoteNonce)
        val shared = ByteArray(32)
        val boxKey = ByteArray(32)
        try {
            secret.generateSecret(X25519PublicKeyParameters(peer, 0), shared, 0)
            // NaCl box.before applies HSalsa20 to the X25519 agreement.
            check(TweetNaclFast.crypto_core_hsalsa20(
                boxKey, ByteArray(16), shared, "expand 32-byte k".toByteArray()
            ) == 0)
            val material = deriveSessionKeys(boxKey, nonce, remoteNonce, hash)
            return MobileEncryption(hash, material).also { material.fill(0) }
        } finally {
            shared.fill(0)
            boxKey.fill(0)
        }
    }

    private fun transcript(remoteNonce: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        fun number(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
        fun sized(bytes: ByteArray) = number(bytes.size) + bytes
        fun strings(vararg items: String) = items.fold(number(items.size)) { acc, item ->
            acc + sized(item.toByteArray())
        }
        fun field(name: String, value: ByteArray) {
            digest.update(sized(name.toByteArray()))
            digest.update(sized(value))
        }
        fun metadata(prefix: String) {
            context.forEach { (key, value) ->
                field("$prefix.context.$key", value.jsonPrimitive.content.toByteArray())
            }
            field("$prefix.context.relay-host-id", byteArrayOf())
        }
        val m = "mobile-to-desktop"
        val d = "desktop-to-mobile"
        field("domain", "orca-mobile-e2ee/v2/transcript".toByteArray())
        field("$m.type", "e2ee_hello".toByteArray())
        field("$m.version", number(2))
        field("$m.client-public-key", publicKey)
        field("$m.client-nonce", nonce)
        field("$m.capabilities.framing", number(1) + number(2))
        field("$m.capabilities.payload-kinds", strings("text", "binary"))
        field("$m.capabilities.ciphers", strings(suite))
        metadata(m)
        field("$d.type", "e2ee_ready".toByteArray())
        field("$d.version", number(2))
        field("$d.desktop-public-key", peer)
        field("$d.client-nonce-echo", nonce)
        field("$d.desktop-nonce", remoteNonce)
        field("$d.selection.framing", number(2))
        field("$d.selection.payload-kinds", strings("text", "binary"))
        field("$d.selection.cipher", suite.toByteArray())
        metadata(d)
        return digest.digest()
    }
}

internal class MobileEncryption(val transcript: ByteArray, material: ByteArray) {
    private val outbound = SecretKeySpec(material, 0, 32, "AES")
    private val inbound = SecretKeySpec(material, 32, 32, "AES")
    private val session = material.copyOfRange(64, 96)
    private var sent = 0L
    private var received = 0L

    private fun cipher(encrypt: Boolean, binary: Boolean, counter: Long): Pair<Cipher, ByteArray> {
        check(counter >= 0)
        val direction = if (encrypt) 0 else 1
        val kind = if (binary) 1 else 0
        val iv = ByteBuffer.allocate(12).put(session, 0, 2).put(2)
            .put((direction * 2 + kind).toByte()).putLong(counter).array()
        val aad = ByteBuffer.allocate(42).put(session).put(direction.toByte())
            .put(kind.toByte()).putLong(counter).array()
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            if (encrypt) outbound else inbound, GCMParameterSpec(128, iv))
        aes.updateAAD(aad)
        return aes to iv
    }

    fun seal(bytes: ByteArray, binary: Boolean = false): ByteArray {
        require(bytes.size <= if (binary) 1048576 - 28 else 768 * 1024 - 128)
        val (aes, iv) = cipher(true, binary, sent++)
        val encrypted = aes.doFinal(bytes)
        return iv + encrypted.copyOfRange(bytes.size, encrypted.size) + encrypted.copyOf(bytes.size)
    }

    fun open(frame: ByteArray, binary: Boolean = false): ByteArray {
        require(frame.size in 28..(if (binary) 8 else 4) * 1024 * 1024 + 28)
        val (aes, iv) = cipher(false, binary, received)
        require(frame.copyOf(12).contentEquals(iv)) { "Unexpected Orca frame sequence" }
        val plaintext = aes.doFinal(frame.copyOfRange(28, frame.size) + frame.copyOfRange(12, 28))
        received++
        return plaintext
    }
}
