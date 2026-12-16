use std::{
    panic::{catch_unwind, UnwindSafe},
    path::PathBuf,
    sync::{Mutex, OnceLock},
};

use jni::{
    objects::{JClass, JString},
    sys::jstring,
    JNIEnv,
};
use librespot_core::{
    authentication::Credentials,
    cache::Cache,
    cdn_url::CdnUrl,
    config::SessionConfig,
    Session, SpotifyId, SpotifyUri,
};
use librespot_metadata::{track::Track, Metadata, Playlist};
use serde_json::{json, Value};

const KEYMASTER_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";

static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
static SESSION: OnceLock<Mutex<Option<Session>>> = OnceLock::new();
static CREDENTIAL_DIR: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();

fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| tokio::runtime::Runtime::new().expect("Tokio runtime"))
}

fn session_lock() -> &'static Mutex<Option<Session>> {
    SESSION.get_or_init(|| Mutex::new(None))
}

fn session() -> Result<Session, String> {
    session_lock()
        .lock()
        .map_err(|_| "Spotify session lock failed".to_owned())?
        .clone()
        .ok_or_else(|| "Pair a Spotify account first".to_owned())
}

fn connect(token: String, cache_dir: String) -> Result<Value, String> {
    let mut config = SessionConfig::default();
    config.client_id = KEYMASTER_CLIENT_ID.to_owned();
    config.tmp_dir = PathBuf::from(&cache_dir);
    let credential_dir = PathBuf::from(cache_dir).join("spotify-session-credentials");
    let _ = std::fs::remove_dir_all(&credential_dir);
    let credentials = Credentials::with_access_token(token);
    let session = runtime().block_on(async {
        let cache = Cache::new(Some(&credential_dir), None::<&PathBuf>, None::<&PathBuf>, None)
            .map_err(|e| e.to_string())?;
        cache.save_credentials(&credentials);
        let session = Session::new(config, Some(cache));
        session
            .connect(credentials.clone(), true)
            .await
            .map_err(|e| format!("{e} (platform={} version={})", librespot_core::config::OS, librespot_core::config::os_version()))?;
        if let Some(cache) = session.cache() {
            cache.save_credentials(&credentials);
        }
        Ok::<Session, String>(session)
    })?;
    if let Some(mut guard) = CREDENTIAL_DIR.get_or_init(|| Mutex::new(None)).lock().ok() {
        guard.replace(credential_dir);
    }
    let old = session_lock()
        .lock()
        .map_err(|_| "Spotify session lock failed".to_owned())?
        .replace(session.clone());
    if let Some(old) = old {
        old.shutdown();
    }
    Ok(json!({ "username": session.username() }))
}

fn page_url(uri: &str) -> String {
    uri.replacen("spotify:track:", "https://open.spotify.com/track/", 1)
}

fn track_json(track: Track) -> Result<Value, String> {
    let uri = track.id.to_uri().map_err(|e| e.to_string())?;
    let isrc = track
        .external_ids
        .iter()
        .find(|id| id.external_type == "isrc")
        .map(|id| id.id.clone());
    Ok(json!({
        "remoteId": uri,
        "pageUrl": page_url(&uri),
        "title": track.name,
        "artists": track.artists.iter().map(|artist| artist.name.clone()).collect::<Vec<_>>(),
        "album": track.album.name,
        "durationMs": track.duration,
        "isrc": isrc,
    }))
}

fn read(uri: String) -> Result<Value, String> {
    let uri = SpotifyUri::from_uri(&uri).map_err(|e| e.to_string())?;
    let session = session()?;
    runtime().block_on(async {
        match uri {
            SpotifyUri::Track { .. } => {
                let track = Track::get(&session, &uri).await.map_err(|e| e.to_string())?;
                let name = track.name.clone();
                Ok(json!({
                    "remoteId": uri.to_uri().map_err(|e| e.to_string())?,
                    "name": name,
                    "tracks": [track_json(track)?],
                }))
            }
            SpotifyUri::Playlist { .. } => {
                let playlist = Playlist::get(&session, &uri).await.map_err(|e| e.to_string())?;
                let ids = playlist
                    .tracks()
                    .filter(|id| matches!(id, SpotifyUri::Track { .. }))
                    .cloned()
                    .collect::<Vec<_>>();
                let mut tracks = Vec::with_capacity(ids.len());
                for id in ids {
                    let track = Track::get(&session, &id).await.map_err(|e| e.to_string())?;
                    tracks.push(track_json(track)?);
                }
                Ok(json!({
                    "remoteId": uri.to_uri().map_err(|e| e.to_string())?,
                    "name": playlist.name(),
                    "tracks": tracks,
                }))
            }
            _ => Err("Use a Spotify track or playlist URL".to_owned()),
        }
    })
}

fn resolve(uri: String) -> Result<Value, String> {
    let uri = SpotifyUri::from_uri(&uri).map_err(|e| e.to_string())?;
    if !matches!(uri, SpotifyUri::Track { .. }) {
        return Err("Audio resolution needs a Spotify track".to_owned());
    }
    let session = session()?;
    runtime().block_on(async {
        let track = Track::get(&session, &uri).await.map_err(|e| e.to_string())?;
        let formats = [
            librespot_metadata::audio::file::AudioFileFormat::OGG_VORBIS_160,
            librespot_metadata::audio::file::AudioFileFormat::OGG_VORBIS_96,
            librespot_metadata::audio::file::AudioFileFormat::OGG_VORBIS_320,
        ];
        let file_id = formats
            .iter()
            .find_map(|format| track.files.get(format).copied())
            .ok_or_else(|| "No Ogg Vorbis file is available for this track".to_owned())?;
        let track_id = SpotifyId::try_from(&uri).map_err(|e| e.to_string())?;
        // Do this before returning a CDN URL: ineligible accounts must fail without downloading noise.
        let key = session
            .audio_key()
            .request(track_id, file_id)
            .await
            .map_err(|e| format!("Spotify did not provide an audio key for this account: {e}"))?;
        let cdn = CdnUrl::new(file_id)
            .resolve_audio(&session)
            .await
            .map_err(|e| e.to_string())?;
        let urls = cdn
            .try_get_urls()
            .map_err(|e| e.to_string())?
            .into_iter()
            .map(str::to_owned)
            .collect::<Vec<_>>();
        Ok(json!({
            "fileId": file_id.to_string(),
            "key": hex::encode(key.0),
            "urls": urls,
            "track": track_json(track)?,
        }))
    })
}

fn disconnect() {
    if let Some(session) = session_lock().lock().ok().and_then(|mut value| value.take()) {
        session.shutdown();
    }
    if let Some(dir) = CREDENTIAL_DIR.get_or_init(|| Mutex::new(None)).lock().ok().and_then(|mut value| value.take()) {
        let _ = std::fs::remove_dir_all(dir);
    }
}

fn guarded(f: impl FnOnce() -> Result<Value, String> + UnwindSafe) -> String {
    match catch_unwind(f) {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => json!({ "error": format!("{error} (platform={} version={})", librespot_core::config::OS, librespot_core::config::os_version()) }),
        Err(payload) => {
            let message = payload
                .downcast_ref::<&str>()
                .map(|value| (*value).to_owned())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown panic".to_owned());
            json!({ "error": format!("Spotify native resolver failed: {message}") })
        }
    }
    .to_string()
}

fn input(env: &mut JNIEnv, value: JString) -> Result<String, String> {
    env.get_string(&value)
        .map(|value| value.into())
        .map_err(|e| e.to_string())
}

fn output(env: &JNIEnv, value: String) -> jstring {
    env.new_string(value)
        .expect("valid UTF-8 JSON")
        .into_raw()
}

#[no_mangle]
pub extern "system" fn Java_in_schlk_ahoy_importer_streaming_SpotifyNative_nativeConnect(
    mut env: JNIEnv,
    _: JClass,
    token: JString,
    cache_dir: JString,
) -> jstring {
    let result = input(&mut env, token).and_then(|token| {
        input(&mut env, cache_dir).map(|cache_dir| (token, cache_dir))
    });
    let json = match result {
        Ok((token, cache_dir)) => guarded(|| connect(token, cache_dir)),
        Err(error) => json!({ "error": error }).to_string(),
    };
    output(&env, json)
}

#[no_mangle]
pub extern "system" fn Java_in_schlk_ahoy_importer_streaming_SpotifyNative_nativeRead(
    mut env: JNIEnv,
    _: JClass,
    uri: JString,
) -> jstring {
    let json = match input(&mut env, uri) {
        Ok(uri) => guarded(|| read(uri)),
        Err(error) => json!({ "error": error }).to_string(),
    };
    output(&env, json)
}

#[no_mangle]
pub extern "system" fn Java_in_schlk_ahoy_importer_streaming_SpotifyNative_nativeResolve(
    mut env: JNIEnv,
    _: JClass,
    uri: JString,
) -> jstring {
    let json = match input(&mut env, uri) {
        Ok(uri) => guarded(|| resolve(uri)),
        Err(error) => json!({ "error": error }).to_string(),
    };
    output(&env, json)
}

#[no_mangle]
pub extern "system" fn Java_in_schlk_ahoy_importer_streaming_SpotifyNative_nativeDisconnect(
    _: JNIEnv,
    _: JClass,
) {
    disconnect()
}
