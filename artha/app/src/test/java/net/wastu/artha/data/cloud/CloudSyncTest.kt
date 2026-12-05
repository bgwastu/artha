package net.wastu.artha.data.cloud

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import net.wastu.artha.core.model.Direction
import net.wastu.artha.core.model.Money
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.data.analysis.TestPrefs
import net.wastu.artha.data.ledger.AppendResult
import net.wastu.artha.data.ledger.LedgerRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudSyncTest {
    private class Ledger : LedgerRepository {
        private val rows = MutableStateFlow(emptyList<UnifiedTransaction>())
        override fun observeTransactions() = rows
        override suspend fun loadTransactions() = rows.value
        override suspend fun append(transactions: List<UnifiedTransaction>): AppendResult {
            val fresh = transactions.filter { new -> rows.value.none { it.key == new.key } }.distinctBy { it.key }
            rows.value += fresh
            return AppendResult(fresh.size, transactions.size - fresh.size)
        }
    }

    /** The Worker's rules, in memory: one owner, newer stamp wins, changes read back in write order. */
    private class Hub(private val pageRows: Int = 500) : SyncTransport {
        private class Row(val ts: Long, val seq: Long, val data: String)

        private val epoch = UUID.randomUUID().toString()
        private val rows = HashMap<String, Row>()
        private var owner: String? = null
        private var head = 0L
        var written = 0
            private set
        val requests = mutableListOf<String>()
        val size get() = rows.size

        override suspend fun post(token: String, body: String): SyncReply {
            requests += body
            if (owner == null) owner = token
            if (owner != token) return SyncReply(401, "")
            val request = JSONObject(body)
            if (!request.isNull("epoch") && request.getString("epoch") != epoch) {
                return SyncReply(200, JSONObject().put("epoch", epoch).put("reset", true).toString())
            }
            val before = head
            val rejected = JSONArray()
            val changes = request.getJSONArray("changes")
            for (index in 0 until changes.length()) {
                val change = changes.getJSONObject(index)
                val id = change.getString("id")
                val old = rows[id]
                if (old != null && old.ts >= change.getLong("ts")) {
                    rejected.put(JSONObject().put("id", id).put("ts", old.ts).put("data", old.data))
                } else {
                    rows[id] = Row(change.getLong("ts"), ++head, change.getString("data"))
                    written++
                }
            }
            val since = request.getLong("since")
            val newer = rows.entries.filter { it.value.seq > since && it.value.seq <= before }.sortedBy { it.value.seq }
            val page = newer.take(pageRows)
            val more = newer.size > page.size
            return SyncReply(
                200,
                JSONObject().put("epoch", epoch).put("cursor", if (more) page.last().value.seq else head).put("more", more)
                    .put("changes", JSONArray(page.map { JSONObject().put("id", it.key).put("ts", it.value.ts).put("data", it.value.data) }))
                    .put("rejected", rejected).toString(),
            )
        }
    }

    private class Device(private val key: SyncKey) {
        val ledger = Ledger()
        val analysis = AnalysisStore(TestPrefs().context)
        private var state = SyncState()

        suspend fun join(hub: SyncTransport) {
            state = SyncState()
            engine(hub).check()
            analysis.mergeSynced(AnalysisItems::weakenAutomaticLabels)
            sync(hub)
        }

        suspend fun sync(hub: SyncTransport) = engine(hub).run()

        private fun engine(hub: SyncTransport) = SyncEngine(key, ledger, analysis, hub, state, save = {})
    }

    private fun payment(id: String, description: String = "Warung $id") = UnifiedTransaction(
        provider = Provider.JAGO,
        providerTransactionId = id,
        direction = Direction.DEBIT,
        money = Money(5_000_000),
        occurredAt = Instant.parse("2026-10-10T10:00:00Z"),
        description = description,
        rawPayload = """{"id":"$id"}""",
    )

    private val key = SyncKey.generate()

    @Test
    fun onlyTheSharedKeyOpensARecordAtItsOwnAge() {
        val id = key.recordId("note:JAGO:1")
        val sealed = key.seal(id, 7, "secret note")
        assertEquals("secret note", SyncKey(key.secret).open(id, 7, sealed))
        assertEquals(id, SyncKey(key.secret).recordId("note:JAGO:1"))
        assertThrows(Exception::class.java) { key.open(id, 8, sealed) }
        assertThrows(Exception::class.java) { SyncKey.generate().open(id, 7, sealed) }
    }

    @Test
    fun deviceLinksCarryTheAddressAndKey() {
        assertEquals(SyncLink("https://artha-sync.example.workers.dev", null), SyncLink.parse(" artha-sync.example.workers.dev/sync/ "))
        val link = SyncLink("https://artha-sync.example.workers.dev", key.secret)
        assertEquals(link, SyncLink.parse(link.toString()))
        assertThrows(IllegalArgumentException::class.java) { SyncLink.parse("http://artha-sync.example.workers.dev") }
        assertThrows(IllegalArgumentException::class.java) { SyncLink.parse("${link}x") }
        assertThrows(IllegalArgumentException::class.java) { SyncLink.parse("nonsense") }
    }

    @Test
    fun aJoiningDeviceKeepsTheOthersPicksAndAddsItsOwnData() = runTest {
        val hub = Hub(pageRows = 2)
        val phone = Device(key)
        phone.ledger.append(listOf(payment("1"), payment("2")))
        phone.analysis.setClassification("JAGO:1", "Groceries", "Picked", manual = true)
        phone.analysis.setUserNote("JAGO:2", "lunch with the team")
        phone.analysis.setTypeOverride("JAGO:2", TransactionType.TRANSFER)
        phone.analysis.addCustomCategory("Pets", TransactionType.EXPENSE)
        phone.join(hub)

        val tablet = Device(key)
        tablet.ledger.append(listOf(payment("1"), payment("3")))
        // Labeled twice by itself, so the stamp is recent until the device joins.
        tablet.analysis.setClassification("JAGO:1", "Shopping & Gear", "AI suggestion: shop", manual = false)
        tablet.analysis.setClassification("JAGO:1", "Dining Out", "AI suggestion: food", manual = false)
        tablet.analysis.setClassification("JAGO:3", "Transport", "AI suggestion: ride", manual = false)
        tablet.join(hub)
        phone.sync(hub)

        for (device in listOf(phone, tablet)) {
            val snapshot = device.analysis.snapshot.value
            assertEquals(setOf("JAGO:1", "JAGO:2", "JAGO:3"), device.ledger.loadTransactions().map { it.key }.toSet())
            assertEquals("Groceries", snapshot.categories["JAGO:1"])
            assertTrue("JAGO:1" in snapshot.manualCategories)
            assertEquals("Transport", snapshot.categories["JAGO:3"])
            assertEquals("lunch with the team", snapshot.userNotes["JAGO:2"])
            assertEquals("TRANSFER", snapshot.typeOverrides["JAGO:2"])
            assertTrue("Pets" in snapshot.customCategories)
        }
    }

    @Test
    fun laterEditsAndRemovalsTravelAndASettledPairSendsNothing() = runTest {
        val hub = Hub()
        val phone = Device(key)
        val tablet = Device(key)
        phone.ledger.append(listOf(payment("1")))
        phone.analysis.setUserNote("JAGO:1", "first")
        phone.analysis.addCustomCategory("Pets", TransactionType.EXPENSE)
        phone.analysis.setClassification("JAGO:1", "Pets", "Picked", manual = true)
        phone.analysis.setKnowledge("Rent is paid monthly")
        phone.join(hub)
        tablet.join(hub)
        assertEquals("Rent is paid monthly", tablet.analysis.snapshot.value.knowledge)

        tablet.analysis.setUserNote("JAGO:1", "")
        tablet.analysis.removeCustomCategory("Pets", TransactionType.EXPENSE)
        tablet.sync(hub)
        phone.sync(hub)

        val snapshot = phone.analysis.snapshot.value
        assertNull(snapshot.userNotes["JAGO:1"])
        assertFalse("Pets" in snapshot.customCategories)
        assertEquals(tablet.analysis.snapshot.value.categories["JAGO:1"], snapshot.categories["JAGO:1"])

        val settled = hub.written
        repeat(2) { phone.sync(hub); tablet.sync(hub) }
        assertEquals(settled, hub.written)

        tablet.analysis.addCustomCategory("Pets", TransactionType.EXPENSE)
        tablet.sync(hub)
        phone.sync(hub)
        assertTrue("Pets" in phone.analysis.snapshot.value.customCategories)
    }

    @Test
    fun nothingReadableLeavesTheDevice() = runTest {
        val hub = Hub()
        val phone = Device(key)
        phone.ledger.append(listOf(payment("private-id", "Private Merchant")))
        phone.analysis.setUserNote("JAGO:private-id", "private note")
        phone.join(hub)

        val sent = hub.requests.joinToString()
        assertTrue(hub.size >= 2)
        for (plain in listOf("private", "Private", "JAGO", key.secret)) assertFalse(plain, plain in sent)
    }

    @Test
    fun aReplacedWorkerIsFilledAgain() = runTest {
        val phone = Device(key)
        phone.ledger.append(listOf(payment("1")))
        val first = Hub()
        phone.join(first)
        val second = Hub()
        phone.sync(second)
        assertEquals(first.size, second.size)
    }

    @Test
    fun anotherKeyIsRefused() = runTest {
        val hub = Hub()
        Device(key).join(hub)
        val failure = runCatching { Device(SyncKey.generate()).join(hub) }.exceptionOrNull()
        assertNotNull(failure as? SyncException)
    }
}
