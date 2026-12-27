//! Read-only requests for browsing: playlists, albums, artists, search, cover art.
//!
//! Everything goes through the logged-in librespot session, i.e. to Spotify only.

use std::{collections::HashMap, time::Duration};

use bytes::Bytes;
use futures_util::StreamExt;
use http::{header, Method, Request};
use librespot_core::{Error, Session, SpotifyId, SpotifyUri};
use librespot_protocol::{
    context_page::ContextPage,
    extended_metadata::{BatchedEntityRequest, EntityRequest, ExtensionQuery},
    extension_kind::ExtensionKind,
    metadata::{Album, Artist, Image, Track},
    playlist4_external::SelectedListContent,
};
use log::{debug, warn};
use protobuf::{Enum, EnumOrUnknown, Message};
use serde_json::{json, Value};

pub async fn handle(session: &Session, kind: &str, arg: &str) -> Result<Vec<u8>, Error> {
    let value = match kind {
        "image" => return image(session, arg).await,
        "rootlist" => rootlist(session).await?,
        "playlist" => playlist(session, arg).await?,
        "album" => album(session, arg).await?,
        "artist" => artist(session, arg).await?,
        "tracks" => json!({ "items": tracks(session, &split(arg)).await }),
        "albums" => json!({ "items": albums(session, &split(arg)).await }),
        "liked" => {
            let uri = format!("spotify:user:{}:collection", session.username());
            json!({ "uris": context_tracks(session, &uri).await? })
        }
        "search" => search(session, arg).await?,
        _ => return Err(Error::invalid_argument("unknown request")),
    };
    Ok(value.to_string().into_bytes())
}

fn split(arg: &str) -> Vec<String> {
    arg.split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect()
}

// ---------------------------------------------------------------------------------------------
// Cover art
// ---------------------------------------------------------------------------------------------

/// Only Spotify's own image hosts are ever contacted.
fn is_spotify_host(host: &str) -> bool {
    const SUFFIXES: &[&str] = &["scdn.co", "spotifycdn.com", "spotify.com"];
    SUFFIXES
        .iter()
        .any(|s| host == *s || host.ends_with(&format!(".{s}")))
}

async fn image(session: &Session, url: &str) -> Result<Vec<u8>, Error> {
    let parsed = url::Url::parse(url).map_err(Error::invalid_argument)?;
    if parsed.scheme() != "https" || !parsed.host_str().is_some_and(is_spotify_host) {
        return Err(Error::permission_denied("not a Spotify image URL"));
    }
    Ok(session.spclient().request_url(url).await?.to_vec())
}

fn image_url(images: &[Image], wanted_px: i32) -> String {
    images
        .iter()
        .filter(|i| !i.file_id().is_empty())
        .min_by_key(|i| {
            // Width is not always filled in; fall back to the nominal size class.
            let width = match i.width() {
                0 => match i.size().value() {
                    1 => 64,
                    2 => 640,
                    3 => 1280,
                    _ => 300,
                },
                w => w,
            };
            (width - wanted_px).abs()
        })
        .map(|i| format!("https://i.scdn.co/image/{}", hex(i.file_id())))
        .unwrap_or_default()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn gid_uri(kind: &str, gid: &[u8]) -> Option<String> {
    SpotifyId::from_raw(gid)
        .ok()
        .map(|id| format!("spotify:{kind}:{}", id.to_base62()))
}

fn artist_names(artists: &[Artist]) -> String {
    artists
        .iter()
        .map(|a| a.name().to_string())
        .collect::<Vec<_>>()
        .join(", ")
}

// ---------------------------------------------------------------------------------------------
// Playlists
// ---------------------------------------------------------------------------------------------

async fn rootlist(session: &Session) -> Result<Value, Error> {
    const PAGE: usize = 200;
    let mut items = Vec::new();
    let mut from = 0;

    loop {
        let data = session.spclient().get_rootlist(from, Some(PAGE)).await?;
        let list = SelectedListContent::parse_from_bytes(&data)?;
        let contents = &list.contents;
        let aligned = contents.meta_items.len() == contents.items.len();

        for (i, item) in contents.items.iter().enumerate() {
            let uri = item.uri();
            // Folders show up as start-group/end-group markers; flatten them.
            if !uri.starts_with("spotify:playlist:") {
                continue;
            }
            let meta = if aligned { contents.meta_items.get(i) } else { None };
            items.push(json!({
                "uri": uri,
                "name": meta.map(|m| m.attributes.name()).unwrap_or_default(),
                "owner": meta.map(|m| m.owner_username()).unwrap_or_default(),
                "length": meta.map(|m| m.length()).unwrap_or(-1),
            }));
        }

        let received = contents.items.len();
        from += received;
        if received == 0 || !contents.truncated() || from >= 2000 {
            break;
        }
    }

    Ok(json!({ "items": items }))
}

async fn playlist(session: &Session, uri: &str) -> Result<Value, Error> {
    let id = SpotifyId::from_base62(uri.rsplit(':').next().unwrap_or(uri))?;
    let data = session.spclient().get_playlist(&id).await?;
    let list = SelectedListContent::parse_from_bytes(&data)?;

    let uris: Vec<&str> = list
        .contents
        .items
        .iter()
        .map(|i| i.uri())
        .filter(|u| u.starts_with("spotify:track:"))
        .collect();

    Ok(json!({
        "name": list.attributes.name(),
        "owner": list.owner_username(),
        "uris": uris,
    }))
}

/// The track URIs of any context (used for the liked songs).
async fn context_tracks(session: &Session, uri: &str) -> Result<Vec<String>, Error> {
    const MAX_TRACKS: usize = 2000;
    const MAX_PAGES: usize = 40;

    let context = session.spclient().get_context(uri).await?;
    let mut uris = Vec::new();
    let mut pages_loaded = 0;

    for page in &context.pages {
        let mut page: ContextPage = page.clone();
        loop {
            if page.tracks.is_empty() && !page.page_url().is_empty() {
                page = fetch_page(session, page.page_url()).await?;
                pages_loaded += 1;
            }
            for track in &page.tracks {
                let track_uri = if !track.uri().is_empty() {
                    Some(track.uri().to_string())
                } else {
                    gid_uri("track", track.gid())
                };
                if let Some(u) = track_uri.filter(|u| u.starts_with("spotify:track:")) {
                    uris.push(u);
                }
            }
            if page.next_page_url().is_empty()
                || uris.len() >= MAX_TRACKS
                || pages_loaded >= MAX_PAGES
            {
                break;
            }
            page = fetch_page(session, page.next_page_url()).await?;
            pages_loaded += 1;
        }
        if uris.len() >= MAX_TRACKS || pages_loaded >= MAX_PAGES {
            break;
        }
    }

    Ok(uris)
}

async fn fetch_page(session: &Session, url: &str) -> Result<ContextPage, Error> {
    let data = session.spclient().get_next_page(url).await?;
    let text = String::from_utf8(data.to_vec())?;
    protobuf_json_mapping::parse_from_str::<ContextPage>(&text).map_err(Error::failed_precondition)
}

// ---------------------------------------------------------------------------------------------
// Metadata
// ---------------------------------------------------------------------------------------------

/// Fetches one kind of metadata for many entities with a single request.
async fn batch(session: &Session, kind: ExtensionKind, uris: &[String]) -> HashMap<String, Vec<u8>> {
    let mut out = HashMap::new();
    if uris.is_empty() {
        return out;
    }

    let request = BatchedEntityRequest {
        entity_request: uris
            .iter()
            .map(|uri| EntityRequest {
                entity_uri: uri.clone(),
                query: vec![ExtensionQuery {
                    extension_kind: EnumOrUnknown::new(kind),
                    ..Default::default()
                }],
                ..Default::default()
            })
            .collect(),
        ..Default::default()
    };

    match session.spclient().get_extended_metadata(request).await {
        Ok(response) => {
            for array in response.extended_metadata {
                for data in array.extension_data {
                    if let Some(any) = data.extension_data.into_option() {
                        if !any.value.is_empty() {
                            out.insert(data.entity_uri, any.value);
                        }
                    }
                }
            }
        }
        Err(e) => warn!("batched metadata request failed: {e}"),
    }

    // Whatever the batch did not deliver is requested one by one.
    let missing: Vec<String> = uris
        .iter()
        .filter(|u| !out.contains_key(*u))
        .cloned()
        .collect();
    if !missing.is_empty() {
        debug!("{} entities missing from batch", missing.len());
        let single: Vec<(String, Option<Bytes>)> = futures_util::stream::iter(missing)
            .map(|uri: String| async move {
                let data = match SpotifyUri::from_uri(&uri) {
                    Ok(parsed) => session.spclient().get_metadata(kind, &parsed).await.ok(),
                    Err(_) => None,
                };
                (uri, data)
            })
            .buffer_unordered(4)
            .collect()
            .await;
        for (uri, data) in single {
            if let Some(data) = data {
                out.insert(uri, data.to_vec());
            }
        }
    }

    out
}

fn track_json(uri: &str, track: &Track) -> Value {
    json!({
        "uri": uri,
        "name": track.name(),
        "artists": artist_names(&track.artist),
        "album": track.album.name(),
        "duration": track.duration(),
        "cover": image_url(&track.album.cover_group.image, 64),
    })
}

async fn tracks(session: &Session, uris: &[String]) -> Vec<Value> {
    let wanted: Vec<String> = uris
        .iter()
        .filter(|u| u.starts_with("spotify:track:"))
        .cloned()
        .collect();
    let data = batch(session, ExtensionKind::TRACK_V4, &wanted).await;

    uris.iter()
        .map(|uri| {
            data.get(uri)
                .and_then(|d| Track::parse_from_bytes(d).ok())
                .map(|t| track_json(uri, &t))
                .unwrap_or_else(|| json!({"uri": uri, "name": "", "artists": "", "missing": true}))
        })
        .collect()
}

fn album_json(uri: &str, album: &Album) -> Value {
    json!({
        "uri": uri,
        "name": album.name(),
        "artists": artist_names(&album.artist),
        "year": album.date.year(),
        "cover": image_url(&album.cover_group.image, 64),
    })
}

async fn albums(session: &Session, uris: &[String]) -> Vec<Value> {
    let data = batch(session, ExtensionKind::ALBUM_V4, uris).await;
    uris.iter()
        .map(|uri| {
            data.get(uri)
                .and_then(|d| Album::parse_from_bytes(d).ok())
                .map(|a| album_json(uri, &a))
                .unwrap_or_else(|| json!({"uri": uri, "name": "", "artists": "", "missing": true}))
        })
        .collect()
}

async fn album(session: &Session, uri: &str) -> Result<Value, Error> {
    let parsed = SpotifyUri::from_uri(uri)?;
    let data = session.spclient().get_album_metadata(&parsed).await?;
    let album = Album::parse_from_bytes(&data)?;

    let uris: Vec<String> = album
        .disc
        .iter()
        .flat_map(|d| d.track.iter())
        .filter_map(|t| gid_uri("track", t.gid()))
        .collect();

    Ok(json!({
        "name": album.name(),
        "artists": artist_names(&album.artist),
        "year": album.date.year(),
        "cover": image_url(&album.cover_group.image, 300),
        "uris": uris,
    }))
}

async fn artist(session: &Session, uri: &str) -> Result<Value, Error> {
    let parsed = SpotifyUri::from_uri(uri)?;
    let data = session.spclient().get_artist_metadata(&parsed).await?;
    let artist = Artist::parse_from_bytes(&data)?;

    let country = session.country();
    let top = artist
        .top_track
        .iter()
        .find(|t| t.country() == country && !t.track.is_empty())
        .or_else(|| artist.top_track.iter().find(|t| !t.track.is_empty()));
    let top: Vec<String> = top
        .map(|t| {
            t.track
                .iter()
                .filter_map(|t| gid_uri("track", t.gid()))
                .collect()
        })
        .unwrap_or_default();

    let group = |groups: &[librespot_protocol::metadata::AlbumGroup], max: usize| -> Vec<String> {
        groups
            .iter()
            .filter_map(|g| g.album.first())
            .filter_map(|a| gid_uri("album", a.gid()))
            .take(max)
            .collect()
    };

    Ok(json!({
        "name": artist.name(),
        "cover": image_url(&artist.portrait_group.image, 300),
        "top": top,
        "albums": group(&artist.album_group, 40),
        "singles": group(&artist.single_group, 30),
    }))
}

// ---------------------------------------------------------------------------------------------
// Search
// ---------------------------------------------------------------------------------------------

async fn search(session: &Session, query: &str) -> Result<Value, Error> {
    let query = query.trim();
    if query.is_empty() {
        return Ok(json!({"tracks": [], "albums": [], "artists": [], "playlists": []}));
    }

    // The Web API client waits and retries by itself when it is being rate limited, so a
    // time limit is what triggers the fallback then.
    let web = match tokio::time::timeout(Duration::from_secs(8), search_web_api(session, query)).await {
        Ok(result) => result,
        Err(_) => Err(Error::deadline_exceeded("no answer in time")),
    };
    match web {
        Ok(result) => Ok(result),
        Err(e) => {
            // The public Web API is rate limited at times. The context resolver, which
            // playback relies on anyway, can search for tracks as well.
            warn!("Web API search failed ({e}), falling back to track search");
            let uri = format!(
                "spotify:search:{}",
                query
                    .split_whitespace()
                    .map(|word| url::form_urlencoded::byte_serialize(word.as_bytes()).collect::<String>())
                    .collect::<Vec<_>>()
                    .join("+")
            );
            let mut uris = context_tracks(session, &uri).await?;
            uris.truncate(50);
            Ok(json!({
                "tracks": tracks(session, &uris).await,
                "albums": [],
                "artists": [],
                "playlists": [],
            }))
        }
    }
}

async fn search_web_api(session: &Session, query: &str) -> Result<Value, Error> {
    let token = session.login5().auth_token().await?;
    let url = format!(
        "https://api.spotify.com/v1/search?{}",
        url::form_urlencoded::Serializer::new(String::new())
            .append_pair("q", query)
            .append_pair("type", "track,album,artist,playlist")
            .append_pair("limit", "20")
            .finish()
    );
    let request = Request::builder()
        .method(Method::GET)
        .uri(url)
        .header(header::AUTHORIZATION, format!("Bearer {}", token.access_token))
        .header(header::ACCEPT, "application/json")
        .body(Bytes::new())?;

    let body = session.http_client().request_body(request).await?;
    let v: Value = serde_json::from_slice(&body)?;
    if v.get("error").is_some() {
        return Err(Error::unavailable(v["error"]["message"].to_string()));
    }

    let names = |list: &Value| -> String {
        list.as_array()
            .map(|a| {
                a.iter()
                    .filter_map(|x| x["name"].as_str())
                    .collect::<Vec<_>>()
                    .join(", ")
            })
            .unwrap_or_default()
    };
    // The API lists images from large to small; take the smallest one of at least 64 px.
    let cover = |images: &Value| -> String {
        images
            .as_array()
            .and_then(|a| {
                a.iter()
                    .filter(|i| i["width"].as_u64().unwrap_or(64) >= 64)
                    .last()
                    .or_else(|| a.first())
            })
            .and_then(|i| i["url"].as_str())
            .unwrap_or_default()
            .to_string()
    };
    let items = |key: &str| -> Vec<Value> {
        v[key]["items"]
            .as_array()
            .map(|a| a.iter().filter(|i| i["uri"].is_string()).cloned().collect())
            .unwrap_or_default()
    };

    let tracks: Vec<Value> = items("tracks")
        .iter()
        .map(|t| {
            json!({
                "uri": t["uri"],
                "name": t["name"],
                "artists": names(&t["artists"]),
                "album": t["album"]["name"],
                "duration": t["duration_ms"],
                "cover": cover(&t["album"]["images"]),
            })
        })
        .collect();
    let albums: Vec<Value> = items("albums")
        .iter()
        .map(|a| {
            json!({
                "uri": a["uri"],
                "name": a["name"],
                "artists": names(&a["artists"]),
                "cover": cover(&a["images"]),
            })
        })
        .collect();
    let artists: Vec<Value> = items("artists")
        .iter()
        .map(|a| json!({"uri": a["uri"], "name": a["name"], "cover": cover(&a["images"])}))
        .collect();
    let playlists: Vec<Value> = items("playlists")
        .iter()
        .map(|p| {
            json!({
                "uri": p["uri"],
                "name": p["name"],
                "owner": p["owner"]["display_name"],
                "cover": cover(&p["images"]),
            })
        })
        .collect();

    Ok(json!({"tracks": tracks, "albums": albums, "artists": artists, "playlists": playlists}))
}
