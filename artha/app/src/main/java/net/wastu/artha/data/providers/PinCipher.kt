package net.wastu.artha.data.providers

import net.wastu.artha.data.KeystoreAesGcm

/** Seals a short secret before it is written to preferences. */
interface PinCipher {
    fun encrypt(plain: String): String
    /** The original text, or null when [token] cannot be opened (for example after the key was lost). */
    fun decrypt(token: String): String?
}

/**
 * AES-GCM with a key that lives in the Android Keystore and never leaves it, so the stored token is
 * useless to anyone who only has the preferences file, a backup, or a copy of the app's data.
 */
class KeystorePinCipher(alias: String = "artha_jago_pin") : PinCipher {
    private val cipher = KeystoreAesGcm(alias)

    override fun encrypt(plain: String): String = try {
        cipher.seal(plain)
    } catch (_: Exception) {
        // The Keystore can keep an entry it can no longer use ("Invalid key blob"). Nothing sealed with it can be
        // opened anyway, so replace it with a fresh key and seal again.
        cipher.discardKey()
        cipher.seal(plain)
    }

    override fun decrypt(token: String): String? = runCatching { cipher.open(token) }.getOrNull()
}
