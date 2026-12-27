package net.wastu.artha.data.cloud

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import net.wastu.artha.core.model.toLowerHex
import org.json.JSONObject

/*
 * Linking a device by QR code. The new device shows a code holding a one-time public key; a phone that
 * already syncs scans it and sends back the sync key plus a token of the new device's own, sealed to that
 * key and relayed by the Worker. Must agree byte for byte with core/artha-core/src/link.rs.
 */

/** What a linked device keeps: the shared sync key and its own token for the Worker. */
data class Linked(val secret: String, val token: String)

/** The new device's side: the QR code it shows, and the key that opens the answer. */
class LinkOffer internal constructor(val id: String, val host: String, name: String, private val keys: KeyPair) {
    val name = cleanName(name)

    /** The text in the QR code. */
    val code: String get() = "${PREFIX}h=${escape(host)}&i=$id&k=${encode(point(keys.public as ECPublicKey))}&n=${escape(name)}"

    fun open(reply: String): Linked = try {
        val json = JSONObject(reply)
        val theirs = publicKey(json.getString("k")) ?: throw SyncException(UNREADABLE)
        val sealed = Base64.getDecoder().decode(json.getString("data"))
        require(sealed.size > IV_BYTES)
        val plain = cipher(Cipher.DECRYPT_MODE, keys.private, theirs, id, sealed.copyOfRange(0, IV_BYTES))
            .doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        val body = JSONObject(plain.toString(Charsets.UTF_8))
        val secret = body.getString("secret").also { SyncKey(it) }
        val token = body.getString("token").also { require(isToken(it)) }
        Linked(secret, token)
    } catch (e: SyncException) {
        throw e
    } catch (e: Exception) {
        throw SyncException(UNREADABLE, e)
    }

    companion object {
        fun create(host: String, name: String) = LinkOffer(
            encode(ByteArray(16).also(random::nextBytes)), host, name,
            keyPair(),
        )
    }
}

/** What the linking phone sends the Worker: the sealed [reply] and the new token's hash. */
class LinkAnswer(val reply: String, val tokenHash: String)

/** A code read by the phone that does the linking. */
class ScannedCode private constructor(val host: String, val id: String, val name: String, private val key: ECPublicKey) {
    fun answer(secret: String): LinkAnswer {
        SyncKey(secret)
        val mine = keyPair()
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val token = newDeviceToken()
        val plain = JSONObject().put("secret", secret).put("token", token).toString()
        val sealed = cipher(Cipher.ENCRYPT_MODE, mine.private, key, id, iv).doFinal(plain.toByteArray(Charsets.UTF_8))
        val reply = JSONObject()
            .put("k", encode(point(mine.public as ECPublicKey)))
            .put("data", Base64.getEncoder().encodeToString(iv + sealed))
        return LinkAnswer(reply.toString(), tokenHash(token))
    }

    companion object {
        fun parse(code: String): ScannedCode {
            val query = code.trim().takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX) ?: throw SyncException(NOT_A_CODE)
            val fields = query.split('&').associate { pair ->
                pair.substringBefore('=') to (unescape(pair.substringAfter('=', "")) ?: throw SyncException(NOT_A_CODE))
            }
            val id = fields["i"]?.takeIf { isBase64Url(it, 22) }
            val host = fields["h"]?.takeIf { it.isNotEmpty() }
            val key = fields["k"]?.let(::publicKey)
            if (id == null || host == null || key == null) throw SyncException(NOT_A_CODE)
            return ScannedCode(host, id, cleanName(fields["n"].orEmpty()), key)
        }
    }
}

/** A device's own token for the Worker: random, so logging one device out does not touch the others. */
fun newDeviceToken(): String = encode(ByteArray(32).also(random::nextBytes))

/** How the Worker stores a token: SHA-256 in hex. */
fun tokenHash(token: String): String = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)).toLowerHex()

fun isToken(token: String) = isBase64Url(token, 43)

/** Unpadded URL-safe Base64 of exactly [length] characters, which is all the Worker accepts. */
private fun isBase64Url(text: String, length: Int) =
    text.length == length && text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

private const val PREFIX = "artha://link?"
private const val NAME_CHARS = 60
private const val NOT_A_CODE = "This isn't an Artha code. On the other device open your sync Worker's address and scan the code it shows"
private const val UNREADABLE = "The answer from your phone cannot be read. Try again"
private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()

internal val P256: ECParameterSpec by lazy { (keyPair().public as ECPublicKey).params }

/** Uncompressed SEC1: 0x04, then x and y as 32 bytes each. */
private fun point(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

private fun fixed(n: BigInteger): ByteArray = n.toByteArray().takeLast(32).toByteArray().let { ByteArray(32 - it.size) + it }

internal fun publicKey(text: String): ECPublicKey? = runCatching {
    val bytes = Base64.getUrlDecoder().decode(text)
    require(bytes.size == 65 && bytes[0] == 4.toByte())
    val x = BigInteger(1, bytes.copyOfRange(1, 33))
    val y = BigInteger(1, bytes.copyOfRange(33, 65))
    // The scanned key must be a point on P-256, not one an attacker picked to leak the shared secret.
    val p = (P256.curve.field as ECFieldFp).p
    require(x < p && y < p && y.multiply(y).mod(p) == (x.pow(3) + P256.curve.a * x + P256.curve.b).mod(p))
    KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), P256)) as ECPublicKey
}.getOrNull()

/** Both sides reach the same key from their own private key and the other's public key. */
private fun cipher(mode: Int, mine: PrivateKey, theirs: ECPublicKey, id: String, iv: ByteArray): Cipher {
    val shared = KeyAgreement.getInstance("ECDH").run {
        init(mine)
        doPhase(theirs, true)
        generateSecret()
    }
    val key = hmac(shared, "artha-link/v1:$id")
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(id.toByteArray(Charsets.UTF_8))
    }
}

/** At most [NAME_CHARS] UTF-16 units, the way the Worker counts, without splitting a character. */
internal fun cleanName(name: String): String {
    val text = name.filterNot { it.isISOControl() }.trim()
    var end = minOf(text.length, NAME_CHARS)
    if (end < text.length && Character.isLowSurrogate(text[end])) end--
    return text.substring(0, end).trim().ifEmpty { "New device" }
}

/** Percent-encodes all but unreserved characters, so `+` and spaces read the same everywhere. */
private fun escape(text: String): String = buildString {
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (byte >= 0 && (c.isLetterOrDigit() || c in "-._~")) append(c) else append("%%%02X".format(byte.toInt() and 0xff))
    }
}

/** Percent-decodes UTF-8 [text]; null unless every escape is two hex digits and the result is valid UTF-8. */
private fun unescape(text: String): String? {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < bytes.size) {
        if (bytes[i] != '%'.code.toByte()) {
            out.write(bytes[i].toInt())
            i++
            continue
        }
        val hex = String(bytes, i + 1, minOf(2, bytes.size - i - 1), Charsets.US_ASCII)
        if (hex.length != 2 || !hex.all { it in "0123456789abcdefABCDEF" }) return null
        out.write(hex.toInt(16))
        i += 3
    }
    return runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString() }.getOrNull()
}
