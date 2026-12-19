//! Stage P sandboxed WebAssembly plugin runtime (`wasmi 2.0.6` + Protobuf v3).
//!
//! Implements Fable §§3.7–3.10 and P1/P2/P5:
//! - Single-function, zero-import guest Wasm ABI (`PluginEvent` -> `PluginEffectBatch`).
//! - Browser credential model: secrets scoped by `(plugin_id, publisher_public_key_hex)`
//!   in the host vault; secret HTTP headers injected by the host only on `secret_domains`,
//!   so OAuth/API-key plugins never observe raw secret bytes.
//! - Domain allowlist enforced on every HTTP request and transfer source.
//! - Pre-persisted `op_id` operation journal (`ops.json`) before invoking plugin install.
//! - Deterministic transcript recording and offline replay.

pub mod manifest;
pub mod runtime;
pub mod sandbox;
pub mod storage;
#[cfg(test)]
mod tests;
