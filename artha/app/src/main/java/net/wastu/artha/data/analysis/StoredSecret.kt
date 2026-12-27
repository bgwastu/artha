package net.wastu.artha.data.analysis

import android.annotation.SuppressLint
import android.content.SharedPreferences
import net.wastu.artha.data.KeystoreAesGcm

/** commit() can fail after updating its in-process cache; restore the affected keys too. */
@SuppressLint("ApplySharedPref", "UseKtx") // commit() is deliberate: the caller needs to know whether the write landed.
internal fun checkedPreferenceEdit(prefs: SharedPreferences, keys: List<String>, message: String,
    changes: SharedPreferences.Editor.() -> Unit) {
    val before = keys.distinct().associateWith { prefs.getString(it, null) }
    fun restore() {
        val editor = prefs.edit()
        before.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putString(key, value) }
        editor.commit()
    }
    val saved = try { prefs.edit().apply(changes).commit() } catch (error: Exception) {
        runCatching { restore() }
        throw error
    }
    if (!saved) {
        runCatching { restore() }
        error(message)
    }
}

internal class StoredSecret(private val prefs: SharedPreferences, alias: String, private val legacyKey: String) {
    private val cipher = KeystoreAesGcm(alias)
    private val encryptedKey = "${legacyKey}_encrypted"
    val storageKeys: List<String> get() = listOf(legacyKey, encryptedKey)

    fun save(value: String) {
        checkedPreferenceEdit(prefs, storageKeys, "Unable to store credentials securely.") { stage(value, this) }
    }
    /** Allows secret and configuration metadata to be committed as one preference edit. */
    fun stage(value: String, editor: SharedPreferences.Editor) {
        if (value.isBlank()) {
            editor.remove(legacyKey).remove(encryptedKey)
            return
        }
        editor.putString(encryptedKey, cipher.seal(value)).remove(legacyKey)
    }
    fun read(): String {
        val legacy = prefs.getString(legacyKey, null)
        if (legacy != null) {
            // Preserve recoverable legacy credentials if KeyStore is temporarily unavailable.
            runCatching { save(legacy) }
            return legacy
        }
        val encoded = prefs.getString(encryptedKey, null) ?: return ""
        return runCatching { cipher.open(encoded) }.getOrDefault("")
    }
}
