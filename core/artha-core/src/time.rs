//! Instants are epoch milliseconds, as the ledger stores them.

/// Asia/Jakarta has kept UTC+7 without daylight saving since 1964.
pub const JAKARTA_OFFSET_MS: i64 = 7 * 3_600_000;

pub fn days_from_civil(year: i64, month: u32, day: u32) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let m = month as i64;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + day as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

pub fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (
        if month <= 2 {
            yoe + era * 400 + 1
        } else {
            yoe + era * 400
        },
        month,
        day,
    )
}

fn days_in_month(year: i64, month: u32) -> u32 {
    match month {
        4 | 6 | 9 | 11 => 30,
        2 if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 => 29,
        2 => 28,
        _ => 31,
    }
}

fn number(text: &str, digits: usize) -> Option<u32> {
    (text.len() == digits && text.bytes().all(|b| b.is_ascii_digit())).then(|| text.parse().ok())?
}

/// An ISO-8601 date-time with an offset, as nanoseconds since the epoch. Seconds may be left out only
/// when [seconds_optional], as `OffsetDateTime.parse` allows and `Instant.parse` does not.
fn parse_offset_date_time(text: &str, seconds_optional: bool) -> Option<i128> {
    let (date, rest) = text.split_once('T')?;
    let mut parts = date.split('-');
    let year = number(parts.next()?, 4)? as i64;
    let month = number(parts.next()?, 2)?;
    let day = number(parts.next()?, 2)?;
    if parts.next().is_some()
        || !(1..=12).contains(&month)
        || day == 0
        || day > days_in_month(year, month)
    {
        return None;
    }
    let zone_at = rest.find(['Z', '+', '-'])?;
    let (clock, zone) = rest.split_at(zone_at);
    let offset_seconds: i64 = if zone == "Z" {
        0
    } else {
        let sign = if zone.starts_with('-') { -1 } else { 1 };
        let fields: Vec<&str> = zone[1..].split(':').collect();
        if fields.len() < 2 || fields.len() > 3 {
            return None;
        }
        let hours = number(fields[0], 2)? as i64;
        let minutes = number(fields[1], 2)? as i64;
        let seconds = if fields.len() == 3 {
            number(fields[2], 2)? as i64
        } else {
            0
        };
        if hours > 18 || minutes > 59 || seconds > 59 {
            return None;
        }
        sign * (hours * 3600 + minutes * 60 + seconds)
    };
    let (hms, fraction) = clock.split_once('.').unwrap_or((clock, ""));
    let fields: Vec<&str> = hms.split(':').collect();
    let (hour, minute, second) = match fields.as_slice() {
        [h, m, s] => (number(h, 2)?, number(m, 2)?, number(s, 2)?),
        [h, m] if seconds_optional && fraction.is_empty() && !clock.contains('.') => {
            (number(h, 2)?, number(m, 2)?, 0)
        }
        _ => return None,
    };
    if hour > 23 || minute > 59 || second > 59 {
        return None;
    }
    if clock.contains('.')
        && (fraction.is_empty()
            || fraction.len() > 9
            || !fraction.bytes().all(|b| b.is_ascii_digit()))
    {
        return None;
    }
    let nanos: i128 = if fraction.is_empty() {
        0
    } else {
        format!("{fraction:0<9}").parse().ok()?
    };
    let seconds = days_from_civil(year, month, day) * 86_400
        + (hour * 3600 + minute * 60 + second) as i64
        - offset_seconds;
    Some(seconds as i128 * 1_000_000_000 + nanos)
}

fn nanos_equal_millis(nanos: Option<i128>, millis: i64) -> bool {
    nanos == Some(millis as i128 * 1_000_000)
}

/// `Instant.parse(text) == Instant.ofEpochMilli(millis)`.
pub fn instant_equals(text: &str, millis: i64) -> bool {
    nanos_equal_millis(parse_offset_date_time(text, false), millis)
}

/// `OffsetDateTime.parse(text).toInstant() == Instant.ofEpochMilli(millis)`.
pub fn offset_date_time_equals(text: &str, millis: i64) -> bool {
    nanos_equal_millis(parse_offset_date_time(text, true), millis)
}

/// `Instant.ofEpochSecond(seconds) == Instant.ofEpochMilli(millis)`.
pub fn seconds_equal(seconds: i64, millis: i64) -> bool {
    seconds.checked_mul(1000) == Some(millis)
}

/// Local date and minute of day in Jakarta.
pub fn jakarta(millis: i64) -> ((i64, u32, u32), u32) {
    let local = millis + JAKARTA_OFFSET_MS;
    let days = local.div_euclid(86_400_000);
    let minute = (local.rem_euclid(86_400_000) / 60_000) as u32;
    (civil_from_days(days), minute)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_like_java_time() {
        let ms = 1_735_725_600_123; // 2025-01-01T10:00:00.123Z
        assert!(instant_equals("2025-01-01T10:00:00.123Z", ms));
        assert!(instant_equals("2025-01-01T17:00:00.123+07:00", ms));
        assert!(!instant_equals("2025-01-01T10:00:00Z", ms));
        assert!(!instant_equals("2025-01-01T10:00Z", ms - 123));
        assert!(offset_date_time_equals("2025-01-01T17:00+07:00", ms - 123));
        assert!(!instant_equals("2025-02-30T10:00:00Z", 0));
        assert!(seconds_equal(1_735_725_600, ms - 123));
    }

    #[test]
    fn civil_round_trips() {
        for days in [-1, 0, 365, 19_000, 20_454] {
            let (y, m, d) = civil_from_days(days);
            assert_eq!(days_from_civil(y, m, d), days);
        }
        assert_eq!(jakarta(1_735_725_600_000), ((2025, 1, 1), 17 * 60));
    }
}
