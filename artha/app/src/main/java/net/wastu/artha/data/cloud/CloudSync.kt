package net.wastu.artha.data.cloud

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.wastu.artha.core.log.ArthaLog
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.data.analysis.StoredSecret
import net.wastu.artha.data.analysis.checkedPreferenceEdit
import net.wastu.artha.data.ledger.LedgerRepository
import org.json.JSONObject

data class CloudSyncStatus(
    /** Null while sync is off. */
    val url: String? = null,
    val syncing: Boolean = false,
    val lastSyncedAt: Long? = null,
    val error: String? = null,
    /** While this phone waits for a linked device to scan its code. */
    val pairing: Pairing? = null,
)

/** A QR code on screen for the Worker at [url]; after a few minutes it [expired] and a new one is needed. */
data class Pairing(val url: String, val code: String, val expired: Boolean = false)

data class LinkedDevice(val id: String, val name: String, val added: Long, val seen: Long?, val you: Boolean)

/**
 * Optional two-way sync through a Worker the person deploys themselves. The first device claims the Worker;
 * the others are linked by scanning a QR code, like WhatsApp, and each has its own token so it can be logged out.
 */
class CloudSync(
    private val context: Context,
    private val ledger: LedgerRepository,
    private val analysis: AnalysisStore,
    private val enabled: Boolean,
    private val api: (String) -> WorkerApi = ::HttpWorkerApi,
) {
    private val prefs = context.getSharedPreferences("artha_cloud_sync", Context.MODE_PRIVATE)
    private val secret = StoredSecret(prefs, "artha_cloud_sync_key", "sync_key")
    private val token = StoredSecret(prefs, "artha_cloud_sync_key", "device_token")
    private val stateFile = SyncStateFile(File(context.filesDir, "cloud-sync.json"))
    private val mutex = Mutex()
    @Volatile private var offer: LinkOffer? = null
    private val mutableStatus = MutableStateFlow(
        CloudSyncStatus(
            url = if (enabled) prefs.getString(URL, null) else null,
            lastSyncedAt = prefs.getLong(LAST_SYNCED, 0).takeIf { it > 0 },
        ),
    )
    val status: StateFlow<CloudSyncStatus> = mutableStatus.asStateFlow()

    /** The first device to use the Worker at [input] claims it. On a Worker other devices use, this shows a code instead. */
    suspend fun connect(input: String) = mutex.withLock {
        if (!enabled) return@withLock
        reporting {
            val url = workerUrl(input)
            val key = savedKey() ?: newKey()
            try {
                signedIn(url, key) { api, token -> engine(key, token, api, SyncState(), save = {}).check() }
            } catch (_: NotLinkedException) {
                return@reporting showCode(url)
            }
            start(url, key)
        }
    }

    /** Does nothing while sync is off. Failures are reported through [status]. */
    suspend fun sync() = mutex.withLock {
        val url = status.value.url ?: return@withLock
        reporting {
            try {
                exchange(url, savedKey() ?: throw SyncException("The sync key cannot be read. Turn sync off and on to link this phone again"))
            } catch (_: NotLinkedException) {
                throw SyncException("This phone was logged out of your sync Worker. Turn sync off and on to link it again")
            }
        }
    }

    /** Stops syncing. The data stays on this device and on the Worker, and the key is kept for turning it on again. */
    suspend fun disconnect() = mutex.withLock {
        offer = null
        reporting {
            checkedPreferenceEdit(prefs, listOf(URL), "Sync settings could not be saved") { remove(URL) }
            prefs.edit { remove(LAST_SYNCED) }
            stateFile.delete()
            if (savedKey() == null) secret.save("")
            if (!isToken(token.read())) token.save("")
            mutableStatus.value = CloudSyncStatus()
        }
    }

    /** Waits for a linked device to scan the code on screen, and shows a fresh code every few minutes. */
    suspend fun awaitLink() {
        repeat(CODES) { shown ->
            val pairing = status.value.pairing?.takeUnless { it.expired } ?: return
            val offer = offer ?: return
            val api = api(pairing.url)
            val end = System.currentTimeMillis() + CODE_MILLIS
            while (System.currentTimeMillis() < end) {
                delay(POLL_MILLIS)
                if (this.offer !== offer) return
                val reply = try {
                    api.call("GET", "/pair/${offer.id}", null, null)
                } catch (_: IOException) {
                    continue
                }
                if (reply.status == 200) return finishLink(pairing.url, offer, reply.body)
            }
            // Cancelled or replaced while the last poll was out: leave the screen as it is.
            if (this.offer !== offer) return
            if (shown < CODES - 1) showCode(pairing.url)
        }
        mutableStatus.update { it.copy(pairing = it.pairing?.copy(expired = true)) }
    }

    fun newCode() {
        status.value.pairing?.let { showCode(it.url) }
    }

    fun cancelLink() {
        offer = null
        // Only a code still on screen: linking may have finished and turned sync on meanwhile.
        mutableStatus.update { if (it.pairing == null) it else CloudSyncStatus(lastSyncedAt = it.lastSyncedAt) }
    }

    /** Reads a scanned code. The person confirms the device's name before [link] sends it the key. */
    fun read(code: String): ScannedCode {
        val url = status.value.url ?: throw SyncException("Turn on sync first")
        val scanned = ScannedCode.parse(code)
        if (scanned.host != workerHost(url)) {
            throw SyncException("This code is for ${scanned.host}, but this phone syncs with ${workerHost(url)}")
        }
        return scanned
    }

    /** Sends the sync key to the device that showed [scanned], sealed so only it can open it. */
    suspend fun link(scanned: ScannedCode) = authorized { api, token, key ->
        val answer = scanned.answer(key.secret)
        val body = JSONObject().put("hash", answer.tokenHash).put("name", scanned.name).put("reply", answer.reply)
        checked(api.call("PUT", "/pair/${scanned.id}", token, body.toString()))
        Unit
    }

    suspend fun devices(): List<LinkedDevice> = authorized { api, token, _ -> parseDevices(checked(api.call("GET", "/devices", token, null))) }

    /** The device can no longer reach the Worker. It keeps what it already has. */
    suspend fun logOut(device: LinkedDevice): List<LinkedDevice> =
        authorized { api, token, _ -> parseDevices(checked(api.call("DELETE", "/devices/${device.id}", token, null))) }

    /** The MCP link while MCP is on, else null. It carries the sync key: whoever has it can read everything. */
    suspend fun mcpLink(): String? = mcp("GET")

    /** Turning MCP off ends the link; turning it on again makes a new one. */
    suspend fun setMcp(on: Boolean): String? = mcp(if (on) "PUT" else "DELETE")

    private suspend fun mcp(method: String): String? = authorized { api, token, key ->
        val reply = api.call(method, "/mcp", token, null)
        if (reply.status == 404) throw SyncException("Update your sync Worker to use MCP: deploy it again from the Artha repository")
        val body = checked(reply)
        try {
            val json = JSONObject(body)
            if (!json.getBoolean("enabled")) null
            else "${status.value.url}/mcp/${json.getString("token")}.${key.secret}"
        } catch (e: org.json.JSONException) {
            throw SyncException("Your sync Worker sent an unreadable answer", e)
        }
    }

    private suspend fun <T> authorized(work: suspend (WorkerApi, String, SyncKey) -> T): T = mutex.withLock {
        val url = status.value.url ?: throw SyncException("Turn on sync first")
        val key = savedKey() ?: throw SyncException("The sync key cannot be read")
        try {
            signedIn(url, key) { api, token -> work(api, token, key) }
        } catch (_: NotLinkedException) {
            throw SyncException("This phone was logged out of your sync Worker. Turn sync off and on to link it again")
        } catch (e: IOException) {
            throw SyncException(UNREACHABLE, e)
        }
    }

    private fun showCode(url: String) {
        val next = LinkOffer.create(workerHost(url), deviceName())
        offer = next
        mutableStatus.update { CloudSyncStatus(lastSyncedAt = it.lastSyncedAt, pairing = Pairing(url, next.code)) }
    }

    // Finishes even if the code leaves the screen meanwhile: the key is already on its way.
    private suspend fun finishLink(url: String, offer: LinkOffer, body: String) = withContext(NonCancellable) {
        mutex.withLock {
            if (this@CloudSync.offer !== offer) return@withLock
            linkWith(url, offer, body)
            // The Worker hands out each answer once, so a code that failed to link cannot be used again.
            if (this@CloudSync.offer === offer) mutableStatus.update { it.copy(pairing = it.pairing?.copy(expired = true)) }
        }
    }

    private suspend fun linkWith(url: String, offer: LinkOffer, body: String) {
        reporting {
            val linked = offer.open(JSONObject(body).getString("reply"))
            // This device joins the others, so their key replaces any it made for itself.
            checkedPreferenceEdit(prefs, secret.storageKeys + token.storageKeys, "The sync key could not be saved") {
                secret.stage(linked.secret, this)
                token.stage(linked.token, this)
            }
            this.offer = null
            start(url, SyncKey(linked.secret))
        }
    }

    private suspend fun start(url: String, key: SyncKey) {
        stateFile.delete()
        analysis.mergeSynced(AnalysisItems::weakenAutomaticLabels)
        checkedPreferenceEdit(prefs, listOf(URL), "Sync settings could not be saved") { putString(URL, url) }
        prefs.edit { remove(LAST_SYNCED) }
        mutableStatus.value = CloudSyncStatus(url = url, syncing = true)
        exchange(url, key)
    }

    private suspend fun exchange(url: String, key: SyncKey) {
        signedIn(url, key) { api, token -> engine(key, token, api, stateFile.load(), stateFile::save).run() }
        val now = System.currentTimeMillis()
        prefs.edit { putLong(LAST_SYNCED, now) }
        mutableStatus.value = CloudSyncStatus(url = url, lastSyncedAt = now)
    }

    private fun engine(key: SyncKey, token: String, api: WorkerApi, state: SyncState, save: (SyncState) -> Unit) =
        SyncEngine(key, token, ledger, analysis, api.syncTransport(), state, save, deviceName())

    /**
     * Runs [work] with this device's own token. Phones from before linked devices share a token derived from
     * the key, which every device can work out, so the first refusal moves this phone from that one to its own.
     */
    private suspend fun <T> signedIn(url: String, key: SyncKey, work: suspend (WorkerApi, String) -> T): T {
        val api = api(url)
        val own = ownToken()
        return try {
            work(api, own)
        } catch (e: NotLinkedException) {
            val moved = api.call("PUT", "/token", key.token, JSONObject().put("hash", tokenHash(own)).toString())
            when (moved.status) {
                200 -> work(api, own)
                // A Worker from before linked devices only knows the derived token.
                404 -> work(api, key.token)
                else -> throw e
            }
        }
    }

    private fun checked(reply: SyncReply): String = when (reply.status) {
        200 -> reply.body
        401 -> throw NotLinkedException()
        404 -> throw SyncException("Update your sync Worker to link devices: deploy it again from the Artha repository")
        409 -> throw SyncException(reply.body.ifBlank { "Your sync Worker refused this" })
        else -> throw SyncException("Your sync Worker answered with error ${reply.status}")
    }

    private fun parseDevices(body: String): List<LinkedDevice> = try {
        val list = JSONObject(body).getJSONArray("devices")
        (0 until list.length()).map { i ->
            val device = list.getJSONObject(i)
            LinkedDevice(
                device.getString("id"), device.getString("name"), device.getLong("added"),
                device.optLong("seen").takeIf { device.has("seen") && !device.isNull("seen") }, device.optBoolean("you"),
            )
        }
    } catch (e: org.json.JSONException) {
        throw SyncException("Your sync Worker sent an unreadable list of devices", e)
    }

    /** Cleaned to what the Worker accepts; anything longer or blank is refused. */
    private fun deviceName(): String = cleanName(
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL?.takeIf { it.isNotBlank() } ?: "Phone",
    )

    private fun savedKey(): SyncKey? = runCatching { SyncKey(secret.read()) }.getOrNull()

    private fun newKey(): SyncKey {
        // A saved key that cannot be read right now must not be replaced: the Worker only answers to it.
        if (secret.storageKeys.any(prefs::contains)) {
            throw SyncException("The saved sync key cannot be read. Restart your phone and try again")
        }
        // Saved before first use, so a Worker can never end up claimed by a key this device forgot.
        return SyncKey.generate().also { secret.save(it.secret) }
    }

    /** This device's own token for the Worker, saved before first use like the key. */
    private fun ownToken(): String {
        token.read().takeIf(::isToken)?.let { return it }
        if (token.storageKeys.any(prefs::contains)) {
            throw SyncException("This phone's sync token cannot be read. Restart your phone and try again")
        }
        return newDeviceToken().also(token::save)
    }

    private suspend fun reporting(work: suspend () -> Unit) {
        mutableStatus.update { it.copy(syncing = true, error = null) }
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = when (e) {
                is IOException -> UNREACHABLE
                else -> e.message?.takeIf { it.isNotBlank() } ?: "Sync failed"
            }
            ArthaLog.w(TAG, "Sync failed: ${e.javaClass.simpleName}: $message")
            mutableStatus.update { it.copy(error = message) }
        } finally {
            mutableStatus.update { it.copy(syncing = false) }
        }
    }

    private companion object {
        const val TAG = "CloudSync"
        const val URL = "url"
        const val LAST_SYNCED = "last_synced_at"
        const val CODES = 5
        const val CODE_MILLIS = 3 * 60_000L
        const val POLL_MILLIS = 2_000L
        const val UNREACHABLE = "Could not reach your sync Worker. Check the address and your connection"
    }
}
