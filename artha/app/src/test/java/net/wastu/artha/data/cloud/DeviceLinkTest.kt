package net.wastu.artha.data.cloud

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.ECPrivateKeySpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceLinkTest {
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    @Test
    fun aScannedCodeLinksOnlyTheDeviceThatShowedIt() {
        val offer = LinkOffer.create("artha-sync.you.workers.dev:8787", "Pixel 9 & co+")
        val scanned = ScannedCode.parse(offer.code)
        assertEquals(listOf("artha-sync.you.workers.dev:8787", offer.id, "Pixel 9 & co+"), listOf(scanned.host, scanned.id, scanned.name))

        val answer = scanned.answer(secret)
        val linked = offer.open(answer.reply)
        assertEquals(secret, linked.secret)
        assertEquals(answer.tokenHash, tokenHash(linked.token))
        assertFalse(secret in answer.reply || linked.token in answer.reply)
        // Someone who photographed the code has its public key and id, but not the private key.
        val onlooker = LinkOffer(offer.id, offer.host, "", LinkOffer.create("x.dev", "").let { keysOf(it) })
        assertThrows(SyncException::class.java) { onlooker.open(answer.reply) }
    }

    /** Made by core/artha-core (Rust), which the web app uses: both sides must agree byte for byte. */
    @Test
    fun opensAnAnswerSealedByTheRustCore() {
        val code = "artha://link?h=artha-sync.you.workers.dev&i=Y255hI-apbC7xtHc5_L9CA&k=BMfzINNvs95_I2Xq16m3JLGCIs8msEs3qKvgeiuIOSlJ5J_yPDQo25u2MJDnC8zmBJPHsqxCLGA2wiFAQNo7hno&n=Chrome%20on%20Mac%20%2B%20%F0%9F%98%80"
        val reply = """{"k":"BCs_uBlQuHMbFvx0iCZZIFEOiDlRKAE3QfGB2QJ8U90pr3chyXVBeWw2C-I_mXM6r17FcVGghwUX-BcRClwrXUg","data":"pbK/zNnm8wANGic0v//KV1XWuxV05kTc+L4OVKcpCgZvKlORhNa2VeB0DO0hD+56xzYLFd5WReA4GsDGrS/2HSdPmVfzFQWO2aKfoO+er9QKPgILw3j4kzoAtDHAuiWjiabsa6qzWbQkodoR9RwdhWXUtjB/z1wRp2tLkCaKqCuRyCU3gdQvixCE"}"""
        val scanned = ScannedCode.parse(code)
        assertEquals("Chrome on Mac + 😀", scanned.name)

        val private = KeyFactory.getInstance("EC").generatePrivate(
            ECPrivateKeySpec(BigInteger("030e19242f3a45505b66717c87929da8b3bec9d4dfeaf5000b16212c37424d58", 16), P256),
        )
        val public = publicKey(code.substringAfter("&k=").substringBefore('&'))
        val offer = LinkOffer(scanned.id, scanned.host, scanned.name, KeyPair(public, private))
        assertEquals(code, offer.code)
        assertEquals(Linked(secret, "QU5baHWCj5yptsPQ3er3BBEeKzhFUl9seYaToK26x9Q"), offer.open(reply))
        assertEquals("d30c4c64d2dfc58e4d70627076cdf1e711d2242dce3d9c7c3850169cc8bf4702", tokenHash(offer.open(reply).token))
    }

    @Test
    fun otherCodesAndTamperedAnswersAreRefused() {
        for (code in listOf("https://example.com", "artha://link?h=a.dev&i=short&k=AAAA&n=x", "artha://link?h=&i=AAAAAAAAAAAAAAAAAAAAAA&k=AAAA")) {
            assertThrows(code, SyncException::class.java) { ScannedCode.parse(code) }
        }
        // Padding and signed hex escapes are not what a device shows.
        val valid = LinkOffer.create("a.dev", "Phone 😀").code
        for (code in listOf(valid.replace(Regex("&i=[^&]+"), "&i=AAAAAAAAAAAAAAAAAAAA=="), valid.replace("&n=", "&n=%+A"), valid.replace("&n=", "&n=%-1"))) {
            assertThrows(code, SyncException::class.java) { ScannedCode.parse(code) }
        }
        assertEquals("Phone 😀", ScannedCode.parse(valid.replace("%F0%9F%98%80", "😀")).name)
        // A point that is not on the curve.
        val offCurve = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(4) + ByteArray(64) { 1 })
        assertEquals(null, publicKey(offCurve))

        val offer = LinkOffer.create("a.dev", "Phone")
        val reply = JSONObject(ScannedCode.parse(offer.code).answer(secret).reply)
        val data = java.util.Base64.getDecoder().decode(reply.getString("data")).also { it[20] = (it[20].toInt() xor 1).toByte() }
        reply.put("data", java.util.Base64.getEncoder().encodeToString(data))
        assertThrows(SyncException::class.java) { offer.open(reply.toString()) }
        assertEquals(60, LinkOffer.create("a.dev", "😀".repeat(40)).name.length)
    }

    private fun keysOf(offer: LinkOffer): KeyPair = offer.javaClass.getDeclaredField("keys").run {
        isAccessible = true
        get(offer) as KeyPair
    }
}
