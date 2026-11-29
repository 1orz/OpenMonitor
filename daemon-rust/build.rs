//! Build-time code generation.
//!
//! 1. Generate `$OUT_DIR/signer_digest.rs` with the SHA-256 digest(s) of the
//!    certificate the OpenMonitor APK is signed with. The daemon only trusts
//!    the app uid after the installed APK's signing block carries this
//!    certificate (see `src/auth.rs`). Source is `OPENMONITOR_SIGNER_SHA256`:
//!    one or more 64-char hex digests (colons allowed) separated by `,` /
//!    whitespace (several only for key rotation), set by the Gradle `cargoBuild*` tasks from the
//!    variant's signing config (see `daemon-rust/build.gradle.kts`). The
//!    digest is public — it is printed by `apksigner verify --print-certs`.
//!
//!    If the env var is absent (plain `cargo test` on a laptop with no
//!    Gradle in the loop) we emit an empty list. The daemon then trusts no
//!    app uid at all (uid 0 / its own uid only) and logs that loudly — the
//!    safe default.
//!
//! 2. Forward `OPENMONITOR_VERSION` / `OPENMONITOR_GIT_COMMIT` so the running
//!    daemon can self-report its build identity in `auth_ok`.
//!
//! 3. On Android targets, emit the usual `rustc-link-lib` hints.
//!
//! 4. Compile 3GPP RRC ASN.1 grammars via Hampi `asn1-compiler`:
//!    - `asn1/lte_36331.asn` (TS 36.331, LTE RRC) → `$OUT_DIR/lte_rrc.rs`
//!    - `asn1/nr_38331.asn`  (TS 38.331, NR  RRC) → `$OUT_DIR/nr_rrc.rs`
//!    These two specs share top-level type names so each lands in its own
//!    output file, included as a distinct module from `diag_rrc::asn1`.

use std::io::Write;
use std::path::PathBuf;

use asn1_compiler::{
    generator::{Codec, Derive, Visibility},
    Asn1Compiler,
};

fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "android" {
        // Kept for future use (e.g. if we re-link ASharedMemory_create);
        // harmless if unused.
        println!("cargo:rustc-link-lib=android");
    }

    generate_signer_digests();
    forward_version_info();
    compile_rrc_grammars();

    println!("cargo:rerun-if-env-changed=OPENMONITOR_SIGNER_SHA256");
    println!("cargo:rerun-if-env-changed=OPENMONITOR_VERSION");
    println!("cargo:rerun-if-env-changed=OPENMONITOR_GIT_COMMIT");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=asn1/lte_36331.asn");
    println!("cargo:rerun-if-changed=asn1/nr_38331.asn");
}

/// Compile both LTE and NR RRC ASN.1 grammars into separate Rust modules.
/// Generated types derive `serde::Serialize` so the runtime walker in
/// `diag_rrc::asn1::ie_tree` can flatten any decoded message into a
/// `Vec<DecodedIe>` tree without per-message hand coding.
fn compile_rrc_grammars() {
    compile_one("asn1/lte_36331.asn", "lte_rrc.rs");
    compile_one("asn1/nr_38331.asn", "nr_rrc.rs");
}

fn compile_one(asn_path: &str, out_file: &str) {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let input = manifest.join(asn_path);
    let out = PathBuf::from(std::env::var("OUT_DIR").unwrap()).join(out_file);
    let out_str = out.to_str().expect("OUT_DIR utf-8");

    let mut compiler = Asn1Compiler::new(
        out_str,
        &Visibility::Public,
        vec![Codec::Uper],
        vec![
            Derive::Debug,
            Derive::PartialEq,
            Derive::Serialize,
            Derive::Deserialize,
        ],
    );
    compiler
        .compile_files(&[input.clone()])
        .unwrap_or_else(|e| panic!("compile {}: {e:?}", input.display()));
}

/// Forward `OPENMONITOR_VERSION` / `OPENMONITOR_GIT_COMMIT` from Gradle into
/// `env!()`-readable compile-time constants. When built outside Gradle (plain
/// `cargo check`) we fall back to the crate version and a "dev" marker so the
/// code still compiles.
fn forward_version_info() {
    let version = std::env::var("OPENMONITOR_VERSION")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| env!("CARGO_PKG_VERSION").to_string());
    let commit = std::env::var("OPENMONITOR_GIT_COMMIT")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "dev".to_string());
    println!("cargo:rustc-env=OPENMONITOR_BUILD_VERSION={version}");
    println!("cargo:rustc-env=OPENMONITOR_BUILD_COMMIT={commit}");
}

fn generate_signer_digests() {
    let digests: Vec<[u8; 32]> = match std::env::var("OPENMONITOR_SIGNER_SHA256") {
        Ok(list) => list
            .split(|c: char| c == ',' || c.is_whitespace())
            .filter(|s| !s.is_empty())
            .map(|s| {
                // Tolerate keytool's `AB:CD:..` form.
                parse_digest_hex(&s.replace(':', ""))
                    .unwrap_or_else(|e| panic!("OPENMONITOR_SIGNER_SHA256 invalid ({s}): {e}"))
            })
            .collect(),
        Err(_) => Vec::new(),
    };
    if digests.is_empty() {
        println!(
            "cargo:warning=OPENMONITOR_SIGNER_SHA256 not set: this daemon will not trust the \
             OpenMonitor app (only uid 0 / its own uid may connect)"
        );
    }

    let out_dir = std::env::var_os("OUT_DIR").expect("OUT_DIR not set");
    let out_path = std::path::Path::new(&out_dir).join("signer_digest.rs");
    let mut f = std::fs::File::create(&out_path)
        .unwrap_or_else(|e| panic!("write {}: {e}", out_path.display()));

    writeln!(f, "// Auto-generated by build.rs — do not edit.").unwrap();
    writeln!(f, "pub const EXPECTED_SIGNERS: &[[u8; 32]] = &[").unwrap();
    for d in &digests {
        write!(f, "    [").unwrap();
        for b in d {
            write!(f, "0x{:02x}, ", b).unwrap();
        }
        writeln!(f, "],").unwrap();
    }
    writeln!(f, "];").unwrap();
}

fn parse_digest_hex(hex: &str) -> Result<[u8; 32], String> {
    let hex = hex.trim().as_bytes();
    if hex.len() != 64 {
        return Err(format!("expected 64 hex chars, got {}", hex.len()));
    }
    let nibble = |c: u8| (c as char).to_digit(16).map(|d| d as u8);
    let mut out = [0u8; 32];
    for (i, pair) in hex.chunks_exact(2).enumerate() {
        match (nibble(pair[0]), nibble(pair[1])) {
            (Some(h), Some(l)) => out[i] = (h << 4) | l,
            _ => return Err(format!("non-hex byte at position {}", i * 2)),
        }
    }
    Ok(out)
}
