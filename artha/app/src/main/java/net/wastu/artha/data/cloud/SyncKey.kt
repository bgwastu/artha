package net.wastu.artha.data.cloud

import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The one random secret a person's devices share. The Worker only ever sees [token]; record names are
 * keyed hashes and record bodies are encrypted before they leave the phone.
 */
class SyncKey(val secret: String) {
    private val bytes = Base64.getUrlDecoder().decode(secret).also { require(it.size == KEY_BYTES) }
    val token: String = encode(derive("artha-sync/auth"))
    private val dataKey = SecretKeySpec(derive("artha-sync/data"), "AES")
    private val idKey = derive("artha-sync/id")

    fun recordId(localId: String): String = encode(hmac(idKey, localId))

    /** [recordId] and [ts] are authenticated, so the server cannot move a body or change its age. */
    fun seal(recordId: String, ts: Long, text: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        return Base64.getEncoder().encodeToString(iv + cipher(Cipher.ENCRYPT_MODE, iv, recordId, ts).doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    fun open(recordId: String, ts: Long, data: String): String {
        val sealed = Base64.getDecoder().decode(data)
        require(sealed.size > IV_BYTES)
        return cipher(Cipher.DECRYPT_MODE, sealed.copyOfRange(0, IV_BYTES), recordId, ts)
            .doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES).toString(Charsets.UTF_8)
    }

    private fun cipher(mode: Int, iv: ByteArray, recordId: String, ts: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, dataKey, GCMParameterSpec(128, iv))
        updateAAD("$recordId:$ts".toByteArray(Charsets.UTF_8))
    }

    private fun derive(purpose: String) = hmac(bytes, purpose)

    companion object {
        private const val KEY_BYTES = 32
        private const val IV_BYTES = 12
        private val random = SecureRandom()

        fun generate() = SyncKey(encode(ByteArray(KEY_BYTES).also(random::nextBytes)))

        private fun encode(value: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(value)

        private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(text.toByteArray(Charsets.UTF_8))
        }
    }
}

/** A Worker address, plus the sync key when it was copied from another device. */
data class SyncLink(val url: String, val secret: String?) {
    override fun toString() = if (secret == null) url else "$url#$secret"

    companion object {
        fun parse(input: String): SyncLink {
            val text = input.trim()
            val address = text.substringBefore('#').trimEnd('/').removeSuffix("/sync")
            val url = if ("://" in address) address else "https://$address"
            val uri = runCatching { URI(url) }.getOrNull()
            require(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank() && '.' in uri.host && uri.query == null) {
                "Enter your Worker's https address"
            }
            val secret = text.substringAfter('#', "").ifBlank { null }
            require(secret == null || runCatching { SyncKey(secret) }.isSuccess) { "This device link is incomplete. Copy it again" }
            return SyncLink(url, secret)
        }
    }
}
