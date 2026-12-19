//! Native data-plane transfer scheduler, streaming downloader, archive unpacker,
//! and pure 5-stage chunk decode pipeline (Fable Stage T / C4 / C5 / 17 §8).
//!
//! All network byte fetching stays in the host via [`ByteFetcher`]; this module
//! owns scheduling, retry/backoff, source failover, HTTP 206 validation, rate
//! limiting, checkpoint persistence, and native decryption/decompression/hashing.

pub mod archive_job;
pub mod chunk_job;
pub mod codec;
pub mod model;
pub mod stream;
#[cfg(test)]
mod tests;
