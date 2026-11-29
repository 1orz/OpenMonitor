# 3GPP RRC ASN.1 grammar files

| File | Source spec | Extracted via |
|------|-------------|---------------|
| `lte_36331.asn` | 3GPP TS 36.331 V16.4.0 (2021-03) — LTE RRC | `hampi/examples/specs/rrc/RRC-36331.asn` |
| `nr_38331.asn`  | 3GPP TS 38.331 (g50, Rel-16) — NR RRC      | `hampi/examples/specs/rrc/rrc.asn` (parse_spec.py from 38331-g50.docx) |

Both files originate from the [hampi](https://github.com/ystero-dev/hampi) project
(Apache-2.0 OR MIT). 3GPP specifications themselves are publicly distributed
under 3GPP terms — these are mechanical extractions of the ASN.1 module bodies
from the specs, no derivative changes.

The Rust bindings generated from these files at build time (via
`asn1-compiler` in `build.rs`) inherit hampi's dual licence.
