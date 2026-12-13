//! Kotlin's string helpers, so text rules match the phone character for character.

/// `Char.isWhitespace()`: Unicode whitespace plus Java's information separators.
fn is_whitespace(c: char) -> bool {
    c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c)
}

pub fn is_blank(text: &str) -> bool {
    text.chars().all(is_whitespace)
}

pub fn trim(text: &str) -> &str {
    text.trim_matches(is_whitespace)
}

/// `ifBlank { fallback }`.
pub fn or_if_blank(text: String, fallback: impl FnOnce() -> String) -> String {
    if is_blank(&text) {
        fallback()
    } else {
        text
    }
}

/// `lowercase(Locale.ROOT)`.
pub fn lower(text: &str) -> String {
    text.to_lowercase()
}

fn simple(mut mapped: impl Iterator<Item = char>, original: char) -> char {
    match (mapped.next(), mapped.next()) {
        (Some(c), None) => c,
        _ => original,
    }
}

/// `Char.equals(other, ignoreCase = true)`.
fn same_letter(a: char, b: char) -> bool {
    if a == b {
        return true;
    }
    let (ua, ub) = (simple(a.to_uppercase(), a), simple(b.to_uppercase(), b));
    ua == ub || simple(ua.to_lowercase(), ua) == simple(ub.to_lowercase(), ub)
}

fn region_matches(haystack: &[char], at: usize, needle: &[char]) -> bool {
    at + needle.len() <= haystack.len()
        && needle
            .iter()
            .enumerate()
            .all(|(i, c)| same_letter(haystack[at + i], *c))
}

pub fn contains_ignore_case(haystack: &str, needle: &str) -> bool {
    let h: Vec<char> = haystack.chars().collect();
    let n: Vec<char> = needle.chars().collect();
    if n.is_empty() {
        return true;
    }
    (0..h.len()).any(|at| region_matches(&h, at, &n))
}

pub fn starts_with_ignore_case(text: &str, prefix: &str) -> bool {
    let t: Vec<char> = text.chars().collect();
    let p: Vec<char> = prefix.chars().collect();
    region_matches(&t, 0, &p)
}

pub fn ends_with_ignore_case(text: &str, suffix: &str) -> bool {
    let t: Vec<char> = text.chars().collect();
    let s: Vec<char> = suffix.chars().collect();
    s.len() <= t.len() && region_matches(&t, t.len() - s.len(), &s)
}

pub fn equals_ignore_case(a: &str, b: &str) -> bool {
    a.chars().count() == b.chars().count()
        && a.chars().zip(b.chars()).all(|(x, y)| same_letter(x, y))
}

/// `substringAfter(delimiter)`: the whole text when the delimiter is missing.
pub fn after<'a>(text: &'a str, delimiter: &str) -> &'a str {
    text.split_once(delimiter).map_or(text, |(_, rest)| rest)
}

/// `substringBefore(delimiter)`: the whole text when the delimiter is missing.
pub fn before<'a>(text: &'a str, delimiter: &str) -> &'a str {
    text.split_once(delimiter).map_or(text, |(head, _)| head)
}

/// `dropLast(n)` on characters.
pub fn drop_last(text: &str, n: usize) -> String {
    let count = text.chars().count();
    text.chars().take(count.saturating_sub(n)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ignore_case_matches_kotlin() {
        assert!(contains_ignore_case("Bank REFUND 12", "refund"));
        assert!(ends_with_ignore_case("PSD02-r", "-R"));
        assert!(starts_with_ignore_case(
            "pocket transfer: A to B",
            "Pocket Transfer:"
        ));
        assert!(!contains_ignore_case("ref", "refund"));
        assert!(equals_ignore_case("psd02", "PSD02"));
    }

    #[test]
    fn substrings_match_kotlin() {
        assert_eq!(after("jago:123:x", ":"), "123:x");
        assert_eq!(after("plain", ":"), "plain");
        assert_eq!(before("JAGO:1", ":"), "JAGO");
        assert_eq!(drop_last("PSD02-R", 2), "PSD02");
        assert!(is_blank(" \u{a0}\t") && !is_blank(" a "));
    }
}
