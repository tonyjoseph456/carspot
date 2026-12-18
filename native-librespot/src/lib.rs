mod logger;
mod sink;

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use jni::objects::{GlobalRef, JByteBuffer, JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jlong, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use librespot_connect::{
    ConnectConfig, LoadContextOptions, LoadRequest, LoadRequestOptions, Options, PlayingTrack,
    Spirc,
};
use librespot_core::authentication::Credentials;
use librespot_core::cache::Cache;
use librespot_core::config::{DeviceType, SessionConfig};
use librespot_core::error::ErrorKind;
use librespot_core::session::Session;
use librespot_metadata::audio::UniqueFields;
use librespot_playback::config::{Bitrate, PlayerConfig};
use librespot_playback::mixer::softmixer::SoftMixer;
use librespot_playback::mixer::{Mixer, MixerConfig};
use librespot_playback::player::{Player, PlayerEvent};
use serde_json::json;

use crate::sink::AndroidAudioSink;

const KEYMASTER_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";
const AUDIO_CACHE_LIMIT_BYTES: u64 = 128 * 1024 * 1024;

struct ActiveEngine {
    spirc: Spirc,
    generation: u64,
}

static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
static ACTIVE_ENGINE: Mutex<Option<ActiveEngine>> = Mutex::new(None);
static ENGINE_GEN: AtomicU64 = AtomicU64::new(1);

fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("carspot-rt")
            .enable_all()
            .build()
            .expect("Failed to create tokio runtime")
    })
}

fn jstring_to_opt(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s)
        .ok()
        .map(String::from)
        .filter(|v| !v.is_empty())
}

fn emit_two_strings(vm: &JavaVM, callback: &GlobalRef, method: &str, a: &str, b: &str) {
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let Ok(ja) = env.new_string(a) else {
        let _ = env.exception_clear();
        return;
    };
    let Ok(jb) = env.new_string(b) else {
        let _ = env.exception_clear();
        return;
    };
    let res = env.call_method(
        callback.as_obj(),
        method,
        "(Ljava/lang/String;Ljava/lang/String;)V",
        &[JValue::Object(&ja), JValue::Object(&jb)],
    );
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

fn emit_one_string(vm: &JavaVM, callback: &GlobalRef, method: &str, a: &str) {
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let Ok(ja) = env.new_string(a) else {
        let _ = env.exception_clear();
        return;
    };
    let res = env.call_method(
        callback.as_obj(),
        method,
        "(Ljava/lang/String;)V",
        &[JValue::Object(&ja)],
    );
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

fn player_event_to_json(event: PlayerEvent) -> Option<String> {
    let payload = match event {
        PlayerEvent::TrackChanged { audio_item } => {
            let artist = audio_item.unique_fields.artists_display();
            let album = match &audio_item.unique_fields {
                UniqueFields::Track { album, .. } => album.clone(),
                UniqueFields::Local { album, .. } => album.clone().unwrap_or_default(),
                UniqueFields::Episode { show_name, .. } => show_name.clone(),
            };
            let art_url = audio_item
                .covers
                .iter()
                .max_by_key(|c| c.width)
                .map(|c| c.url.clone())
                .unwrap_or_default();
            json!({
                "type": "track_changed",
                "uri": audio_item.uri,
                "track_id": audio_item.track_id.to_uri(),
                "name": audio_item.name,
                "artist": artist,
                "album": album,
                "art_url": art_url,
                "duration_ms": audio_item.duration_ms as i64
            })
        }
        PlayerEvent::Playing {
            track_id,
            position_ms,
            ..
        } => json!({
            "type": "playing",
            "uri": track_id.to_uri(),
            "position_ms": position_ms as i64
        }),
        PlayerEvent::Paused {
            track_id,
            position_ms,
            ..
        } => json!({
            "type": "paused",
            "uri": track_id.to_uri(),
            "position_ms": position_ms as i64
        }),
        PlayerEvent::Stopped { track_id, .. } => json!({
            "type": "stopped",
            "uri": track_id.to_uri()
        }),
        PlayerEvent::Loading {
            track_id,
            position_ms,
            ..
        } => json!({
            "type": "loading",
            "uri": track_id.to_uri(),
            "position_ms": position_ms as i64
        }),
        PlayerEvent::PositionChanged {
            track_id,
            position_ms,
            ..
        }
        | PlayerEvent::PositionCorrection {
            track_id,
            position_ms,
            ..
        }
        | PlayerEvent::Seeked {
            track_id,
            position_ms,
            ..
        } => json!({
            "type": "position",
            "uri": track_id.to_uri(),
            "position_ms": position_ms as i64
        }),
        PlayerEvent::ShuffleChanged { shuffle } => json!({
            "type": "shuffle",
            "shuffle": shuffle
        }),
        PlayerEvent::RepeatChanged { context, track } => json!({
            "type": "repeat",
            "context": context,
            "track": track
        }),
        PlayerEvent::Unavailable { track_id, .. } => json!({
            "type": "unavailable",
            "uri": track_id.to_uri()
        }),
        PlayerEvent::SessionConnected { user_name, .. } => json!({
            "type": "session_connected",
            "user_name": user_name
        }),
        PlayerEvent::SessionDisconnected { .. } => json!({
            "type": "session_disconnected"
        }),
        _ => return None,
    };
    Some(payload.to_string())
}

fn shutdown_active_engine() -> u64 {
    let new_gen = ENGINE_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    if let Ok(mut guard) = ACTIVE_ENGINE.lock() {
        if let Some(prev) = guard.take() {
            let _ = prev.spirc.shutdown();
        }
    }
    new_gen
}

fn with_active_spirc<F>(f: F) -> jboolean
where
    F: FnOnce(&Spirc) -> bool,
{
    let Ok(guard) = ACTIVE_ENGINE.lock() else {
        return JNI_FALSE;
    };
    match guard.as_ref() {
        Some(active) if active.generation == ENGINE_GEN.load(Ordering::SeqCst) => {
            if f(&active.spirc) {
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        }
        _ => JNI_FALSE,
    }
}

fn build_load_options(
    offset_track_uri: Option<String>,
    position_ms: jlong,
    shuffle: jboolean,
    repeat_context: jboolean,
    repeat_track: jboolean,
    start_playing: jboolean,
) -> LoadRequestOptions {
    LoadRequestOptions {
        start_playing: start_playing != 0,
        seek_to: position_ms.clamp(0, u32::MAX as jlong) as u32,
        context_options: Some(LoadContextOptions::Options(Options {
            shuffle: shuffle != 0,
            repeat: repeat_context != 0,
            repeat_track: repeat_track != 0,
        })),
        playing_track: offset_track_uri.map(PlayingTrack::Uri),
    }
}

async fn try_connect_spirc(
    vm: &Arc<JavaVM>,
    callback: &GlobalRef,
    pcm_buffer_ref: &GlobalRef,
    pcm_ptr_addr: usize,
    pcm_cap: usize,
    device_id: &str,
    device_name: &str,
    creds_dir: &PathBuf,
    audio_dir: &PathBuf,
    tmp_dir: &PathBuf,
    credentials: Credentials,
    my_gen: u64,
) -> Result<(), (ErrorKind, String)> {
    let cache = Cache::new(
        Some(creds_dir),
        None::<&PathBuf>,
        Some(audio_dir),
        Some(AUDIO_CACHE_LIMIT_BYTES),
    )
    .map_err(|e| (e.kind, format!("Cache init failed: {e}")))?;

    let session_config = SessionConfig {
        client_id: KEYMASTER_CLIENT_ID.to_string(),
        device_id: device_id.to_string(),
        proxy: None,
        ap_port: None,
        tmp_dir: tmp_dir.clone(),
        autoplay: None,
    };

    let session = Session::new(session_config, Some(cache));

    let mixer: Arc<dyn Mixer> =
        Arc::new(SoftMixer::open(MixerConfig::default()).map_err(|e| {
            (e.kind, format!("SoftMixer init failed: {e}"))
        })?);

    let player_config = PlayerConfig {
        bitrate: Bitrate::Bitrate160,
        gapless: true,
        normalisation: true,
        position_update_interval: Some(Duration::from_millis(1000)),
        ..PlayerConfig::default()
    };

    let sink_vm = Arc::clone(vm);
    let sink_cb = callback.clone();
    let sink_buf = pcm_buffer_ref.clone();
    let player = Player::new(player_config, session.clone(), mixer.get_soft_volume(), move || {
        Box::new(AndroidAudioSink::new(
            sink_vm,
            sink_cb,
            sink_buf,
            pcm_ptr_addr as *mut u8,
            pcm_cap,
        ))
    });

    let mut event_rx = player.get_player_event_channel();
    let ev_vm = Arc::clone(vm);
    let ev_cb = callback.clone();
    let event_task = tokio::spawn(async move {
        while let Some(ev) = event_rx.recv().await {
            if ENGINE_GEN.load(Ordering::SeqCst) != my_gen {
                break;
            }
            if let Some(json_str) = player_event_to_json(ev) {
                emit_one_string(&ev_vm, &ev_cb, "onPlayerEvent", &json_str);
            }
        }
    });

    let connect_config = ConnectConfig {
        name: device_name.to_string(),
        device_type: DeviceType::Automobile,
        is_group: false,
        initial_volume: 65535,
        disable_volume: false,
        volume_steps: 64,
        emit_set_queue_events: false,
    };

    match Spirc::new(
        connect_config,
        session.clone(),
        credentials,
        player.clone(),
        mixer.clone(),
    )
    .await
    {
        Ok((spirc, spirc_task)) => {
            if ENGINE_GEN.load(Ordering::SeqCst) != my_gen {
                let _ = spirc.shutdown();
                event_task.abort();
                return Ok(());
            }

            if let Ok(mut guard) = ACTIVE_ENGINE.lock() {
                if ENGINE_GEN.load(Ordering::SeqCst) != my_gen {
                    let _ = spirc.shutdown();
                    event_task.abort();
                    return Ok(());
                }
                *guard = Some(ActiveEngine {
                    spirc,
                    generation: my_gen,
                });
            }

            let username = session.username();
            let disc_vm = Arc::clone(vm);
            let disc_cb = callback.clone();
            tokio::spawn(async move {
                spirc_task.await;
                event_task.abort();
                if ENGINE_GEN.load(Ordering::SeqCst) == my_gen {
                    if let Ok(mut guard) = ACTIVE_ENGINE.lock() {
                        if guard.as_ref().map(|a| a.generation) == Some(my_gen) {
                            *guard = None;
                        }
                    }
                    emit_one_string(&disc_vm, &disc_cb, "onDisconnected", "session_ended");
                }
            });

            emit_two_strings(vm, callback, "onReady", device_id, &username);
            Ok(())
        }
        Err(e) => {
            event_task.abort();
            Err((e.kind, format!("{e}")))
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    callback: JObject<'_>,
    pcm_buffer: JByteBuffer<'_>,
    device_id: JString<'_>,
    device_name: JString<'_>,
    cache_dir: JString<'_>,
    tmp_dir: JString<'_>,
    access_token: JString<'_>,
    clear_credentials: jboolean,
) -> jboolean {
    let Ok(raw_vm) = env.get_java_vm() else {
        return JNI_FALSE;
    };
    let vm = Arc::new(raw_vm);
    let Ok(callback_ref) = env.new_global_ref(callback) else {
        return JNI_FALSE;
    };
    let Ok(pcm_ptr) = env.get_direct_buffer_address(&pcm_buffer) else {
        return JNI_FALSE;
    };
    let Ok(pcm_cap) = env.get_direct_buffer_capacity(&pcm_buffer) else {
        return JNI_FALSE;
    };
    let Ok(pcm_buffer_ref) = env.new_global_ref(pcm_buffer) else {
        return JNI_FALSE;
    };

    let Some(device_id_str) = jstring_to_opt(&mut env, &device_id) else {
        return JNI_FALSE;
    };
    let device_name_str =
        jstring_to_opt(&mut env, &device_name).unwrap_or_else(|| "CarSpot Tbox".to_string());
    let Some(cache_dir_str) = jstring_to_opt(&mut env, &cache_dir) else {
        return JNI_FALSE;
    };
    let tmp_dir_str =
        jstring_to_opt(&mut env, &tmp_dir).unwrap_or_else(|| cache_dir_str.clone());
    let access_token_opt = jstring_to_opt(&mut env, &access_token);

    if let Ok(logger_vm) = env.get_java_vm() {
        logger::init(logger_vm, callback_ref.clone());
    }

    let my_gen = shutdown_active_engine();
    let pcm_ptr_addr = pcm_ptr as usize;
    let should_clear = clear_credentials != 0;

    runtime().spawn(async move {
        let creds_dir = PathBuf::from(&cache_dir_str).join("creds");
        let audio_dir = PathBuf::from(&cache_dir_str).join("audio");
        let tmp_path = PathBuf::from(&tmp_dir_str);

        let _ = fs::create_dir_all(&creds_dir);
        let _ = fs::create_dir_all(&audio_dir);
        let _ = fs::create_dir_all(&tmp_path);

        let creds_file = creds_dir.join("credentials.json");
        if should_clear {
            let _ = fs::remove_file(&creds_file);
        }

        let cached_creds = Cache::new(
            Some(&creds_dir),
            None::<&PathBuf>,
            None::<&PathBuf>,
            None,
        )
        .ok()
        .and_then(|c| c.credentials());

        let (primary_creds, used_cache) = if let Some(c) = cached_creds {
            (c, true)
        } else if let Some(ref token) = access_token_opt {
            (Credentials::with_access_token(token), false)
        } else {
            emit_two_strings(
                &vm,
                &callback_ref,
                "onError",
                "auth_required",
                "No cached Spotify credentials or access token",
            );
            return;
        };

        let first_attempt = try_connect_spirc(
            &vm,
            &callback_ref,
            &pcm_buffer_ref,
            pcm_ptr_addr,
            pcm_cap,
            &device_id_str,
            &device_name_str,
            &creds_dir,
            &audio_dir,
            &tmp_path,
            primary_creds,
            my_gen,
        )
        .await;

        if ENGINE_GEN.load(Ordering::SeqCst) != my_gen {
            return;
        }

        match first_attempt {
            Ok(()) => {}
            Err((kind, msg)) => {
                if used_cache {
                    if let Some(ref token) = access_token_opt {
                        log::warn!(
                            "Cached librespot connect failed ({msg}); removing cache and retrying with OAuth token"
                        );
                        let _ = fs::remove_file(&creds_file);
                        let retry = try_connect_spirc(
                            &vm,
                            &callback_ref,
                            &pcm_buffer_ref,
                            pcm_ptr_addr,
                            pcm_cap,
                            &device_id_str,
                            &device_name_str,
                            &creds_dir,
                            &audio_dir,
                            &tmp_path,
                            Credentials::with_access_token(token),
                            my_gen,
                        )
                        .await;
                        if let Err((retry_kind, retry_msg)) = retry {
                            let err_type = if matches!(
                                retry_kind,
                                ErrorKind::Unauthenticated | ErrorKind::PermissionDenied
                            ) || retry_msg.contains("BadCredentials")
                            {
                                "authentication_error"
                            } else {
                                "connect_error"
                            };
                            emit_two_strings(&vm, &callback_ref, "onError", err_type, &retry_msg);
                        }
                        return;
                    }
                }

                let err_type = if matches!(
                    kind,
                    ErrorKind::Unauthenticated | ErrorKind::PermissionDenied
                ) || msg.contains("BadCredentials")
                {
                    "authentication_error"
                } else {
                    "connect_error"
                };
                emit_two_strings(&vm, &callback_ref, "onError", err_type, &msg);
            }
        }
    });

    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeLoadContext(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    context_uri: JString<'_>,
    offset_track_uri: JString<'_>,
    position_ms: jlong,
    shuffle: jboolean,
    repeat_context: jboolean,
    repeat_track: jboolean,
    start_playing: jboolean,
) -> jboolean {
    let Some(ctx_uri) = jstring_to_opt(&mut env, &context_uri) else {
        return JNI_FALSE;
    };
    let offset_uri = jstring_to_opt(&mut env, &offset_track_uri);
    let options = build_load_options(
        offset_uri,
        position_ms,
        shuffle,
        repeat_context,
        repeat_track,
        start_playing,
    );
    let req = LoadRequest::from_context_uri(ctx_uri, options);
    with_active_spirc(|spirc| spirc.activate().is_ok() && spirc.load(req).is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeLoadTracks(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    track_uris: JObjectArray<'_>,
    offset_track_uri: JString<'_>,
    position_ms: jlong,
    shuffle: jboolean,
    repeat_context: jboolean,
    repeat_track: jboolean,
    start_playing: jboolean,
) -> jboolean {
    if track_uris.is_null() {
        return JNI_FALSE;
    }
    let Ok(len) = env.get_array_length(&track_uris) else {
        return JNI_FALSE;
    };
    let mut uris = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        let Ok(elem) = env.get_object_array_element(&track_uris, i) else {
            let _ = env.exception_clear();
            continue;
        };
        let jstr = JString::from(elem);
        if let Some(uri) = jstring_to_opt(&mut env, &jstr) {
            uris.push(uri);
        }
    }
    if uris.is_empty() {
        return JNI_FALSE;
    }
    let offset_uri = jstring_to_opt(&mut env, &offset_track_uri);
    let options = build_load_options(
        offset_uri,
        position_ms,
        shuffle,
        repeat_context,
        repeat_track,
        start_playing,
    );
    let req = LoadRequest::from_tracks(uris, options);
    with_active_spirc(|spirc| spirc.activate().is_ok() && spirc.load(req).is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativePlay(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    with_active_spirc(|spirc| spirc.activate().is_ok() && spirc.play().is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativePause(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    with_active_spirc(|spirc| spirc.pause().is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeNext(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    with_active_spirc(|spirc| spirc.next().is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativePrevious(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    with_active_spirc(|spirc| spirc.prev().is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeSeek(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    position_ms: jlong,
) -> jboolean {
    let pos = position_ms.clamp(0, u32::MAX as jlong) as u32;
    with_active_spirc(|spirc| spirc.set_position_ms(pos).is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeSetShuffle(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    enabled: jboolean,
) -> jboolean {
    with_active_spirc(|spirc| spirc.shuffle(enabled != 0).is_ok())
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeSetRepeat(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    repeat_context: jboolean,
    repeat_track: jboolean,
) -> jboolean {
    with_active_spirc(|spirc| {
        spirc.repeat(repeat_context != 0).is_ok() && spirc.repeat_track(repeat_track != 0).is_ok()
    })
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeStop(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let _ = shutdown_active_engine();
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeHasCachedCredentials(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    cache_dir: JString<'_>,
) -> jboolean {
    let Some(dir) = jstring_to_opt(&mut env, &cache_dir) else {
        return JNI_FALSE;
    };
    let creds_file = PathBuf::from(dir).join("creds").join("credentials.json");
    match fs::metadata(creds_file) {
        Ok(m) if m.len() > 0 => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_carspot_player_player_NativePlayerEngine_nativeClearCachedCredentials(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    cache_dir: JString<'_>,
) {
    if let Some(dir) = jstring_to_opt(&mut env, &cache_dir) {
        let creds_file = PathBuf::from(dir).join("creds").join("credentials.json");
        let _ = fs::remove_file(creds_file);
    }
}
