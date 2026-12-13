package net.wastu.artha.data.cloud

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.wastu.artha.core.log.ArthaLog
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.data.ledger.LedgerRepository
import net.wastu.artha.data.ledger.ProviderObservations
import org.json.JSONArray
import org.json.JSONObject

class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause)

class SyncReply(val status: Int, val body: String)

fun interface SyncTransport {
    suspend fun post(token: String, body: String): SyncReply
}

/** The Worker's HTTP API. [token] is null only for collecting a QR code's answer. */
fun interface WorkerApi {
    suspend fun call(method: String, path: String, token: String?, body: String?): SyncReply
}

fun WorkerApi.syncTransport() = SyncTransport { token, body -> call("POST", "/sync", token, body) }

class HttpWorkerApi(private val url: String) : WorkerApi {
    override suspend fun call(method: String, path: String, token: String?, body: String?): SyncReply = withContext(Dispatchers.IO) {
        val connection = URL("$url$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            // The token is only for the address the person entered.
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            SyncReply(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }
}

/** The Worker no longer knows this device's token: it was logged out, or never linked. */
class NotLinkedException : Exception(NOT_LINKED)

const val NOT_LINKED = "This device isn't linked to your sync Worker. Link it again from a phone that's syncing"

/** What this device believes the Worker holds for one item. */
internal data class Mark(val ts: Long, val hash: String)

internal class SyncState(var epoch: String? = null, var cursor: Long = 0, val known: MutableMap<String, Mark> = HashMap()) {
    fun reset() {
        cursor = 0
        known.clear()
    }
}

/** A cache of the Worker's contents: losing it only costs one full exchange. */
internal class SyncStateFile(private val file: File) {
    fun load(): SyncState = runCatching {
        val json = JSONObject(file.readText())
        val known = json.getJSONObject("known")
        SyncState(
            json.text("epoch"), json.getLong("cursor"),
            known.keys().asSequence().associateWithTo(HashMap()) { id ->
                known.getJSONArray(id).let { Mark(it.getLong(0), it.getString(1)) }
            },
        )
    }.getOrElse { SyncState() }

    fun save(state: SyncState) {
        val known = JSONObject()
        for ((id, mark) in state.known) known.put(id, JSONArray().put(mark.ts).put(mark.hash))
        val json = JSONObject().put("epoch", state.epoch ?: JSONObject.NULL).put("cursor", state.cursor).put("known", known)
        val next = File(file.path + ".tmp")
        next.writeText(json.toString())
        if (!next.renameTo(file)) throw IOException("Sync progress could not be saved")
    }

    fun delete() {
        file.delete()
    }
}

/**
 * One exchange with the Worker: take what changed there, then send what changed here. Ledger rows are only
 * ever appended; edits resolve to whichever copy has the newer stamp.
 */
internal class SyncEngine(
    private val key: SyncKey,
    /** This device's own token for the Worker. */
    private val token: String,
    private val ledger: LedgerRepository,
    private val analysis: AnalysisStore,
    private val transport: SyncTransport,
    private val state: SyncState,
    private val save: (SyncState) -> Unit,
    /** Shown in the list of linked devices. */
    private val device: String? = null,
) {
    private class Record(val id: String, val ts: Long, val data: String) {
        fun json(): JSONObject = JSONObject().put("id", id).put("ts", ts).put("data", data)
    }

    private class Reply(val cursor: Long, val more: Boolean, val changes: List<Record>, val rejected: List<Record>)

    /** Proves the address and key without exchanging any records. */
    suspend fun check() {
        request(NOTHING_AFTER, emptyList())
    }

    suspend fun run() {
        // A Worker whose storage was replaced makes the first pass start over.
        if (!pass() && !pass()) throw SyncException("Your sync Worker was reset while syncing. Try again")
    }

    private suspend fun pass(): Boolean {
        if (!pull()) return false
        for (batch in batches(pending())) {
            val sealed = batch.mapNotNull { item -> seal(item)?.let { item to it } }
            val reply = request(state.cursor, sealed.map { it.second }) ?: return false
            val rejected = reply.rejected.mapTo(HashSet()) { it.id }
            for ((item, record) in sealed) if (record.id !in rejected) remember(item)
            receive(reply.rejected)
            apply(reply)
            if (reply.more && !pull()) return false
        }
        return true
    }

    private suspend fun pull(): Boolean {
        do {
            val reply = request(state.cursor, emptyList()) ?: return false
            apply(reply)
        } while (reply.more)
        return true
    }

    private suspend fun apply(reply: Reply) {
        receive(reply.changes)
        state.cursor = reply.cursor
        save(state)
    }

    private suspend fun pending(): List<SyncItem> {
        // Edits go first so that other devices already have a payment's labels when the payment arrives,
        // and originals reach the Worker before the revisions that refine them.
        val edits = AnalysisItems.all(analysis.snapshot.value).filter { item ->
            val mark = state.known[item.id]
            mark == null || item.ts > mark.ts || item.hash != mark.hash
        }
        val rows = ledger.loadTransactions().filter { LedgerItems.id(it) !in state.known }
            .sortedWith(compareBy<UnifiedTransaction> { ProviderObservations.isObservation(it) }.thenBy { it.occurredAt })
            .map(LedgerItems::item)
        return edits + rows
    }

    private fun batches(items: List<SyncItem>): List<List<SyncItem>> {
        val batches = mutableListOf<MutableList<SyncItem>>()
        var size = 0
        for (item in items) {
            val length = item.body.toString().length
            if (batches.isEmpty() || batches.last().size >= BATCH_ITEMS || size + length > BATCH_CHARS) {
                batches.add(mutableListOf())
                size = 0
            }
            batches.last().add(item)
            size += length
        }
        return batches
    }

    private fun seal(item: SyncItem): Record? {
        val id = key.recordId(item.id)
        val data = key.seal(id, item.ts, JSONObject().put("id", item.id).put("body", item.body).toString())
        if (data.length <= MAX_RECORD_CHARS) return Record(id, item.ts, data)
        ArthaLog.w(TAG, "One record is too large to sync")
        return null
    }

    private fun open(record: Record): SyncItem {
        val json = JSONObject(key.open(record.id, record.ts, record.data))
        val id = json.getString("id")
        require(key.recordId(id) == record.id)
        return SyncItem(id, record.ts, json.getJSONObject("body"))
    }

    private suspend fun receive(records: List<Record>) {
        if (records.isEmpty()) return
        val (rows, edits) = readable { records.map(::open).partition { LedgerItems.isLedger(it.id) } }
        // Everything is read before anything is written: a record this version cannot read stops the sync.
        val transactions = readable { rows.map(LedgerItems::transaction) }
        if (edits.isNotEmpty()) analysis.mergeSynced { snapshot -> readable { edits.fold(snapshot, AnalysisItems::apply) } }
        if (transactions.isNotEmpty()) ledger.append(transactions.sortedBy(ProviderObservations::isObservation))
        (rows + edits).forEach(::remember)
    }

    private inline fun <T> readable(read: () -> T): T = try {
        read()
    } catch (e: Exception) {
        throw SyncException("Some synced data cannot be read. Update Artha on this device", e)
    }

    private fun remember(item: SyncItem) {
        state.known[item.id] = if (LedgerItems.isLedger(item.id)) ROW else Mark(item.ts, item.hash)
    }

    /** Null when the Worker's storage is not the one this device remembers; the state then starts over. */
    private suspend fun request(since: Long, changes: List<Record>): Reply? {
        val body = JSONObject().put("epoch", state.epoch ?: JSONObject.NULL).put("since", since).put("device", device)
            .put("changes", JSONArray().apply { changes.forEach { put(it.json()) } })
        val response = try {
            transport.post(token, body.toString())
        } catch (e: IOException) {
            throw SyncException("Could not reach your sync Worker. Check the address and your connection", e)
        }
        when (response.status) {
            200 -> Unit
            401 -> throw NotLinkedException()
            404 -> throw SyncException(NOT_A_WORKER)
            else -> throw SyncException("Your sync Worker answered with error ${response.status}")
        }
        try {
            val json = JSONObject(response.body)
            state.epoch = json.getString("epoch")
            if (json.optBoolean("reset")) {
                state.reset()
                return null
            }
            return Reply(json.getLong("cursor"), json.getBoolean("more"), records(json, "changes"), records(json, "rejected"))
        } catch (e: org.json.JSONException) {
            throw SyncException(NOT_A_WORKER, e)
        }
    }

    private fun records(json: JSONObject, name: String): List<Record> {
        val array = json.getJSONArray(name)
        return List(array.length()) { index ->
            array.getJSONObject(index).let { Record(it.getString("id"), it.getLong("ts"), it.getString("data")) }
        }
    }

    private companion object {
        const val TAG = "CloudSync"
        const val NOT_A_WORKER = "No Artha sync Worker at this address"
        const val BATCH_ITEMS = 200
        const val BATCH_CHARS = 1_000_000
        const val MAX_RECORD_CHARS = 1_500_000
        /** The largest integer the Worker accepts, so a check returns no records. */
        const val NOTHING_AFTER = 9_007_199_254_740_991L
        val ROW = Mark(0, "")
    }
}
