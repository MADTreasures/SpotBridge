//! JNI bridge to `org.spotbridge.Native`.

use std::{
    ffi::CString,
    os::raw::{c_char, c_int},
    path::PathBuf,
    sync::OnceLock,
};

use jni::{
    objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue},
    sys::{jboolean, jint, JNI_FALSE, JNI_TRUE},
    JNIEnv, JavaVM,
};

use crate::engine::{mark_started, Cmd, Config, Engine, Host};

#[link(name = "log")]
extern "C" {
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

fn logcat(prio: c_int, line: &str) {
    if let (Ok(tag), Ok(text)) = (CString::new("SpotBridge"), CString::new(line.replace('\0', " "))) {
        unsafe {
            __android_log_write(prio, tag.as_ptr(), text.as_ptr());
        }
    }
}

struct JavaHost {
    vm: JavaVM,
    listener: GlobalRef,
    audio_buf: GlobalRef,
    audio_buf_len: usize,
}

impl JavaHost {
    /// Runs `f` with a JNI environment for the current (native) thread.
    fn with_env(&self, f: impl FnOnce(&mut JNIEnv, &JObject)) {
        // Threads stay attached until they exit; the local frame releases whatever
        // references a callback created.
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            f(env, self.listener.as_obj());
            Ok(())
        });
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }

    fn call_void(&self, name: &str) {
        self.with_env(|env, listener| {
            let _ = env.call_method(listener, name, "()V", &[]);
        });
    }
}

impl Host for JavaHost {
    fn event(&self, json: &str) {
        self.with_env(|env, listener| {
            if let Ok(s) = env.new_string(json) {
                let _ = env.call_method(
                    listener,
                    "onEvent",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&s)],
                );
            }
        });
    }

    fn result(&self, id: i32, ok: bool, data: &[u8]) {
        self.with_env(|env, listener| {
            if let Ok(array) = env.byte_array_from_slice(data) {
                let _ = env.call_method(
                    listener,
                    "onResult",
                    "(IZ[B)V",
                    &[
                        JValue::Int(id),
                        JValue::Bool(if ok { JNI_TRUE } else { JNI_FALSE }),
                        JValue::Object(&array),
                    ],
                );
            }
        });
    }

    fn mdns_start(&self, name: &str, port: u16) {
        self.with_env(|env, listener| {
            if let Ok(s) = env.new_string(name) {
                let _ = env.call_method(
                    listener,
                    "mdnsStart",
                    "(Ljava/lang/String;I)V",
                    &[JValue::Object(&s), JValue::Int(port as jint)],
                );
            }
        });
    }

    fn mdns_stop(&self) {
        self.call_void("mdnsStop");
    }

    fn audio_start(&self) {
        self.call_void("audioStart");
    }

    fn audio_stop(&self) {
        self.call_void("audioStop");
    }

    fn audio_write(&self, pcm: &[i16]) {
        // Android runs little endian on every ABI, which is what AudioTrack expects.
        let bytes: &[i8] =
            unsafe { std::slice::from_raw_parts(pcm.as_ptr().cast::<i8>(), pcm.len() * 2) };
        self.with_env(|env, listener| {
            // A borrowed view of the global reference; it owns nothing.
            let array = unsafe { JByteArray::from_raw(self.audio_buf.as_obj().as_raw()) };
            for chunk in bytes.chunks(self.audio_buf_len) {
                if env.set_byte_array_region(&array, 0, chunk).is_err() {
                    break;
                }
                if env
                    .call_method(
                        listener,
                        "audioWrite",
                        "(I)V",
                        &[JValue::Int(chunk.len() as jint)],
                    )
                    .is_err()
                {
                    let _ = env.exception_clear();
                    break;
                }
            }
        });
    }

    fn log(&self, level: log::Level, line: &str) {
        let prio = match level {
            log::Level::Error => 6,
            log::Level::Warn => 5,
            log::Level::Info => 4,
            _ => 3,
        };
        logcat(prio, line);
        self.with_env(|env, listener| {
            if let Ok(s) = env.new_string(line) {
                let _ = env.call_method(
                    listener,
                    "onLog",
                    "(ILjava/lang/String;)V",
                    &[JValue::Int(prio), JValue::Object(&s)],
                );
            }
        });
    }
}

static ENGINE: OnceLock<Engine> = OnceLock::new();

fn string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn send(cmd: Cmd) {
    if let Some(engine) = ENGINE.get() {
        engine.send(cmd);
    }
}

#[no_mangle]
pub extern "system" fn Java_org_spotbridge_Native_start<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    files_dir: JString<'l>,
    cache_dir: JString<'l>,
    device_name: JString<'l>,
    device_id: JString<'l>,
    bitrate: jint,
    listener: JObject<'l>,
    audio_buf: JByteArray<'l>,
) -> jboolean {
    if !mark_started() {
        return JNI_FALSE;
    }

    std::panic::set_hook(Box::new(|info| {
        logcat(6, &format!("panic: {info}"));
    }));

    let cache_dir = PathBuf::from(string(&mut env, &cache_dir));
    // There is no usable system-wide temporary directory for apps on Android.
    std::env::set_var("TMPDIR", cache_dir.join("tmp"));

    let config = Config {
        files_dir: PathBuf::from(string(&mut env, &files_dir)),
        cache_dir,
        device_name: string(&mut env, &device_name),
        device_id: string(&mut env, &device_id),
        bitrate: bitrate as u32,
    };

    let host = (|| -> jni::errors::Result<JavaHost> {
        Ok(JavaHost {
            vm: env.get_java_vm()?,
            listener: env.new_global_ref(&listener)?,
            audio_buf_len: env.get_array_length(&audio_buf)? as usize,
            audio_buf: env.new_global_ref(&audio_buf)?,
        })
    })();

    match host {
        Ok(host) if host.audio_buf_len >= 2 => match Engine::start(config, Box::new(host)) {
            Some(engine) => {
                let _ = ENGINE.set(engine);
                JNI_TRUE
            }
            None => JNI_FALSE,
        },
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_org_spotbridge_Native_command<'l>(
    _env: JNIEnv<'l>,
    _class: JClass<'l>,
    cmd: jint,
    arg: jint,
) {
    let cmd = match cmd {
        1 => Cmd::Play,
        2 => Cmd::Pause,
        3 => Cmd::PlayPause,
        4 => Cmd::Next,
        5 => Cmd::Prev,
        6 => Cmd::Seek(arg.max(0) as u32),
        7 => Cmd::Shuffle(arg != 0),
        8 => Cmd::Repeat(arg != 0),
        9 => Cmd::Logout,
        10 => Cmd::Shutdown,
        11 => {
            crate::engine::test_tone();
            return;
        }
        _ => return,
    };
    send(cmd);
}

#[no_mangle]
pub extern "system" fn Java_org_spotbridge_Native_load<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    spec: JString<'l>,
) {
    let spec = string(&mut env, &spec);
    send(Cmd::Load(spec));
}

#[no_mangle]
pub extern "system" fn Java_org_spotbridge_Native_request<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    id: jint,
    kind: JString<'l>,
    arg: JString<'l>,
) {
    let kind = string(&mut env, &kind);
    let arg = string(&mut env, &arg);
    send(Cmd::Request { id, kind, arg });
}
