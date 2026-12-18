use std::sync::{Once, RwLock};

use jni::objects::{GlobalRef, JValue};
use jni::JavaVM;
use log::{Level, LevelFilter, Log, Metadata, Record};

static INIT_LOGGER: Once = Once::new();
static LOG_TARGET: RwLock<Option<(JavaVM, GlobalRef)>> = RwLock::new(None);

struct AndroidNativeLogger;

impl Log for AndroidNativeLogger {
    fn enabled(&self, metadata: &Metadata<'_>) -> bool {
        let target = metadata.target();
        if target.starts_with("carspot_native")
            || target.starts_with("librespot_core")
            || target.starts_with("librespot_connect")
            || target.starts_with("librespot_playback")
            || target.starts_with("librespot_audio")
        {
            metadata.level() <= Level::Info
        } else {
            metadata.level() <= Level::Warn
        }
    }

    fn log(&self, record: &Record<'_>) {
        if !self.enabled(record.metadata()) {
            return;
        }

        let guard = match LOG_TARGET.read() {
            Ok(g) => g,
            Err(_) => return,
        };
        let Some((vm, callback)) = guard.as_ref() else {
            return;
        };

        let Ok(mut env) = vm.attach_current_thread() else {
            return;
        };

        let tag = record.target();
        let message = format!("[{}] {}", record.level(), record.args());

        let Ok(j_tag) = env.new_string(tag) else {
            let _ = env.exception_clear();
            return;
        };
        let Ok(j_msg) = env.new_string(&message) else {
            let _ = env.exception_clear();
            return;
        };

        let res = env.call_method(
            callback.as_obj(),
            "onNativeLog",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            &[JValue::Object(&j_tag), JValue::Object(&j_msg)],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }

    fn flush(&self) {}
}

static LOGGER_INSTANCE: AndroidNativeLogger = AndroidNativeLogger;

pub fn init(vm: JavaVM, callback: GlobalRef) {
    if let Ok(mut guard) = LOG_TARGET.write() {
        *guard = Some((vm, callback));
    }
    INIT_LOGGER.call_once(|| {
        let _ = log::set_logger(&LOGGER_INSTANCE);
        log::set_max_level(LevelFilter::Info);
    });
}
