//! JSON read the way Android's `org.json` reads it. Payload rules were written against its quirks
//! (`optString` on null gives "null", numbers coerce from strings, '/' is escaped), so results only match
//! the phone when these match too.

use std::cmp::Ordering;
use std::fmt::Write;

use serde_json::{Map, Number, Value};

pub type Obj = Map<String, Value>;

/// `JSONObject(text)`; anything but an object is unreadable.
pub fn parse_object(text: &str) -> Option<Obj> {
    match serde_json::from_str(text) {
        Ok(Value::Object(object)) => Some(object),
        _ => None,
    }
}

enum Num {
    Int(i64),
    Float(f64),
}

/// Integers that fit a Java long stay integers; larger ones become doubles, as Android parses them.
fn num(n: &Number) -> Num {
    match n.as_i64() {
        Some(i) => Num::Int(i),
        None => Num::Float(n.as_f64().unwrap_or(f64::NAN)),
    }
}

/// Java's `(long) d`: saturating, NaN is 0. Rust's `as` cast does exactly this.
fn d2l(d: f64) -> i64 {
    d as i64
}

/// `Double.toString`.
pub fn java_double(d: f64) -> String {
    if d.is_nan() {
        return "NaN".into();
    }
    if d.is_infinite() {
        return if d > 0.0 { "Infinity" } else { "-Infinity" }.into();
    }
    if d == 0.0 {
        return if d.is_sign_negative() { "-0.0" } else { "0.0" }.into();
    }
    let sign = if d < 0.0 { "-" } else { "" };
    let abs = d.abs();
    let sci = format!("{abs:e}");
    let (mantissa, exponent) = sci.split_once('e').unwrap_or((&sci, "0"));
    let exponent: i32 = exponent.parse().unwrap_or(0);
    let digits: String = mantissa.chars().filter(|c| *c != '.').collect();
    if (1e-3..1e7).contains(&abs) {
        let point = exponent + 1;
        let plain = if point <= 0 {
            format!("0.{}{digits}", "0".repeat((-point) as usize))
        } else if point as usize >= digits.len() {
            format!("{digits}{}.0", "0".repeat(point as usize - digits.len()))
        } else {
            format!(
                "{}.{}",
                &digits[..point as usize],
                &digits[point as usize..]
            )
        };
        format!("{sign}{plain}")
    } else {
        let fraction = if digits.len() > 1 { &digits[1..] } else { "0" };
        format!("{sign}{}.{fraction}E{exponent}", &digits[..1])
    }
}

/// `String.valueOf(number)` for what Android's parser produced.
fn java_number(n: &Number) -> String {
    match num(n) {
        Num::Int(i) => i.to_string(),
        Num::Float(d) => java_double(d),
    }
}

/// `JSONObject.numberToString`, used when an object is written out.
fn android_number(n: &Number) -> String {
    match num(n) {
        Num::Int(i) => i.to_string(),
        Num::Float(d) => {
            if d == 0.0 && d.is_sign_negative() {
                return "-0".into();
            }
            let l = d2l(d);
            if d == l as f64 {
                l.to_string()
            } else {
                java_double(d)
            }
        }
    }
}

/// `JSONObject.quote`: escapes '/' and control characters, nothing else.
pub fn quote(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 2);
    quote_into(&mut out, text);
    out
}

fn quote_into(out: &mut String, text: &str) {
    out.push('"');
    for c in text.chars() {
        match c {
            '"' | '\\' | '/' => {
                out.push('\\');
                out.push(c);
            }
            '\t' => out.push_str("\\t"),
            '\u{8}' => out.push_str("\\b"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\u{c}' => out.push_str("\\f"),
            c if (c as u32) <= 0x1f => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

/// `JSONObject.toString()` / `JSONArray.toString()`.
pub fn write(value: &Value) -> String {
    let mut out = String::new();
    write_into(&mut out, value);
    out
}

pub fn write_object(object: &Obj) -> String {
    let mut out = String::new();
    write_object_into(&mut out, object);
    out
}

fn write_object_into(out: &mut String, object: &Obj) {
    out.push('{');
    for (i, (key, value)) in object.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        quote_into(out, key);
        out.push(':');
        write_into(out, value);
    }
    out.push('}');
}

fn write_into(out: &mut String, value: &Value) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => out.push_str(&android_number(n)),
        Value::String(s) => quote_into(out, s),
        Value::Array(items) => {
            out.push('[');
            for (i, item) in items.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_into(out, item);
            }
            out.push(']');
        }
        Value::Object(object) => write_object_into(out, object),
    }
}

/// `String.valueOf(value)` as Android's `JSON.toString` gives it.
pub fn value_string(value: &Value) -> String {
    match value {
        Value::Null => "null".into(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => java_number(n),
        Value::String(s) => s.clone(),
        other => write(other),
    }
}

/// `optString(name)`: missing is "", JSON null is "null".
pub fn opt_string(object: &Obj, name: &str) -> String {
    object.get(name).map(value_string).unwrap_or_default()
}

/// `getString(name)`: any present value, JSON null included, has a string form.
pub fn get_string(object: &Obj, name: &str) -> Option<String> {
    object.get(name).map(value_string)
}

/// `isNull(name)`: missing or JSON null.
pub fn is_null(object: &Obj, name: &str) -> bool {
    matches!(object.get(name), None | Some(Value::Null))
}

fn to_bool(value: &Value) -> Option<bool> {
    match value {
        Value::Bool(b) => Some(*b),
        Value::String(s) if s.eq_ignore_ascii_case("true") => Some(true),
        Value::String(s) if s.eq_ignore_ascii_case("false") => Some(false),
        _ => None,
    }
}

pub fn opt_bool(object: &Obj, name: &str) -> bool {
    object.get(name).and_then(to_bool).unwrap_or(false)
}

pub fn get_bool(object: &Obj, name: &str) -> Option<bool> {
    object.get(name).and_then(to_bool)
}

/// `Double.parseDouble`, close enough for the values payloads carry.
fn java_parse_double(text: &str) -> Option<f64> {
    let t = text.trim_matches(|c: char| c <= ' ');
    let unsigned = t.strip_prefix(['+', '-']).unwrap_or(t);
    if unsigned == "NaN" {
        return Some(f64::NAN);
    }
    if unsigned == "Infinity" {
        return Some(if t.starts_with('-') {
            f64::NEG_INFINITY
        } else {
            f64::INFINITY
        });
    }
    let t = t.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(t);
    if t.is_empty()
        || !t
            .chars()
            .all(|c| c.is_ascii_digit() || matches!(c, '+' | '-' | '.' | 'e' | 'E'))
    {
        return None;
    }
    t.parse().ok()
}

fn to_long(value: &Value) -> Option<i64> {
    match value {
        Value::Number(n) => Some(match num(n) {
            Num::Int(i) => i,
            Num::Float(d) => d2l(d),
        }),
        Value::String(s) => java_parse_double(s).map(d2l),
        _ => None,
    }
}

pub fn opt_long(object: &Obj, name: &str, fallback: i64) -> i64 {
    object.get(name).and_then(to_long).unwrap_or(fallback)
}

pub fn get_long(object: &Obj, name: &str) -> Option<i64> {
    object.get(name).and_then(to_long)
}

/// `optInt(name)`: longs keep their low 32 bits, doubles saturate.
pub fn opt_int(object: &Obj, name: &str) -> i32 {
    match object.get(name) {
        Some(Value::Number(n)) => match num(n) {
            Num::Int(i) => i as i32,
            Num::Float(d) => d as i32,
        },
        Some(Value::String(s)) => java_parse_double(s).map(|d| d as i32).unwrap_or(0),
        _ => 0,
    }
}

pub fn opt_object<'a>(object: &'a Obj, name: &str) -> Option<&'a Obj> {
    match object.get(name) {
        Some(Value::Object(o)) => Some(o),
        _ => None,
    }
}

pub fn opt_array<'a>(object: &'a Obj, name: &str) -> Option<&'a Vec<Value>> {
    match object.get(name) {
        Some(Value::Array(a)) => Some(a),
        _ => None,
    }
}

/// A `BigDecimal`: `digits × 10^exponent`, so no size limit can change an answer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Decimal {
    negative: bool,
    /// No leading zeros; empty means zero.
    digits: String,
    exponent: i64,
}

impl Decimal {
    /// `BigDecimal(String)`.
    pub fn parse(text: &str) -> Option<Decimal> {
        let (negative, rest) = match text.as_bytes().first()? {
            b'-' => (true, &text[1..]),
            b'+' => (false, &text[1..]),
            _ => (false, text),
        };
        let (significand, exponent) = match rest.find(['e', 'E']) {
            Some(i) => {
                let e = &rest[i + 1..];
                let digits = e.strip_prefix(['+', '-']).unwrap_or(e);
                if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                (&rest[..i], e.parse::<i64>().ok()?)
            }
            None => (rest, 0),
        };
        let (whole, fraction) = significand.split_once('.').unwrap_or((significand, ""));
        if whole.is_empty() && fraction.is_empty() {
            return None;
        }
        if !whole
            .bytes()
            .chain(fraction.bytes())
            .all(|b| b.is_ascii_digit())
        {
            return None;
        }
        let all = format!("{whole}{fraction}");
        let digits = all.trim_start_matches('0').to_string();
        let exponent = exponent - fraction.len() as i64;
        Some(Decimal {
            negative: negative && !digits.is_empty(),
            digits,
            exponent,
        })
    }

    /// `value.toString().toBigDecimal()` for any JSON value.
    pub fn of(value: &Value) -> Option<Decimal> {
        Decimal::parse(&value_string(value))
    }

    pub fn shift(mut self, places: i64) -> Decimal {
        self.exponent += places;
        self
    }

    fn stripped(&self) -> Decimal {
        if self.digits.is_empty() {
            return Decimal {
                negative: false,
                digits: String::new(),
                exponent: 0,
            };
        }
        let trimmed = self.digits.trim_end_matches('0');
        Decimal {
            negative: self.negative,
            digits: trimmed.to_string(),
            exponent: self.exponent + (self.digits.len() - trimmed.len()) as i64,
        }
    }

    /// `longValueExact()`.
    pub fn long_exact(&self) -> Option<i64> {
        let s = self.stripped();
        if s.digits.is_empty() {
            return Some(0);
        }
        if s.exponent < 0 || s.digits.len() as i64 + s.exponent > 19 {
            return None;
        }
        let text = format!(
            "{}{}{}",
            if s.negative { "-" } else { "" },
            s.digits,
            "0".repeat(s.exponent as usize)
        );
        text.parse().ok()
    }

    /// `stripTrailingZeros().toPlainString()`.
    pub fn plain(&self) -> String {
        let s = self.stripped();
        if s.digits.is_empty() {
            return "0".into();
        }
        let sign = if s.negative { "-" } else { "" };
        if s.exponent >= 0 {
            return format!("{sign}{}{}", s.digits, "0".repeat(s.exponent as usize));
        }
        let scale = (-s.exponent) as usize;
        if s.digits.len() > scale {
            let point = s.digits.len() - scale;
            format!("{sign}{}.{}", &s.digits[..point], &s.digits[point..])
        } else {
            format!("{sign}0.{}{}", "0".repeat(scale - s.digits.len()), s.digits)
        }
    }
}

/// Kotlin's `String.compareTo`: UTF-16 code units, which differs from byte order above the BMP.
pub fn compare_utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

fn canonical_with(value: &Value, out: &mut String, number: fn(&Number) -> String) {
    match value {
        Value::Object(object) => {
            let mut keys: Vec<&String> = object.keys().collect();
            keys.sort_by(|a, b| compare_utf16(a, b));
            out.push('{');
            for (i, key) in keys.into_iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                quote_into(out, key);
                out.push(':');
                canonical_with(&object[key], out, number);
            }
            out.push('}');
        }
        Value::Array(items) => {
            out.push('[');
            for (i, item) in items.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                canonical_with(item, out, number);
            }
            out.push(']');
        }
        Value::String(s) => quote_into(out, s),
        Value::Number(n) => out.push_str(&number(n)),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Null => out.push_str("null"),
    }
}

/// `CategoryContext.canonical`: sorted keys, numbers as Java prints them.
pub fn canonical(value: &Value) -> String {
    let mut out = String::new();
    canonical_with(value, &mut out, java_number);
    out
}

/// `ProviderObservations.canonical`: like [canonical], but numbers as plain decimals.
pub fn canonical_decimal(value: &Value) -> String {
    let mut out = String::new();
    canonical_with(value, &mut out, |n| {
        Decimal::parse(&java_number(n))
            .map(|d| d.plain())
            .unwrap_or_default()
    });
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn doubles_print_like_java() {
        assert_eq!(java_double(5.0), "5.0");
        assert_eq!(java_double(1.5e7), "1.5E7");
        assert_eq!(java_double(1e-5), "1.0E-5");
        assert_eq!(java_double(0.001), "0.001");
        assert_eq!(java_double(123.45), "123.45");
        assert_eq!(java_double(-2500000.5), "-2500000.5");
    }

    #[test]
    fn objects_write_like_android() {
        let value = json!({"a": "x/y", "b": 5.0, "c": 1.5, "d": null, "e": [true, "\u{1}"]});
        assert_eq!(
            write(&value),
            r#"{"a":"x\/y","b":5,"c":1.5,"d":null,"e":[true,"\u0001"]}"#
        );
    }

    #[test]
    fn accessors_follow_android() {
        let object =
            parse_object(r#"{"n":null,"i":7,"f":7.0,"s":"12.9","t":"TRUE","o":{"k":1}}"#).unwrap();
        assert_eq!(opt_string(&object, "n"), "null");
        assert_eq!(opt_string(&object, "missing"), "");
        assert_eq!(opt_string(&object, "f"), "7.0");
        assert_eq!(opt_string(&object, "o"), r#"{"k":1}"#);
        assert_eq!(opt_long(&object, "s", -1), 12);
        assert!(opt_bool(&object, "t"));
        assert!(is_null(&object, "n") && is_null(&object, "missing") && !is_null(&object, "i"));
    }

    #[test]
    fn decimals_match_big_decimal() {
        assert_eq!(
            Decimal::parse("1500000000").unwrap().shift(-3).long_exact(),
            Some(1_500_000)
        );
        assert_eq!(Decimal::parse("1500").unwrap().shift(-3).long_exact(), None);
        assert_eq!(
            Decimal::parse("12.50").unwrap().shift(2).long_exact(),
            Some(1250)
        );
        assert_eq!(Decimal::parse("1.0E7").unwrap().plain(), "10000000");
        assert_eq!(Decimal::parse("0.0100").unwrap().plain(), "0.01");
        assert_eq!(Decimal::parse("-0.0").unwrap().plain(), "0");
        assert!(
            Decimal::parse("null").is_none()
                && Decimal::parse("1e").is_none()
                && Decimal::parse(".").is_none()
        );
    }
}
