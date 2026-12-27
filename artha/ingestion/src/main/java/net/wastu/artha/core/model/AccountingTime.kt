package net.wastu.artha.core.model

import java.time.Clock
import java.time.Instant
import java.time.ZoneId

object AccountingTime {
    val zone: ZoneId = ZoneId.of("Asia/Jakarta")
    val clock: Clock = Clock.system(zone)
    fun dayAfter(localDayMillis: Long): Long = Instant.ofEpochMilli(localDayMillis).atZone(zone)
        .toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
}
