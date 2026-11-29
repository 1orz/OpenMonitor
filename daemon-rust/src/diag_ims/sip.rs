//! SIP message parsing: start-line, headers, and body extraction.
//!
//! Implements just enough of RFC 3261 for our offline log decoder:
//!   * one start-line (request or status-line)
//!   * a list of folded header field-name/value pairs preserved in order,
//!     with duplicates retained (Via, Route, Contact … all repeat)
//!   * the message body (everything after the CRLFCRLF boundary)
//!
//! No socket I/O, no Transaction layer, no parsing of header values beyond
//! splitting them on the first colon.

use serde::{Deserialize, Serialize};

/// One SIP header in field-name order. Duplicates are preserved as
/// independent entries — `Via:` legitimately repeats per RFC 3261 § 7.3.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SipHeader {
    pub name: String,
    pub value: String,
}

/// Parsed SIP message: start-line + headers + raw body bytes.
#[derive(Debug, Clone)]
pub struct ParsedSip<'a> {
    pub start_line: &'a str,
    pub headers: Vec<SipHeader>,
    pub body: &'a str,
}

/// Split a SIP message into (start-line, headers, body).
///
/// `text` should be the message with LF line endings (the caller normalises
/// CRLF→LF). Folded header continuations (a line starting with WSP) are
/// joined onto the previous header value with a single space.
///
/// Returns `None` if the start-line is missing.
pub fn parse_message(text: &str) -> Option<ParsedSip<'_>> {
    let mut iter = text.splitn(2, '\n');
    let start_line = iter.next()?.trim_end_matches('\r');
    if start_line.is_empty() {
        return None;
    }
    let rest = iter.next().unwrap_or("");

    // Find the header/body boundary: empty line ("\n\n" since we normalise).
    // SIP technically requires CRLFCRLF, but we already collapsed it.
    let (header_block, body) = match rest.find("\n\n") {
        Some(idx) => (&rest[..idx], &rest[idx + 2..]),
        None => match rest.find("\n\r\n") {
            Some(idx) => (&rest[..idx], &rest[idx + 3..]),
            None => (rest, ""),
        },
    };

    let headers = parse_headers(header_block);
    Some(ParsedSip {
        start_line,
        headers,
        body,
    })
}

/// Parse a header block (no leading start-line) into ordered `SipHeader`s.
///
/// Implements RFC 3261 § 7.3.1 line folding: a line whose first character is
/// SP or HTAB is a continuation of the previous header value.
fn parse_headers(block: &str) -> Vec<SipHeader> {
    let mut headers: Vec<SipHeader> = Vec::new();
    for raw_line in block.split('\n') {
        // Strip trailing CR (from CRLF) — caller normally normalises CRLF→LF
        // but we re-check defensively.
        let line = raw_line.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }
        let first = line.as_bytes()[0];
        if (first == b' ' || first == b'\t') && !headers.is_empty() {
            // Folded continuation — append to previous value with one space.
            let last = headers.last_mut().unwrap();
            let trimmed = line.trim_start();
            if !trimmed.is_empty() {
                last.value.push(' ');
                last.value.push_str(trimmed);
            }
            continue;
        }
        // Skip lines without a colon (malformed); don't panic.
        let colon = match line.find(':') {
            Some(i) => i,
            None => continue,
        };
        let name = line[..colon].trim().to_string();
        if name.is_empty() {
            continue;
        }
        let value = line[colon + 1..].trim().to_string();
        headers.push(SipHeader { name, value });
    }
    headers
}

/// Case-insensitive header value lookup, returning the first match.
pub fn header_value<'a>(headers: &'a [SipHeader], name: &str) -> Option<&'a str> {
    headers
        .iter()
        .find(|h| h.name.eq_ignore_ascii_case(name))
        .map(|h| h.value.as_str())
}

/// Return just the media-type token from a Content-Type value, stripping
/// any `; charset=…; boundary=…` parameters.
pub fn content_type_main(value: &str) -> &str {
    value.split(';').next().unwrap_or(value).trim()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn folded_header_is_joined() {
        let text = "INVITE sip:bob@example SIP/2.0\nSubject: this is\n a folded\n\tline\nVia: x\n\nbody";
        let parsed = parse_message(text).unwrap();
        assert_eq!(parsed.start_line, "INVITE sip:bob@example SIP/2.0");
        let subj = header_value(&parsed.headers, "Subject").unwrap();
        assert_eq!(subj, "this is a folded line");
        assert_eq!(parsed.body, "body");
    }

    #[test]
    fn duplicate_via_kept() {
        let text = "SIP/2.0 200 OK\nVia: SIP/2.0/UDP 1.1.1.1\nVia: SIP/2.0/UDP 2.2.2.2\n\n";
        let parsed = parse_message(text).unwrap();
        let via_count = parsed
            .headers
            .iter()
            .filter(|h| h.name.eq_ignore_ascii_case("Via"))
            .count();
        assert_eq!(via_count, 2);
    }

    #[test]
    fn content_type_strips_parameters() {
        assert_eq!(content_type_main("application/sdp"), "application/sdp");
        assert_eq!(
            content_type_main("multipart/related; boundary=xxx; type=\"application/sdp\""),
            "multipart/related"
        );
    }
}
