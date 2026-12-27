//! Desktop test harness: runs the same engine as the Android app, printing events.
//!
//!     cargo run --example host -- <state-dir>
//!
//! Commands on stdin: play | pause | next | prev | logout | quit
//!                    load <json> | req <kind> [arg] | tone | keys
//!
//! Built for armv7-linux-androideabi it also runs under qemu-user against the system
//! libraries of an old Android version (see README), which is how the ARM build is tested.

use std::{
    io::BufRead,
    sync::atomic::{AtomicI32, Ordering},
    time::Duration,
};

use spotbridge::engine::{Cmd, Config, Engine, Host};

struct PrintHost;

impl Host for PrintHost {
    fn event(&self, json: &str) {
        println!("EVENT {json}");
    }
    fn result(&self, id: i32, ok: bool, data: &[u8]) {
        let text = String::from_utf8_lossy(&data[..data.len().min(2000)]);
        println!("RESULT {id} ok={ok} len={} {text}", data.len());
    }
    fn mdns_start(&self, name: &str, port: u16) {
        println!("MDNS start name={name} port={port}");
    }
    fn mdns_stop(&self) {
        println!("MDNS stop");
    }
    fn audio_start(&self) {
        println!("AUDIO start");
    }
    fn audio_stop(&self) {
        println!("AUDIO stop");
    }
    fn audio_write(&self, pcm: &[i16]) {
        // Pace like a real sound card would: 44.1 kHz stereo.
        std::thread::sleep(Duration::from_micros(pcm.len() as u64 * 1_000_000 / 88_200));
    }
    fn log(&self, level: log::Level, line: &str) {
        println!("LOG {level} {line}");
    }
}

fn main() {
    let dir = std::path::PathBuf::from(std::env::args().nth(1).unwrap_or_else(|| "state".into()));
    let engine = Engine::start(
        Config {
            files_dir: dir.join("files"),
            cache_dir: dir.join("cache"),
            device_name: "SpotBridge Test".into(),
            device_id: "5f3a9c2e7b1d4f6a8c0e2b4d6f8a1c3e5b7d9f01".into(),
            bitrate: 160,
        },
        Box::new(PrintHost),
    )
    .expect("engine");

    static NEXT_ID: AtomicI32 = AtomicI32::new(1);
    for line in std::io::stdin().lock().lines() {
        let line = line.unwrap_or_default();
        let (cmd, arg) = line.trim().split_once(' ').unwrap_or((line.trim(), ""));
        let cmd = match cmd {
            "play" => Cmd::Play,
            "pause" => Cmd::Pause,
            "next" => Cmd::Next,
            "prev" => Cmd::Prev,
            "logout" => Cmd::Logout,
            "quit" => break,
            "tone" => {
                spotbridge::engine::test_tone();
                continue;
            }
            "keys" => {
                println!("KEYS free={}", free_thread_keys());
                continue;
            }
            "load" => Cmd::Load(arg.to_string()),
            "req" => {
                let (kind, arg) = arg.split_once(' ').unwrap_or((arg, ""));
                Cmd::Request {
                    id: NEXT_ID.fetch_add(1, Ordering::SeqCst),
                    kind: kind.to_string(),
                    arg: arg.to_string(),
                }
            }
            _ => continue,
        };
        engine.send(cmd);
    }
    engine.send(Cmd::Shutdown);
    std::thread::sleep(Duration::from_secs(2));
}

/// How many more thread-specific data keys the process can create. Android 4.x has room for
/// about 60 in total, shared by the system libraries and every thread-local of this library.
fn free_thread_keys() -> usize {
    extern "C" {
        fn pthread_key_create(key: *mut i32, destructor: Option<unsafe extern "C" fn(*mut u8)>) -> i32;
        fn pthread_key_delete(key: i32) -> i32;
    }
    let mut keys = Vec::new();
    while keys.len() < 4096 {
        let mut key = 0i32;
        if unsafe { pthread_key_create(&mut key, None) } != 0 {
            break;
        }
        keys.push(key);
    }
    for key in &keys {
        unsafe { pthread_key_delete(*key) };
    }
    keys.len()
}
