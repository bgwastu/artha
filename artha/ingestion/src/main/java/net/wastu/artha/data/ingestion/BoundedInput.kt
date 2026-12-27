package net.wastu.artha.data.ingestion

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import net.wastu.artha.data.providers.AccountStatus

/** The most a single provider response or preferences file may hold. */
const val MAX_BODY_BYTES = 4 * 1024 * 1024

/** A trickling source cannot extend the response budget indefinitely between idle timeouts. */
fun remainingTimeoutMillis(deadlineNanos: Long, maxMillis: Int, expired: String, nowNanos: Long = System.nanoTime()): Int {
    val remaining = deadlineNanos - nowNanos
    if (remaining <= 0) throw ProviderReadException(AccountStatus.ERROR, expired)
    return TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, maxMillis.toLong()).toInt()
}

/** Reads and closes a stream of at most [MAX_BODY_BYTES], calling the hooks around every read. */
inline fun InputStream.readBounded(tooLarge: String, beforeRead: () -> Unit = {}, afterRead: () -> Unit = {}): ByteArray = use { stream ->
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        beforeRead()
        val count = stream.read(buffer)
        afterRead()
        if (count < 0) break
        if (result.size() + count > MAX_BODY_BYTES) throw ProviderReadException(AccountStatus.ERROR, tooLarge)
        result.write(buffer, 0, count)
    }
    result.toByteArray()
}

/** The `<string>` entries of an Android shared_prefs file. DOCTYPEs are refused, so no entity is ever expanded. */
fun parseSharedPreferences(bytes: ByteArray, provider: String): Map<String, String> {
    fun check(valid: Boolean, problem: String) {
        if (!valid) throw ProviderReadException(AccountStatus.ERROR, "$provider preferences $problem")
    }
    check(bytes.size <= MAX_BODY_BYTES, "exceed the import size limit")
    val text = bytes.toString(Charsets.UTF_8)
    check(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true), "contain unsupported XML declarations")
    val factory = DocumentBuilderFactory.newInstance().apply { isExpandEntityReferences = false }
    val nodes = factory.newDocumentBuilder().parse(bytes.inputStream()).getElementsByTagName("string")
    return (0 until nodes.length).mapNotNull { index ->
        val node = nodes.item(index)
        val name = node.attributes?.getNamedItem("name")?.nodeValue ?: return@mapNotNull null
        name to node.textContent.orEmpty()
    }.toMap()
}
