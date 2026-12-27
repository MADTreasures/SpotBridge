//! SpotBridge native core.
//!
//! A thin layer on top of [librespot](https://github.com/librespot-org/librespot):
//! login (code pairing or Spotify Connect discovery), playback as a Spotify Connect
//! device, and a small request API for browsing the user's library.
//!
//! The only network peers are Spotify's own servers (plus the local network for the
//! optional Spotify Connect discovery).

mod browse;
pub mod engine;

#[cfg(target_os = "android")]
mod android;
