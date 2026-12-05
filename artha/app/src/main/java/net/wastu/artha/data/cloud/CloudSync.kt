package net.wastu.artha.data.cloud

import android.content.Context
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.wastu.artha.core.log.ArthaLog
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.data.analysis.StoredSecret
import net.wastu.artha.data.analysis.checkedPreferenceEdit
import net.wastu.artha.data.ledger.LedgerRepository

data class CloudSyncStatus(
    /** Null while sync is off. */
    val url: String? = null,
    val syncing: Boolean = false,
    val lastSyncedAt: Long? = null,
    val error: String? = null,
)

/** Optional two-way sync through a Worker the person deploys themselves. Off until an address is saved. */
class CloudSync(
    context: Context,
    private val ledger: LedgerRepository,
    private val analysis: AnalysisStore,
    private val enabled: Boolean,
    private val transport: (String) -> SyncTransport = ::HttpSyncTransport,
) {
    private val prefs = context.getSharedPreferences("artha_cloud_sync", Context.MODE_PRIVATE)
    private val secret = StoredSecret(prefs, "artha_cloud_sync_key", "sync_key")
    private val stateFile = SyncStateFile(File(context.filesDir, "cloud-sync.json"))
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow(
        CloudSyncStatus(
            url = if (enabled) prefs.getString(URL, null) else null,
            lastSyncedAt = prefs.getLong(LAST_SYNCED, 0).takeIf { it > 0 },
        ),
    )
    val status: StateFlow<CloudSyncStatus> = mutableStatus.asStateFlow()

    /** [input] is a Worker address for the first device, or the device link copied from it for the others. */
    suspend fun connect(input: String) = mutex.withLock {
        if (!enabled) return@withLock
        reporting {
            val link = SyncLink.parse(input)
            val key = link.secret?.let(::SyncKey) ?: savedKey() ?: newKey()
            SyncEngine(key, ledger, analysis, transport(link.url), SyncState(), save = {}).check()
            if (link.secret != null) secret.save(link.secret)
            stateFile.delete()
            analysis.mergeSynced(AnalysisItems::weakenAutomaticLabels)
            checkedPreferenceEdit(prefs, listOf(URL), "Sync settings could not be saved") { putString(URL, link.url) }
            prefs.edit { remove(LAST_SYNCED) }
            mutableStatus.value = CloudSyncStatus(url = link.url, syncing = true)
            exchange(link.url, key)
        }
    }

    /** Does nothing while sync is off. Failures are reported through [status]. */
    suspend fun sync() = mutex.withLock {
        val url = status.value.url ?: return@withLock
        reporting {
            exchange(url, savedKey() ?: throw SyncException("The sync key cannot be read. Turn sync off, then paste the device link"))
        }
    }

    /** Stops syncing. The data stays on this device and on the Worker, and the key is kept for turning it on again. */
    suspend fun disconnect() = mutex.withLock {
        reporting {
            checkedPreferenceEdit(prefs, listOf(URL), "Sync settings could not be saved") { remove(URL) }
            prefs.edit { remove(LAST_SYNCED) }
            stateFile.delete()
            if (savedKey() == null) secret.save("")
            mutableStatus.value = CloudSyncStatus()
        }
    }

    /** Lets another device join. It carries the sync key, so it is as private as the data. */
    fun deviceLink(): String? {
        val url = status.value.url ?: return null
        return savedKey()?.let { SyncLink(url, it.secret).toString() }
    }

    private fun savedKey(): SyncKey? = runCatching { SyncKey(secret.read()) }.getOrNull()

    private fun newKey(): SyncKey {
        // A saved key that cannot be read right now must not be replaced: the Worker only answers to it.
        if (secret.storageKeys.any(prefs::contains)) {
            throw SyncException("The saved sync key cannot be read. Restart your phone, or paste the device link")
        }
        // Saved before first use, so a Worker can never end up claimed by a key this device forgot.
        return SyncKey.generate().also { secret.save(it.secret) }
    }

    private suspend fun exchange(url: String, key: SyncKey) {
        SyncEngine(key, ledger, analysis, transport(url), stateFile.load(), stateFile::save).run()
        val now = System.currentTimeMillis()
        prefs.edit { putLong(LAST_SYNCED, now) }
        mutableStatus.value = CloudSyncStatus(url = url, lastSyncedAt = now)
    }

    private suspend fun reporting(work: suspend () -> Unit) {
        mutableStatus.update { it.copy(syncing = true, error = null) }
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: "Sync failed"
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
    }
}
