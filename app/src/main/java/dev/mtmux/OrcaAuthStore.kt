package dev.mtmux

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.mtmux.orca.MobileDevice
import dev.mtmux.orca.OrcaInventory
import kotlinx.serialization.json.*
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// A shared, reentrant monitor orders authorization and cache changes across Activity/Compose instances.
internal object OrcaStorageLock

/** Encrypts Orca device keys using an independent Keystore key and Orca-specific AAD. */
internal interface OrcaSecretBox {
    fun encrypt(aad: ByteArray, plaintext: ByteArray): String
    fun decrypt(aad: ByteArray, encoded: String): ByteArray
}

internal class KeystoreOrcaSecretBox : OrcaSecretBox {
    private val alias = "mtmux.orca-auth.v1"

    private fun key(create: Boolean): SecretKey = synchronized(KeystoreOrcaSecretBox::class.java) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey) ?: run {
            if (!create) throw AppError(R.string.err_keystore_unavailable)
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                )
            }.generateKey()
        }
    }

    override fun encrypt(aad: ByteArray, plaintext: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(aad)
        return buildJsonObject {
            put("v", 1)
            put("iv", Base64.getEncoder().encodeToString(cipher.iv))
            put("data", Base64.getEncoder().encodeToString(cipher.doFinal(plaintext)))
        }.toString()
    }

    override fun decrypt(aad: ByteArray, encoded: String): ByteArray {
        val record = Json.parseToJsonElement(encoded).jsonObject
        if (record["v"]?.jsonPrimitive?.intOrNull != 1) throw AppError(R.string.err_credential_format)
        val iv = Base64.getDecoder().decode(record.getValue("iv").jsonPrimitive.content)
        require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(Base64.getDecoder().decode(record.getValue("data").jsonPrimitive.content))
    }
}

data class OrcaAuthRecord(
    val profileId: String,
    val publicKeyB64: String,
    val runtimeId: String,
    val deviceId: String,
    val revision: Int,
    val port: Int,
    val appVersion: String,
    val authGeneration: Long,
    val verifiedRouteRevision: String,
    val revoked: Boolean = false,
    val latchedV2: Boolean = true,
    val pairedAt: Long = System.currentTimeMillis()
)

internal fun orcaAuthAad(profileId: String, publicKeyB64: String, deviceId: String): ByteArray =
    buildJsonObject {
        put("v", 1)
        put("purpose", "orca-device-auth")
        put("profileId", profileId)
        put("publicKeyB64", publicKeyB64)
        put("deviceId", deviceId)
    }.toString().toByteArray(Charsets.UTF_8)

/**
 * Isolated encrypted store for Orca Mobile device authorizations.
 * Changing SSH auth method (password <-> key) or tmux path does not break decryption
 * because AAD binds only Orca identity + profileId.
 */
class OrcaAuthStore internal constructor(
    private val preferences: android.content.SharedPreferences,
    private val box: OrcaSecretBox
) {
    constructor(context: Context) : this(
        context.getSharedPreferences("orca-auth", Context.MODE_PRIVATE),
        KeystoreOrcaSecretBox()
    )

    private val lock = OrcaStorageLock

    fun generation(profileId: String): Long = synchronized(lock) {
        preferences.getLong("gen:$profileId", 0L)
    }

    fun record(profileId: String): OrcaAuthRecord? = synchronized(lock) {
        val raw = preferences.getString("meta:$profileId", null) ?: return null
        runCatching { decodeRecord(raw) }.getOrNull()
    }

    fun allRecords(): List<OrcaAuthRecord> = synchronized(lock) {
        preferences.all.entries
            .filter { it.key.startsWith("meta:") }
            .mapNotNull { (_, value) -> (value as? String)?.let { runCatching { decodeRecord(it) }.getOrNull() } }
    }

    /** Returns IDs of other profiles sharing the same Orca publicKeyB64 or runtimeId (cloned image conflict). */
    fun conflictingProfiles(profileId: String): Set<String> = synchronized(lock) {
        val current = record(profileId) ?: return emptySet()
        allRecords()
            .filter { other ->
                other.profileId != profileId && (
                    other.publicKeyB64 == current.publicKeyB64 ||
                    other.runtimeId == current.runtimeId
                )
            }
            .map { it.profileId }
            .toSet()
    }

    fun save(
        profileId: String,
        runtimeId: String,
        port: Int,
        appVersion: String,
        device: MobileDevice,
        routeRevision: String,
        now: Long = System.currentTimeMillis()
    ): OrcaAuthRecord = synchronized(lock) {
        val nextGen = preferences.getLong("gen:$profileId", 0L) + 1L
        val secretBytes = device.exportPrivateKey()
        val encrypted = try {
            box.encrypt(orcaAuthAad(profileId, device.server, device.id), secretBytes)
        } finally {
            secretBytes.fill(0)
        }
        val rec = OrcaAuthRecord(
            profileId = profileId,
            publicKeyB64 = device.server,
            runtimeId = runtimeId,
            deviceId = device.id,
            revision = device.revision,
            port = port,
            appVersion = appVersion,
            authGeneration = nextGen,
            verifiedRouteRevision = routeRevision,
            revoked = false,
            latchedV2 = true,
            pairedAt = now
        )
        check(
            preferences.edit()
                .putLong("gen:$profileId", nextGen)
                .putString("meta:$profileId", encodeRecord(rec))
                .putString("secret:$profileId", encrypted)
                .remove("launch:$profileId")
                .commit()
        ) { "orca auth commit failed" }
        rec
    }

    internal fun pendingLaunch(id: String): PendingLaunch? = synchronized(lock) {
        preferences.getString("launch:$id", null)?.let(PendingLaunch::decode)
    }

    internal fun updateLaunch(record: OrcaAuthRecord, expected: PendingLaunch?, next: PendingLaunch?) = synchronized(lock) {
        val id = record.profileId
        check(!record.revoked && record(id) == record && pendingLaunch(id) == expected)
        check(preferences.edit().putString("launch:$id", next?.encode()).commit())
    }

    fun loadDevice(profileId: String, expectedGeneration: Long? = null): MobileDevice? = synchronized(lock) {
        val rec = record(profileId) ?: return null
        if (rec.revoked || !rec.latchedV2 || (expectedGeneration != null && rec.authGeneration != expectedGeneration)) return null
        val encoded = preferences.getString("secret:$profileId", null) ?: return null
        val bytes = box.decrypt(orcaAuthAad(profileId, rec.publicKeyB64, rec.deviceId), encoded)
        try {
            MobileDevice.fromStored(rec.publicKeyB64, rec.deviceId, rec.revision, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** An authenticated restart changes process metadata only. An older refresh
     * must never overwrite a newer runtime, a changed route or a replacement key. */
    internal fun confirmRuntime(expected: OrcaAuthRecord, runtime: String, version: String): OrcaAuthRecord = synchronized(lock) {
        require(runtime.isNotBlank() && OrcaInventory.supportsVersion(version))
        val id = expected.profileId
        check(!expected.revoked && expected.latchedV2 && expected.verifiedRouteRevision.isNotBlank())
        val next = expected.copy(runtimeId = runtime, appVersion = version)
        val current = record(id)
        if (current == next) return next
        check(current == expected)
        check(preferences.edit().putString("meta:$id", encodeRecord(next)).commit())
        next
    }

    /** Bind only the exact key that just authenticated on the new SSH route. */
    fun confirmRoute(expected: OrcaAuthRecord, port: Int, revision: String,
                     runtime: String = expected.runtimeId, version: String = expected.appVersion): OrcaAuthRecord = synchronized(lock) {
        require(runtime.isNotBlank() && OrcaInventory.supportsVersion(version))
        require(port in 1..65535 && revision.isNotBlank())
        val id = expected.profileId
        check(!expected.revoked && record(id) == expected)
        val confirmed = expected.copy(port = port, verifiedRouteRevision = revision, runtimeId = runtime, appVersion = version,
            authGeneration = expected.authGeneration + 1)
        check(preferences.edit().putLong("gen:$id", confirmed.authGeneration)
            .putString("meta:$id", encodeRecord(confirmed)).remove("launch:$id").commit())
        confirmed
    }

    fun markRevoked(profileId: String, expectedGeneration: Long, cache: OrcaInventoryCache): Boolean =
        synchronized(lock) {
            val rec = record(profileId) ?: return false
            if (rec.authGeneration != expectedGeneration || rec.revoked) return false
            val next = expectedGeneration + 1
            check(preferences.edit()
                .putLong("gen:$profileId", next)
                .putString("meta:$profileId", encodeRecord(rec.copy(revoked = true, authGeneration = next)))
                .remove("secret:$profileId").remove("launch:$profileId").commit())
            cache.clear(profileId)
            true
        }

    /** Immediately invalidates local authGeneration, deletes encrypted key, and purges cache. */
    fun clearLocal(
        profileId: String,
        cache: OrcaInventoryCache? = null,
        expectedGeneration: Long? = null
    ): Long = synchronized(lock) {
        val current = generation(profileId)
        check(expectedGeneration == null || expectedGeneration == current)
        val nextGen = current + 1L
        check(
            preferences.edit()
                .putLong("gen:$profileId", nextGen)
                .remove("meta:$profileId")
                .remove("launch:$profileId")
                .remove("secret:$profileId")
                .commit()
        ) { "orca auth clear failed" }
        cache?.clear(profileId)
        nextGen
    }

    private fun encodeRecord(r: OrcaAuthRecord): String = buildJsonObject {
        put("profileId", r.profileId)
        put("publicKeyB64", r.publicKeyB64)
        put("runtimeId", r.runtimeId)
        put("deviceId", r.deviceId)
        put("revision", r.revision)
        put("port", r.port)
        put("appVersion", r.appVersion)
        put("authGeneration", r.authGeneration)
        put("verifiedRouteRevision", r.verifiedRouteRevision)
        put("revoked", r.revoked)
        put("latchedV2", r.latchedV2)
        put("pairedAt", r.pairedAt)
    }.toString()

    private fun decodeRecord(text: String): OrcaAuthRecord {
        val j = Json.parseToJsonElement(text).jsonObject
        return OrcaAuthRecord(
            profileId = j.getValue("profileId").jsonPrimitive.content,
            publicKeyB64 = j.getValue("publicKeyB64").jsonPrimitive.content,
            runtimeId = j.getValue("runtimeId").jsonPrimitive.content,
            deviceId = j.getValue("deviceId").jsonPrimitive.content,
            revision = j["revision"]?.jsonPrimitive?.intOrNull ?: 0,
            port = j.getValue("port").jsonPrimitive.int,
            appVersion = j["appVersion"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            authGeneration = j.getValue("authGeneration").jsonPrimitive.long,
            verifiedRouteRevision = j["verifiedRouteRevision"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            revoked = j["revoked"]?.jsonPrimitive?.booleanOrNull ?: false,
            latchedV2 = j["latchedV2"]?.jsonPrimitive?.booleanOrNull ?: true,
            pairedAt = j["pairedAt"]?.jsonPrimitive?.longOrNull ?: 0L
        )
    }
}
