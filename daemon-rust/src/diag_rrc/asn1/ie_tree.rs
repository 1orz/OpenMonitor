//! Serde-driven walker: convert any `serde::Serialize` value (a Hampi-decoded
//! RRC message tree) into the runtime `Vec<DecodedIe>` shape that the IPC
//! layer / Android UI / IPC consumers already understand.
//!
//! The conversion is **structural** (no per-type knowledge needed) so the
//! same walker handles every one of the ~600 ASN.1 types Hampi generates.
//! It works by routing through `serde_json::Value`:
//!
//! 1. `value = serde_json::to_value(decoded_rrc_message)`
//! 2. recurse: each `Object` field, each `Array` entry, each enum variant
//!    becomes a `DecodedIe` node with its parent field/variant name.
//!
//! ## CHOICE / enum rendering
//!
//! Serde's default external-tag enum repr maps `Variant(payload)` to a
//! single-key JSON object `{"Variant": payload}`. We special-case that:
//! the variant name surfaces as a `Named { code: 0, name: variant }` IE,
//! with the variant's payload IEs nested underneath via `List`. This is
//! exactly how 3GPP RRC CHOICE selectors look in a Wireshark tree.
//!
//! ## Why JSON
//!
//! `serde_json::Value` is the only Rust serde sink that round-trips arbitrary
//! shapes without requiring a `Deserialize` impl on our side; alternatives
//! (custom `Serializer`) would mean writing ~30 trait methods and re-deriving
//! enum repr handling. JSON is throwaway — we never store it, the only
//! consumer is this 1-pass walker. Numeric loss isn't a concern because
//! 3GPP RRC integers fit in `i64`.
//!
//! ## BIT STRING
//!
//! Hampi emits `bitvec::BitVec<u8, Msb0>` for `BIT STRING`. With
//! `bitvec/serde` enabled (see `Cargo.toml`), BitVec serializes as a JSON
//! object — we render it as a hex string for readability.

use serde::Serialize;
use serde_json::Value;

use crate::decoded_ie::{DecodedIe, IeValue};

/// Top-level entry: decode → walker → `Vec<DecodedIe>`.
///
/// On serialization failure (which shouldn't happen for `#[derive(Serialize)]`
/// types), returns a single hex-passthrough IE so the UI still shows something.
pub fn message_to_ies<T: Serialize>(parent_name: &str, msg: &T, raw_pdu: &[u8]) -> Vec<DecodedIe> {
    match serde_json::to_value(msg) {
        Ok(value) => {
            let children = value_children(&value);
            vec![DecodedIe {
                iei: None,
                name: parent_name.to_string(),
                value: if children.is_empty() {
                    leaf_value(&value)
                } else {
                    IeValue::List { entries: children }
                },
                raw_hex: crate::decoded_ie::hex(raw_pdu),
            }]
        }
        Err(e) => {
            log::warn!("ie_tree: serde failed for {parent_name}: {e}");
            vec![DecodedIe {
                iei: None,
                name: format!("{parent_name} (serialize failed)"),
                value: IeValue::Unknown,
                raw_hex: crate::decoded_ie::hex(raw_pdu),
            }]
        }
    }
}

/// Recurse over a `Value`, emitting one `DecodedIe` per child (object field,
/// array entry, or enum variant).
fn value_children(v: &Value) -> Vec<DecodedIe> {
    match v {
        Value::Object(map) => {
            // Externally-tagged enum variant: `{"Variant": payload}`. We
            // expose the variant name + recurse into the payload.
            if let Some((key, val)) = single_key_object(map) {
                if is_enum_variant_name(key) {
                    let child_ies = value_children(val);
                    let leaf = leaf_value(val);
                    let inner = if child_ies.is_empty() {
                        leaf
                    } else {
                        IeValue::List { entries: child_ies }
                    };
                    return vec![DecodedIe {
                        iei: None,
                        name: key.clone(),
                        value: inner,
                        raw_hex: String::new(),
                    }];
                }
            }
            map.iter()
                .map(|(k, vv)| field_to_ie(k, vv))
                .collect()
        }
        Value::Array(arr) => arr
            .iter()
            .enumerate()
            .map(|(i, vv)| field_to_ie(&format!("[{i}]"), vv))
            .collect(),
        _ => Vec::new(),
    }
}

fn field_to_ie(name: &str, v: &Value) -> DecodedIe {
    let children = value_children(v);
    let value = if children.is_empty() {
        leaf_value(v)
    } else {
        IeValue::List { entries: children }
    };
    DecodedIe {
        iei: None,
        name: name.to_string(),
        value,
        raw_hex: String::new(),
    }
}

fn single_key_object(
    map: &serde_json::Map<String, Value>,
) -> Option<(&String, &Value)> {
    if map.len() == 1 {
        map.iter().next()
    } else {
        None
    }
}

/// Heuristic: serde external-tag enum variant names produced by hampi follow
/// CamelCase (`C1`, `RrcConnectionReconfiguration`). Struct field names
/// produced by hampi follow `snake_case_with_suffixes_r16`. We treat any
/// key starting with an uppercase ASCII letter as a variant.
fn is_enum_variant_name(key: &str) -> bool {
    key.chars().next().map_or(false, |c| c.is_ascii_uppercase())
}

fn leaf_value(v: &Value) -> IeValue {
    match v {
        Value::Null => IeValue::Unknown,
        Value::Bool(b) => IeValue::Text { value: b.to_string() },
        Value::String(s) => IeValue::Text { value: s.clone() },
        Value::Number(n) => {
            if let Some(u) = n.as_u64() {
                if u <= u8::MAX as u64 {
                    IeValue::U8 { value: u as u8 }
                } else if u <= u16::MAX as u64 {
                    IeValue::U16 { value: u as u16 }
                } else if u <= u32::MAX as u64 {
                    IeValue::U32 { value: u as u32 }
                } else {
                    IeValue::Text { value: u.to_string() }
                }
            } else if let Some(i) = n.as_i64() {
                IeValue::Text { value: i.to_string() }
            } else if let Some(f) = n.as_f64() {
                IeValue::Text { value: f.to_string() }
            } else {
                IeValue::Text { value: n.to_string() }
            }
        }
        // Containers were already drained into children — if we got here it
        // means an empty container.
        Value::Object(_) | Value::Array(_) => IeValue::Unknown,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Serialize;

    #[derive(Serialize)]
    struct Inner {
        a: u8,
        b: String,
    }

    #[derive(Serialize)]
    struct Wrap {
        inner: Inner,
        list: Vec<u32>,
    }

    #[test]
    fn struct_walker_produces_field_ies() {
        let w = Wrap {
            inner: Inner { a: 7, b: "hello".into() },
            list: vec![10, 20],
        };
        let ies = message_to_ies("Wrap", &w, &[0xAA, 0xBB]);
        assert_eq!(ies.len(), 1);
        assert_eq!(ies[0].name, "Wrap");
        let entries = match &ies[0].value {
            IeValue::List { entries } => entries,
            _ => panic!("expected List"),
        };
        let names: Vec<_> = entries.iter().map(|e| e.name.as_str()).collect();
        assert!(names.contains(&"inner"));
        assert!(names.contains(&"list"));
    }

    // serde-shape fixtures for the IE walker; not every variant is exercised.
    #[allow(dead_code)]
    #[derive(Serialize)]
    #[serde(tag = "kind", rename_all = "PascalCase")]
    enum Tagged {
        Variant1 { x: u8 },
        Variant2(u32),
    }

    /// Externally-tagged enums (hampi's default) — verify single-key object
    /// path produces the variant name as the IE name.
    #[allow(dead_code)]
    #[derive(Serialize)]
    enum ExternallyTagged {
        Apple(u8),
        Banana { ripe: bool },
    }

    #[test]
    fn enum_variant_surfaces_as_ie_name() {
        let apple = ExternallyTagged::Apple(42);
        let ies = message_to_ies("Fruit", &apple, &[]);
        // Walker hits {"Apple": 42} → produces an IE named "Apple" with a
        // leaf u8 value.
        let entries = match &ies[0].value {
            IeValue::List { entries } => entries.clone(),
            other => panic!("expected List, got {other:?}"),
        };
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "Apple");
        assert!(matches!(entries[0].value, IeValue::U8 { value: 42 }));
    }
}
