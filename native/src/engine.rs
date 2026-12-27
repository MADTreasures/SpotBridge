use std::{
    borrow::Cow,
    net::IpAddr,
    path::PathBuf,
    pin::Pin,
    sync::{
        atomic::{AtomicBool, Ordering},
        Mutex, OnceLock,
    },
    time::{Duration, Instant},
};

use futures_util::{Future, StreamExt};
use librespot_connect::{
    ConnectConfig, LoadContextOptions, LoadRequest, LoadRequestOptions, Options, PlayingTrack,
    Spirc,
};
use librespot_core::{
    authentication::Credentials,
    cache::Cache,
    config::{DeviceType, SessionConfig},
    error::ErrorKind,
    session::{Session, UNSUPPORTED_ACCOUNT},
    Error,
};
use librespot_discovery::{Discovery, DiscoveryEvent, DnsSdHandle};
use librespot_metadata::audio::UniqueFields;
use librespot_oauth::DeviceAuthClientBuilder;
use librespot_playback::{
    audio_backend::{Sink, SinkError, SinkResult},
    config::{Bitrate, PlayerConfig},
    convert::Converter,
    decoder::AudioPacket,
    mixer::{self, MixerConfig},
    player::{Player, PlayerEvent},
};
use librespot_protocol::authentication::AuthenticationType;
use log::{error, info, warn};
use serde_json::{json, Value};
use tokio::sync::mpsc;

use crate::browse;

/// Everything the platform (Android/Java, or the desktop test harness) provides.
pub trait Host: Send + Sync + 'static {
    /// A state change, as a JSON object with a `type` field.
    fn event(&self, json: &str);
    /// The answer to a [`Cmd::Request`].
    fn result(&self, id: i32, ok: bool, data: &[u8]);
    /// Advertise `_spotify-connect._tcp` on the local network.
    fn mdns_start(&self, name: &str, port: u16);
    fn mdns_stop(&self);
    fn audio_start(&self);
    fn audio_stop(&self);
    /// Interleaved stereo, 44.1 kHz, signed 16 bit. Blocks until written.
    fn audio_write(&self, pcm: &[i16]);
    fn log(&self, level: log::Level, line: &str);
}

static HOST: OnceLock<Box<dyn Host>> = OnceLock::new();

pub fn host() -> &'static dyn Host {
    HOST.get().expect("engine not started").as_ref()
}

fn emit(v: Value) {
    host().event(&v.to_string());
}

/// Plays a one second test tone through the host's audio output. It takes the same way
/// as music does but needs nothing from Spotify: a check that sound works on a device.
pub fn test_tone() {
    static BUSY: AtomicBool = AtomicBool::new(false);
    let Some(host) = HOST.get() else {
        return;
    };
    if BUSY.swap(true, Ordering::SeqCst) {
        return;
    }
    let spawned = std::thread::Builder::new()
        .name("spotbridge-tone".into())
        .spawn(move || {
            const RATE: usize = 44_100;
            let mut pcm = Vec::with_capacity(RATE * 2);
            for i in 0..RATE {
                // 440 Hz, faded in and out so that it does not click.
                let fade = (i.min(RATE - i) as f32 / 2_000.0).min(1.0);
                let phase = i as f32 / RATE as f32 * 440.0 * std::f32::consts::TAU;
                let sample = (phase.sin() * 0.3 * fade * f32::from(i16::MAX)) as i16;
                pcm.extend_from_slice(&[sample, sample]);
            }
            host.audio_start();
            for chunk in pcm.chunks(8_192) {
                host.audio_write(chunk);
            }
            host.audio_stop();
            BUSY.store(false, Ordering::SeqCst);
        });
    if spawned.is_err() {
        BUSY.store(false, Ordering::SeqCst);
    }
}

pub struct Config {
    /// Persistent directory (credentials).
    pub files_dir: PathBuf,
    /// Directory the system may clear (audio cache, temporary files).
    pub cache_dir: PathBuf,
    pub device_name: String,
    /// 40 hex characters, stable per installation.
    pub device_id: String,
    /// 96, 160 or 320.
    pub bitrate: u32,
}

#[derive(Debug)]
pub enum Cmd {
    Play,
    Pause,
    PlayPause,
    Next,
    Prev,
    Seek(u32),
    Shuffle(bool),
    Repeat(bool),
    /// JSON: `{"context": uri | "liked", "tracks": [uri], "track": uri, "index": n,
    /// "shuffle": bool, "seek": ms}`
    Load(String),
    Request { id: i32, kind: String, arg: String },
    Logout,
    Shutdown,
}

pub struct Engine {
    tx: mpsc::UnboundedSender<Cmd>,
}

impl Engine {
    /// Starts the engine on its own threads. May only be called once per process.
    pub fn start(config: Config, host: Box<dyn Host>) -> Option<Engine> {
        if HOST.set(host).is_err() {
            return None;
        }
        let _ = log::set_logger(&LOGGER);
        log::set_max_level(log::LevelFilter::Info);

        let (tx, rx) = mpsc::unbounded_channel();
        let spawned = std::thread::Builder::new()
            .name("spotbridge".into())
            .spawn(move || {
                let rt = tokio::runtime::Builder::new_multi_thread()
                    .worker_threads(2)
                    .thread_name("sb-worker")
                    .enable_all()
                    .build();
                match rt {
                    Ok(rt) => rt.block_on(run(config, rx)),
                    Err(e) => emit(json!({"type": "fatal", "msg": e.to_string()})),
                }
                emit(json!({"type": "status", "state": "stopped"}));
            });
        if let Err(e) = spawned {
            emit(json!({"type": "fatal", "msg": e.to_string()}));
        }
        Some(Engine { tx })
    }

    pub fn send(&self, cmd: Cmd) {
        let _ = self.tx.send(cmd);
    }
}

// ---------------------------------------------------------------------------------------------
// Logging
// ---------------------------------------------------------------------------------------------

struct HostLogger;
static LOGGER: HostLogger = HostLogger;

impl log::Log for HostLogger {
    fn enabled(&self, metadata: &log::Metadata) -> bool {
        metadata.level() <= log::Level::Info
    }

    fn log(&self, record: &log::Record) {
        if !self.enabled(record.metadata()) {
            return;
        }
        if let Some(host) = HOST.get() {
            let target = record.target();
            let target = target.rsplit("::").next().unwrap_or(target);
            host.log(record.level(), &format!("[{target}] {}", record.args()));
        }
    }

    fn flush(&self) {}
}

// ---------------------------------------------------------------------------------------------
// Audio
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
struct HostSink;

impl Sink for HostSink {
    fn start(&mut self) -> SinkResult<()> {
        host().audio_start();
        Ok(())
    }

    fn stop(&mut self) -> SinkResult<()> {
        host().audio_stop();
        Ok(())
    }

    fn write(&mut self, packet: AudioPacket, converter: &mut Converter) -> SinkResult<()> {
        let samples = packet
            .samples()
            .map_err(|e| SinkError::OnWrite(e.to_string()))?;
        let pcm = converter.f64_to_s16(samples);
        host().audio_write(&pcm);
        Ok(())
    }
}

// ---------------------------------------------------------------------------------------------
// Player events -> JSON
// ---------------------------------------------------------------------------------------------

/// What is needed to pick playback up again after the connection was lost.
#[derive(Default, Clone)]
struct Resume {
    /// The last load request issued from inside the app.
    load: Option<Value>,
    track: Option<String>,
    position_ms: u32,
    playing: bool,
    since: Option<Instant>,
    /// Set when this device stopped being the active Connect device: whether it was
    /// playing at that moment, and when that was.
    was_playing: bool,
    inactive_since: Option<Instant>,
}

static RESUME: Mutex<Resume> = Mutex::new(Resume {
    load: None,
    track: None,
    position_ms: 0,
    playing: false,
    since: None,
    was_playing: false,
    inactive_since: None,
});

/// Set while a lost connection is being re-established. The Connect session that is torn
/// down in the process must not be mistaken for the user moving playback elsewhere.
static RECONNECTING: AtomicBool = AtomicBool::new(false);

fn resume_update(f: impl FnOnce(&mut Resume)) {
    if let Ok(mut r) = RESUME.lock() {
        f(&mut r);
    }
}

fn forward_event(event: PlayerEvent) {
    let v = match event {
        PlayerEvent::TrackChanged { audio_item } => {
            let (artists, album) = match &audio_item.unique_fields {
                UniqueFields::Track { artists, album, .. } => (
                    artists
                        .iter()
                        .map(|a| a.name.clone())
                        .collect::<Vec<_>>()
                        .join(", "),
                    album.clone(),
                ),
                UniqueFields::Episode { show_name, .. } => (show_name.clone(), String::new()),
                UniqueFields::Local { artists, album, .. } => (
                    artists.clone().unwrap_or_default(),
                    album.clone().unwrap_or_default(),
                ),
            };
            // The cover closest to 300 px is plenty for a tablet and quick to load.
            let cover = audio_item
                .covers
                .iter()
                .min_by_key(|c| (c.width - 300).abs())
                .map(|c| c.url.clone())
                .unwrap_or_default();
            json!({
                "type": "track",
                "uri": audio_item.uri,
                "name": audio_item.name,
                "artists": artists,
                "album": album,
                "duration": audio_item.duration_ms,
                "cover": cover,
            })
        }
        PlayerEvent::Playing {
            track_id,
            position_ms,
            ..
        } => {
            let uri = track_id.to_uri();
            resume_update(|r| {
                r.track = Some(uri.clone());
                r.position_ms = position_ms;
                r.playing = true;
                r.since = Some(Instant::now());
                r.inactive_since = None;
            });
            json!({"type": "state", "state": "playing", "pos": position_ms, "uri": uri})
        }
        PlayerEvent::Paused {
            track_id,
            position_ms,
            ..
        } => {
            resume_update(|r| {
                r.position_ms = position_ms;
                r.playing = false;
                r.since = None;
            });
            json!({"type": "state", "state": "paused", "pos": position_ms, "uri": track_id.to_uri()})
        }
        PlayerEvent::Loading {
            track_id,
            position_ms,
            ..
        } => json!({"type": "state", "state": "loading", "pos": position_ms, "uri": track_id.to_uri()}),
        PlayerEvent::Stopped { .. } => {
            resume_update(|r| {
                r.playing = false;
                r.since = None;
            });
            json!({"type": "state", "state": "stopped", "pos": 0})
        }
        PlayerEvent::Seeked { position_ms, .. }
        | PlayerEvent::PositionCorrection { position_ms, .. }
        | PlayerEvent::PositionChanged { position_ms, .. } => {
            resume_update(|r| {
                r.position_ms = position_ms;
                if r.playing {
                    r.since = Some(Instant::now());
                }
            });
            json!({"type": "pos", "pos": position_ms})
        }
        PlayerEvent::Unavailable { track_id, .. } => {
            json!({"type": "unavailable", "uri": track_id.to_uri()})
        }
        PlayerEvent::ShuffleChanged { shuffle } => json!({"type": "shuffle", "on": shuffle}),
        PlayerEvent::RepeatChanged { context, track } => {
            json!({"type": "repeat", "context": context, "track": track})
        }
        PlayerEvent::SessionConnected { .. } => {
            resume_update(|r| r.inactive_since = None);
            json!({"type": "active", "on": true})
        }
        PlayerEvent::SessionDisconnected { .. } => {
            // Either playback moved to another device, or the connection is going down.
            // Which one it is shows when (and if) the connection is reported lost.
            if !RECONNECTING.load(Ordering::SeqCst) {
                resume_update(|r| {
                    if let (true, Some(since)) = (r.playing, r.since) {
                        r.position_ms += since.elapsed().as_millis() as u32;
                    }
                    r.was_playing = r.playing;
                    r.playing = false;
                    r.since = None;
                    r.inactive_since = Some(Instant::now());
                });
            }
            json!({"type": "active", "on": false})
        }
        _ => return,
    };
    emit(v);
}

// ---------------------------------------------------------------------------------------------
// Login
// ---------------------------------------------------------------------------------------------

/// The scopes librespot itself requests for its OAuth login.
static OAUTH_SCOPES: &[&str] = &[
    "app-remote-control",
    "playlist-modify",
    "playlist-modify-private",
    "playlist-modify-public",
    "playlist-read",
    "playlist-read-collaborative",
    "playlist-read-private",
    "streaming",
    "ugc-image-upload",
    "user-follow-modify",
    "user-follow-read",
    "user-library-modify",
    "user-library-read",
    "user-modify",
    "user-modify-playback-state",
    "user-modify-private",
    "user-personalized",
    "user-read-birthdate",
    "user-read-currently-playing",
    "user-read-email",
    "user-read-play-history",
    "user-read-playback-position",
    "user-read-playback-state",
    "user-read-private",
    "user-read-recently-played",
    "user-top-read",
];

/// The mDNS advertisement is done by the host (JmDNS on Android).
fn launch_external_dns_sd(
    name: Cow<'static, str>,
    _ips: Vec<IpAddr>,
    port: u16,
    _events: mpsc::UnboundedSender<DiscoveryEvent>,
) -> Result<DnsSdHandle, Error> {
    host().mdns_start(&name, port);
    Ok(DnsSdHandle::external(|| host().mdns_stop()))
}

/// Login by pairing a short code at spotify.com/pair from any other device.
async fn device_code_flow(client_id: String, tx: mpsc::UnboundedSender<Credentials>) {
    loop {
        let client = match DeviceAuthClientBuilder::new(&client_id, OAUTH_SCOPES.to_vec()).build() {
            Ok(client) => client,
            Err(e) => {
                emit(json!({"type": "code", "error": e.to_string()}));
                tokio::time::sleep(Duration::from_secs(30)).await;
                continue;
            }
        };
        match client.request_device_code_async().await {
            Ok(auth) => {
                emit(json!({
                    "type": "code",
                    "code": auth.user_code(),
                    "url": auth.verification_uri(),
                    "url_complete": auth.url(),
                }));
                match client.poll_for_token_async(&auth).await {
                    Ok(token) => {
                        info!("code pairing approved");
                        let _ = tx.send(Credentials::with_access_token(token.access_token));
                        return;
                    }
                    Err(e) => {
                        // Usually: the code expired. Get a new one.
                        warn!("code pairing: {e}");
                        tokio::time::sleep(Duration::from_secs(3)).await;
                    }
                }
            }
            Err(e) => {
                warn!("could not get a pairing code: {e}");
                emit(json!({"type": "code", "error": e.to_string()}));
                tokio::time::sleep(Duration::from_secs(10)).await;
            }
        }
    }
}

/// Waits until the user logged in by one of the two methods. `None` means shutdown.
async fn login(
    cfg: &Config,
    session_config: &SessionConfig,
    rx: &mut mpsc::UnboundedReceiver<Cmd>,
) -> Option<Credentials> {
    emit(json!({"type": "status", "state": "login"}));

    let mut discovery = match Discovery::builder(
        session_config.device_id.clone(),
        session_config.client_id.clone(),
    )
    .name(cfg.device_name.clone())
    .device_type(DeviceType::Tablet)
    .zeroconf_backend(launch_external_dns_sd)
    .launch()
    {
        Ok(d) => Some(d),
        Err(e) => {
            warn!("Spotify Connect discovery unavailable: {e}");
            None
        }
    };

    let (code_tx, mut code_rx) = mpsc::unbounded_channel();
    let code_task = tokio::spawn(device_code_flow(session_config.client_id.clone(), code_tx));

    let result = loop {
        tokio::select! {
            creds = async {
                match discovery.as_mut() {
                    Some(d) => d.next().await,
                    None => std::future::pending().await,
                }
            } => match creds {
                Some(creds) => {
                    info!("logged in through Spotify Connect");
                    break Some(creds);
                }
                None => {
                    warn!("Spotify Connect discovery stopped");
                    if let Some(d) = discovery.take() {
                        d.shutdown().await;
                    }
                }
            },
            Some(creds) = code_rx.recv() => break Some(creds),
            cmd = rx.recv() => match cmd {
                None | Some(Cmd::Shutdown) => break None,
                Some(Cmd::Request { id, .. }) => host().result(id, false, b"not logged in"),
                Some(_) => {}
            },
        }
    };

    code_task.abort();
    if let Some(d) = discovery {
        d.shutdown().await;
    }
    result
}

// ---------------------------------------------------------------------------------------------
// Main loop
// ---------------------------------------------------------------------------------------------

fn do_load(spirc: &Spirc, session: &Session, spec: &Value) -> Result<(), Error> {
    let shuffle = spec["shuffle"].as_bool().unwrap_or(false);
    let playing_track = if let Some(uri) = spec["track"].as_str() {
        Some(PlayingTrack::Uri(uri.to_string()))
    } else {
        spec["index"].as_u64().map(|i| PlayingTrack::Index(i as u32))
    };
    let options = LoadRequestOptions {
        start_playing: spec["paused"].as_bool() != Some(true),
        seek_to: spec["seek"].as_u64().unwrap_or(0) as u32,
        context_options: Some(LoadContextOptions::Options(Options {
            shuffle,
            repeat: false,
            repeat_track: false,
        })),
        playing_track,
    };

    let request = match spec["context"].as_str() {
        Some("liked") => LoadRequest::from_context_uri(
            format!("spotify:user:{}:collection", session.username()),
            options,
        ),
        Some(uri) => LoadRequest::from_context_uri(uri.to_string(), options),
        None => {
            let tracks: Vec<String> = spec["tracks"]
                .as_array()
                .map(|a| {
                    a.iter()
                        .filter_map(|t| t.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default();
            if tracks.is_empty() {
                return Err(Error::invalid_argument("nothing to play"));
            }
            LoadRequest::from_tracks(tracks, options)
        }
    };

    // Commands are ignored while another device is the active one, so take over first.
    spirc.activate()?;
    spirc.load(request)?;
    // Loading sets the shuffle mode without reporting it.
    emit(json!({"type": "shuffle", "on": shuffle}));
    Ok(())
}

fn handle_cmd(cmd: Cmd, spirc: &Spirc, session: &Session) {
    let result = match cmd {
        Cmd::Play => spirc.play(),
        Cmd::Pause => spirc.pause(),
        Cmd::PlayPause => spirc.play_pause(),
        Cmd::Next => spirc.next(),
        Cmd::Prev => spirc.prev(),
        Cmd::Seek(ms) => spirc.set_position_ms(ms),
        Cmd::Shuffle(on) => spirc.shuffle(on),
        Cmd::Repeat(on) => spirc.repeat(on),
        Cmd::Load(spec) => match serde_json::from_str::<Value>(&spec) {
            Ok(spec) => {
                let r = do_load(spirc, session, &spec);
                resume_update(|r| {
                    *r = Resume {
                        load: Some(spec),
                        ..Default::default()
                    }
                });
                r
            }
            Err(e) => Err(Error::invalid_argument(e)),
        },
        Cmd::Request { id, kind, arg } => {
            let session = session.clone();
            tokio::spawn(async move {
                match browse::handle(&session, &kind, &arg).await {
                    Ok(data) => host().result(id, true, &data),
                    Err(e) => {
                        warn!("request {kind} failed: {e}");
                        host().result(id, false, e.to_string().as_bytes())
                    }
                }
            });
            Ok(())
        }
        Cmd::Logout | Cmd::Shutdown => Ok(()),
    };
    if let Err(e) = result {
        warn!("command failed: {e}");
        emit(json!({"type": "error", "msg": e.to_string()}));
    }
}

/// Waits before a reconnect. Returns the command that interrupted the wait, if any.
async fn wait_or_cmd(rx: &mut mpsc::UnboundedReceiver<Cmd>, delay: Duration) -> Option<Cmd> {
    let sleep = tokio::time::sleep(delay);
    tokio::pin!(sleep);
    loop {
        tokio::select! {
            _ = &mut sleep => return None,
            cmd = rx.recv() => match cmd {
                None => return Some(Cmd::Shutdown),
                Some(Cmd::Shutdown) => return Some(Cmd::Shutdown),
                Some(Cmd::Logout) => return Some(Cmd::Logout),
                Some(Cmd::Request { id, .. }) => host().result(id, false, b"offline"),
                Some(_) => {}
            },
        }
    }
}

enum End {
    Shutdown,
    Logout,
    NotPremium,
    Lost,
}

async fn stop_spirc(spirc: &Spirc, task: &mut Pin<Box<dyn Future<Output = ()> + Send>>) {
    if spirc.shutdown().is_ok() {
        let _ = tokio::time::timeout(Duration::from_secs(3), task).await;
    }
}

fn forget_credentials(cfg: &Config) {
    let _ = std::fs::remove_file(cfg.files_dir.join("credentials").join("credentials.json"));
}

async fn run(cfg: Config, mut rx: mpsc::UnboundedReceiver<Cmd>) {
    let creds_dir = cfg.files_dir.join("credentials");
    let tmp_dir = cfg.cache_dir.join("tmp");
    let _ = std::fs::remove_dir_all(&tmp_dir);
    let _ = std::fs::create_dir_all(&tmp_dir);

    // Old tablets have little storage: keep the (encrypted) audio cache small. It lives in
    // the app's cache directory, so Android may reclaim it at any time.
    const AUDIO_CACHE_LIMIT: u64 = 200 * 1024 * 1024;
    let cache = match Cache::new(
        Some(creds_dir.clone()),
        Some(creds_dir.clone()),
        Some(cfg.cache_dir.join("audio")),
        Some(AUDIO_CACHE_LIMIT),
    ) {
        Ok(cache) => Some(cache),
        Err(e) => {
            warn!("no cache: {e}");
            None
        }
    };

    let session_config = SessionConfig {
        device_id: cfg.device_id.clone(),
        tmp_dir,
        ..SessionConfig::default()
    };
    let connect_config = ConnectConfig {
        name: cfg.device_name.clone(),
        device_type: DeviceType::Tablet,
        initial_volume: cache.as_ref().and_then(Cache::volume).unwrap_or(u16::MAX),
        ..ConnectConfig::default()
    };
    let player_config = PlayerConfig {
        bitrate: match cfg.bitrate {
            96 => Bitrate::Bitrate96,
            320 => Bitrate::Bitrate320,
            _ => Bitrate::Bitrate160,
        },
        ..PlayerConfig::default()
    };

    let mixer = match mixer::find(None).map(|open| open(MixerConfig::default())) {
        Some(Ok(mixer)) => mixer,
        _ => {
            emit(json!({"type": "fatal", "msg": "mixer"}));
            return;
        }
    };

    let mut session = Session::new(session_config.clone(), cache.clone());
    let player = Player::new(
        player_config,
        session.clone(),
        mixer.get_soft_volume(),
        || Box::new(HostSink),
    );

    let mut player_events = player.get_player_event_channel();
    tokio::spawn(async move {
        while let Some(event) = player_events.recv().await {
            forward_event(event);
        }
    });

    let mut credentials = cache.as_ref().and_then(Cache::credentials);
    let mut failures: u32 = 0;
    let mut pending_cmd: Option<Cmd> = None;

    'outer: loop {
        match pending_cmd.take() {
            Some(Cmd::Shutdown) => break 'outer,
            Some(Cmd::Logout) => {
                forget_credentials(&cfg);
                credentials = None;
            }
            _ => {}
        }

        let creds = match credentials.take() {
            Some(creds) => creds,
            None => match login(&cfg, &session_config, &mut rx).await {
                Some(creds) => creds,
                None => break 'outer,
            },
        };

        emit(json!({"type": "status", "state": "connecting"}));
        if session.is_invalid() {
            session = Session::new(session_config.clone(), cache.clone());
            player.set_session(session.clone());
        }
        UNSUPPORTED_ACCOUNT.store(false, Ordering::SeqCst);

        let spirc = Spirc::new(
            connect_config.clone(),
            session.clone(),
            creds.clone(),
            player.clone(),
            mixer.clone(),
        )
        .await;

        let (spirc, spirc_task) = match spirc {
            Ok(x) => x,
            Err(e) => {
                error!("connecting failed: {e}");
                if !session.is_invalid() {
                    session.shutdown();
                }
                if e.kind == ErrorKind::PermissionDenied {
                    // Spotify rejected the credentials: a fresh login is needed.
                    forget_credentials(&cfg);
                    emit(json!({"type": "error", "code": "auth", "msg": e.to_string()}));
                } else {
                    failures += 1;
                    credentials = Some(creds);
                    emit(json!({"type": "status", "state": "offline", "msg": e.to_string()}));
                    let delay = Duration::from_secs((3 * failures as u64).min(30));
                    pending_cmd = wait_or_cmd(&mut rx, delay).await;
                }
                continue;
            }
        };
        failures = 0;

        // From now on reconnect with the reusable credentials Spotify handed out, not with
        // the one-time token of the first login.
        let reusable = cache
            .as_ref()
            .and_then(Cache::credentials)
            .unwrap_or_else(|| Credentials {
                username: Some(session.username()),
                auth_type: AuthenticationType::AUTHENTICATION_STORED_SPOTIFY_CREDENTIALS,
                auth_data: session.auth_data(),
            });

        emit(json!({"type": "status", "state": "connected", "user": session.username()}));

        // Pick up where we were if the connection had dropped in the middle of a song.
        let resume = RESUME.lock().map(|r| r.clone()).unwrap_or_default();
        if let (Some(mut spec), Some(track), true) = (resume.load, resume.track, resume.playing) {
            let elapsed = resume.since.map(|s| s.elapsed()).unwrap_or_default();
            if elapsed < Duration::from_secs(600) {
                info!("resuming playback after reconnect");
                spec["track"] = json!(track);
                spec["seek"] = json!(resume.position_ms);
                spec.as_object_mut().map(|o| o.remove("index"));
                if let Err(e) = do_load(&spirc, &session, &spec) {
                    warn!("resume failed: {e}");
                }
            }
        }
        RECONNECTING.store(false, Ordering::SeqCst);

        let mut spirc_task: Pin<Box<dyn Future<Output = ()> + Send>> = Box::pin(spirc_task);
        let mut tick = tokio::time::interval(Duration::from_secs(2));
        let end = loop {
            tokio::select! {
                _ = &mut spirc_task => break End::Lost,
                cmd = rx.recv() => match cmd {
                    None | Some(Cmd::Shutdown) => break End::Shutdown,
                    Some(Cmd::Logout) => break End::Logout,
                    Some(cmd) => handle_cmd(cmd, &spirc, &session),
                },
                _ = tick.tick() => {
                    if UNSUPPORTED_ACCOUNT.load(Ordering::SeqCst) {
                        break End::NotPremium;
                    }
                    // A dead connection does not wake the Connect task by itself.
                    if session.is_invalid() {
                        break End::Lost;
                    }
                }
            }
        };

        match end {
            End::Shutdown => {
                stop_spirc(&spirc, &mut spirc_task).await;
                break 'outer;
            }
            End::Logout | End::NotPremium => {
                stop_spirc(&spirc, &mut spirc_task).await;
                player.stop();
                if !session.is_invalid() {
                    session.shutdown();
                }
                forget_credentials(&cfg);
                resume_update(|r| *r = Resume::default());
                if matches!(end, End::NotPremium) {
                    emit(json!({"type": "error", "code": "premium"}));
                }
            }
            End::Lost => {
                warn!("connection to Spotify lost, reconnecting");
                RECONNECTING.store(true, Ordering::SeqCst);
                // Remember how far the song got, then silence the player.
                resume_update(|r| {
                    if let Some(at) = r.inactive_since.take() {
                        // The Connect session ended first. Just now: part of this very
                        // disconnect. Longer ago: playback had moved to another device.
                        if r.was_playing && at.elapsed() < Duration::from_secs(20) {
                            r.playing = true;
                            r.since = Some(Instant::now());
                        } else {
                            *r = Resume::default();
                        }
                    } else if let (true, Some(since)) = (r.playing, r.since) {
                        r.position_ms += since.elapsed().as_millis() as u32;
                        r.since = Some(Instant::now());
                    }
                });
                let keep = RESUME.lock().map(|r| r.clone()).unwrap_or_default();
                player.stop();
                // `stop` emits a Stopped event which clears the playing flag; restore it.
                tokio::time::sleep(Duration::from_millis(200)).await;
                resume_update(|r| *r = keep);

                if !session.is_invalid() {
                    session.shutdown();
                }
                credentials = Some(reusable);
                emit(json!({"type": "status", "state": "offline", "msg": "reconnecting"}));
                pending_cmd = wait_or_cmd(&mut rx, Duration::from_secs(2)).await;
            }
        }
    }

    if !session.is_invalid() {
        session.shutdown();
    }
}

static STARTED: AtomicBool = AtomicBool::new(false);

/// Guards against a second start (the Java side may be recreated within one process).
pub fn mark_started() -> bool {
    !STARTED.swap(true, Ordering::SeqCst)
}
