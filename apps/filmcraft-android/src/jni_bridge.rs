//! JNI entrypoint (`android_main`) and `FilmCraftActivity` bridge.
//!
//! All `unsafe` required by Android's `NativeActivity` C ABI symbol export lives strictly in this
//! module with explicit `// SAFETY:` comments.

#![allow(unsafe_code)]

use std::sync::{Mutex, OnceLock};

use jni::JNIEnv;
use jni::JavaVM;
use jni::objects::{GlobalRef, JClass, JFloatArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use winit::platform::android::activity::AndroidApp;

use crate::files::SafBridge;
use crate::shell;
use crate::stylus::{MotionBatch, unpack_samples};

struct ActivityHandle {
    vm: JavaVM,
    activity: GlobalRef,
}

static ACTIVITY: OnceLock<Mutex<Option<ActivityHandle>>> = OnceLock::new();

fn activity_slot() -> &'static Mutex<Option<ActivityHandle>> {
    ACTIVITY.get_or_init(|| Mutex::new(None))
}

fn with_activity<R>(f: impl FnOnce(&mut JNIEnv<'_>, &JObject) -> Result<R, String>) -> Result<R, String> {
    let guard = activity_slot().lock().unwrap_or_else(|e| e.into_inner());
    let Some(handle) = guard.as_ref() else {
        return Err("Android Activity is not registered yet".into());
    };
    let mut env = handle.vm.attach_current_thread().map_err(|e| e.to_string())?;
    f(&mut env, handle.activity.as_obj())
}

pub struct JniSafBridge;

impl SafBridge for JniSafBridge {
    fn launch_open(&self, ticket: u64, multiple: bool, mime_types: &[String]) {
        let joined = mime_types.join(",");
        let _ = with_activity(|env, act| {
            let mimes = env.new_string(&joined).map_err(|e| e.to_string())?;
            let mimes_obj = JObject::from(mimes);
            env.call_method(
                act,
                "openSafPicker",
                "(JZLjava/lang/String;)V",
                &[JValue::Long(ticket as jlong), JValue::Bool(jboolean::from(multiple)), JValue::Object(&mimes_obj)],
            )
            .map_err(|e| e.to_string())?;
            Ok(())
        });
    }

    fn launch_save(&self, ticket: u64, file_name: &str, mime_type: &str) {
        let _ = with_activity(|env, act| {
            let name = env.new_string(file_name).map_err(|e| e.to_string())?;
            let mime = env.new_string(mime_type).map_err(|e| e.to_string())?;
            let name_obj = JObject::from(name);
            let mime_obj = JObject::from(mime);
            env.call_method(
                act,
                "saveSafPicker",
                "(JLjava/lang/String;Ljava/lang/String;)V",
                &[JValue::Long(ticket as jlong), JValue::Object(&name_obj), JValue::Object(&mime_obj)],
            )
            .map_err(|e| e.to_string())?;
            Ok(())
        });
    }

    fn launch_folder(&self, ticket: u64) {
        let _ = with_activity(|env, act| {
            env.call_method(act, "openSafFolderPicker", "(J)V", &[JValue::Long(ticket as jlong)])
                .map_err(|e| e.to_string())?;
            Ok(())
        });
    }
}

pub fn get_files_dir() -> Option<String> {
    with_activity(|env, act| {
        let val = env.call_method(act, "getAppFilesDir", "()Ljava/lang/String;", &[]).map_err(|e| e.to_string())?;
        let obj = val.l().map_err(|e| e.to_string())?;
        if obj.is_null() {
            return Ok(None);
        }
        let jstr = JString::from(obj);
        let text: String = env.get_string(&jstr).map_err(|e| e.to_string())?.into();
        Ok(Some(text))
    })
    .ok()
    .flatten()
}

pub fn set_soft_keyboard_visible(visible: bool) {
    let _ = with_activity(|env, act| {
        env.call_method(act, "setSoftKeyboardVisible", "(Z)V", &[JValue::Bool(jboolean::from(visible))])
            .map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn perform_haptic(kind: i32) {
    let _ = with_activity(|env, act| {
        env.call_method(act, "performHaptic", "(I)V", &[JValue::Int(kind)]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn set_keep_screen_on(keep_on: bool) {
    let _ = with_activity(|env, act| {
        env.call_method(act, "setKeepScreenOn", "(Z)V", &[JValue::Bool(jboolean::from(keep_on))]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn handle_link_action(action: i32) {
    let _ = with_activity(|env, act| {
        env.call_method(act, "handleLinkAction", "(I)V", &[jni::objects::JValue::Int(action)]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn open_shared_fonts_picker() {
    let _ = with_activity(|env, act| {
        env.call_method(act, "openSharedFontsPicker", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn set_clipboard_text(text: &str) -> Result<(), String> {
    with_activity(|env, act| {
        let s = env.new_string(text).map_err(|e| e.to_string())?;
        let obj = JObject::from(s);
        env.call_method(act, "setClipboardText", "(Ljava/lang/String;)V", &[JValue::Object(&obj)])
            .map_err(|e| e.to_string())?;
        Ok(())
    })
}

pub fn get_clipboard_text() -> Option<String> {
    with_activity(|env, act| {
        let val = env.call_method(act, "getClipboardText", "()Ljava/lang/String;", &[]).map_err(|e| e.to_string())?;
        let obj = val.l().map_err(|e| e.to_string())?;
        if obj.is_null() {
            return Ok(None);
        }
        let jstr = JString::from(obj);
        let text: String = env.get_string(&jstr).map_err(|e| e.to_string())?.into();
        Ok(Some(text))
    })
    .ok()
    .flatten()
}

pub fn open_url(url: &str) -> Result<(), String> {
    with_activity(|env, act| {
        let u = env.new_string(url).map_err(|e| e.to_string())?;
        let obj = JObject::from(u);
        env.call_method(act, "openExternalUrl", "(Ljava/lang/String;)V", &[JValue::Object(&obj)])
            .map_err(|e| e.to_string())?;
        Ok(())
    })
}

// SAFETY: `android_activity` looks up the unmangled `android_main` symbol from `libfilmcraft_android.so`.
#[unsafe(no_mangle)]
pub fn android_main(app: AndroidApp) {
    android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("FilmCraft"));
    if let Err(err) = shell::run_android(app) {
        log::error!("FilmCraft Android failed: {err}");
    }
}

// SAFETY: Called by `FilmCraftActivity` via JNI with a valid `JNIEnv` and `activity` reference.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeRegisterActivity(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    activity: JObject<'_>,
) {
    let Ok(vm) = env.get_java_vm() else { return };
    let Ok(global) = env.new_global_ref(activity) else { return };
    *activity_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(ActivityHandle { vm, activity: global });
}

// SAFETY: Called by `FilmCraftActivity` via JNI with a valid `jfloatArray` of packed 5-float samples.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnPointerBatch(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    action: jint,
    pointer_id: jint,
    tool_type: jint,
    buttons: jint,
    samples: JFloatArray<'_>,
) {
    let Ok(len) = env.get_array_length(&samples) else { return };
    if len <= 0 {
        return;
    }
    let mut buf = vec![0.0_f32; len as usize];
    if env.get_float_array_region(&samples, 0, &mut buf).is_err() {
        return;
    }
    let unpacked = unpack_samples(&buf);
    if unpacked.is_empty() {
        return;
    }
    shell::hub().push_motion(MotionBatch { action, pointer_id, tool_type, buttons, samples: unpacked });
}

// SAFETY: Called by `FilmCraftActivity` via JNI when the IME commits text.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnTextCommit(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    text: JString<'_>,
) {
    if let Ok(s) = env.get_string(&text) {
        shell::hub().push_text_commit(s.into());
    }
}

// SAFETY: Called by `FilmCraftActivity` via JNI on hardware/IME key events.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnKeyEvent(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_code: jint,
    pressed: jboolean,
    meta_state: jint,
) {
    shell::hub().push_key(key_code, pressed != 0, meta_state);
}

// SAFETY: Called by `FilmCraftActivity` via JNI when an external hardware keyboard connects or disconnects.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnHardwareKeyboardChanged(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    connected: jboolean,
) {
    shell::hub().set_hardware_keyboard(connected != 0);
}

// SAFETY: Called by `FilmCraftActivity` via JNI when files are shared or opened via Android Intent.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnIncomingFiles(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    paths_arr: JObjectArray<'_>,
) {
    if paths_arr.is_null() {
        return;
    }
    let count = env.get_array_length(&paths_arr).unwrap_or(0);
    let mut out = Vec::new();
    for idx in 0..count {
        if let Ok(elem) = env.get_object_array_element(&paths_arr, idx)
            && !elem.is_null()
            && let Ok(s) = env.get_string(&JString::from(elem))
        {
            out.push(String::from(s));
        }
    }
    if !out.is_empty() {
        shell::hub().push_incoming_files(out);
    }
}

// SAFETY: Called by `FilmCraftActivity` via JNI from `onPause` to flush tablet UI/session state.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnAppPause(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    shell::hub().request_pause_flush();
}

// SAFETY: Called by `FilmCraftActivity` via JNI after shared fonts finish mirroring to disk.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnFontsSynced(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    paths_arr: JObjectArray<'_>,
) {
    if paths_arr.is_null() {
        return;
    }
    let count = env.get_array_length(&paths_arr).unwrap_or(0);
    let mut paths = Vec::new();
    for idx in 0..count {
        if let Ok(elem) = env.get_object_array_element(&paths_arr, idx)
            && !elem.is_null()
            && let Ok(s) = env.get_string(&JString::from(elem))
        {
            paths.push(String::from(s));
        }
    }
    if paths.is_empty() {
        return;
    }
    std::thread::spawn(move || {
        for p in paths {
            if let Ok(bytes) = std::fs::read(&p) {
                let _ = filmcraft_text::fonts::add_font_data(bytes);
            }
        }
        shell::hub().wake();
    });
}

// SAFETY: Called by `FilmCraftActivity` via JNI when SAF open picker returns mirrored local paths.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnSafOpened(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    ticket: jlong,
    local_paths: JObjectArray<'_>,
) {
    let hub = shell::hub();
    let Some(files) = hub.files() else { return };
    let count = env.get_array_length(&local_paths).unwrap_or(0).max(0);
    let mut paths = Vec::with_capacity(count as usize);
    for idx in 0..count {
        let Ok(path_obj) = env.get_object_array_element(&local_paths, idx) else { continue };
        let path_jstr = JString::from(path_obj);
        let Ok(path_s) = env.get_string(&path_jstr) else { continue };
        paths.push(path_s.into());
    }
    files.on_saf_opened(ticket as u64, paths);
}

// SAFETY: Called by `FilmCraftActivity` via JNI when SAF save picker returns a mirror path.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnSafSaved(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    ticket: jlong,
    local_path: JString<'_>,
) {
    let hub = shell::hub();
    let Some(files) = hub.files() else { return };
    let Ok(path_s) = env.get_string(&local_path) else { return };
    files.on_saf_saved(ticket as u64, path_s.into());
}

// SAFETY: Called by `FilmCraftActivity` via JNI when SAF picker is cancelled.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnSafCancelled(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    ticket: jlong,
) {
    if let Some(files) = shell::hub().files() {
        files.on_saf_cancelled(ticket as u64);
    }
}

pub fn start_audio_out(sample_rate: u32, channels: i32) -> Result<(), String> {
    with_activity(|env, act| {
        env.call_method(
            act,
            "startAudioOut",
            "(II)V",
            &[JValue::Int(sample_rate as jint), JValue::Int(channels as jint)],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    })
}

pub fn stop_audio_out() {
    let _ = with_activity(|env, act| {
        env.call_method(act, "stopAudioOut", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

// SAFETY: Called by `FilmCraftActivity`'s dedicated `AudioTrack` thread to pull interleaved f32 PCM.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeAudioFill(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    out_array: JFloatArray<'_>,
    playback_head_frames: jlong,
) {
    let Ok(len) = env.get_array_length(&out_array) else { return };
    if len <= 0 {
        return;
    }
    let mut buf = vec![0.0_f32; len as usize];
    crate::audio::fill_audio_buffer(&mut buf, playback_head_frames.max(0) as u64);
    let _ = env.set_float_array_region(&out_array, 0, &buf);
}

// SAFETY: Called by `FilmCraftActivity` via JNI when display cutout / safe-area insets change.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_filmcraft_FilmCraftActivity_nativeOnSafeAreaInsets(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    left: jint,
    top: jint,
    right: jint,
    bottom: jint,
) {
    shell::hub().set_safe_area_insets([left.max(0) as f32, top.max(0) as f32, right.max(0) as f32, bottom.max(0) as f32]);
}
