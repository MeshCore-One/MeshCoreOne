use std::collections::VecDeque;
use std::ffi::CString;
use std::fmt;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use tracing::field::{Field, Visit};
use tracing::{Event, Level, Subscriber};
use tracing_subscriber::layer::{Context, Layer};
use tracing_subscriber::prelude::*;
use tracing_subscriber::registry::LookupSpan;

pub const DIAGNOSTICS_RING_CAPACITY: usize = 256;

static GLOBAL_RING: OnceLock<Arc<Mutex<VecDeque<String>>>> = OnceLock::new();
static LOGGING_INIT: OnceLock<()> = OnceLock::new();

fn global_ring() -> &'static Arc<Mutex<VecDeque<String>>> {
    GLOBAL_RING.get_or_init(|| {
        Arc::new(Mutex::new(VecDeque::with_capacity(
            DIAGNOSTICS_RING_CAPACITY,
        )))
    })
}

pub fn init_logging_once() {
    LOGGING_INIT.get_or_init(|| {
        let subscriber =
            tracing_subscriber::registry().with(RedactingLayer::new(Arc::clone(global_ring())));
        let _ = tracing::subscriber::set_global_default(subscriber);
    });
}

pub fn diagnostics_log_snapshot_lines() -> Vec<String> {
    crate::error::lock_unpoisoned(global_ring())
        .iter()
        .cloned()
        .collect()
}

pub fn clear_diagnostics_log_ring_lines() {
    crate::error::lock_unpoisoned(global_ring()).clear();
}

struct RedactingVisitor {
    allow_bare_message: bool,
    msg: Option<String>,
    fields: Vec<(String, String)>,
}

impl RedactingVisitor {
    fn new(allow_bare_message: bool) -> Self {
        Self {
            allow_bare_message,
            msg: None,
            fields: Vec::new(),
        }
    }

    fn record_value(&mut self, field: &Field, value: impl fmt::Display) {
        if field.name() == "public.msg" || (self.allow_bare_message && field.name() == "message") {
            self.msg = Some(value.to_string());
        } else if let Some(pub_name) = field.name().strip_prefix("public.") {
            self.fields.push((pub_name.to_string(), value.to_string()));
        } else {
            self.fields
                .push((field.name().to_string(), "<private>".to_string()));
        }
    }
}

impl Visit for RedactingVisitor {
    fn record_i64(&mut self, field: &Field, value: i64) {
        self.record_value(field, value);
    }
    fn record_u64(&mut self, field: &Field, value: u64) {
        self.record_value(field, value);
    }
    fn record_i128(&mut self, field: &Field, value: i128) {
        self.record_value(field, value);
    }
    fn record_u128(&mut self, field: &Field, value: u128) {
        self.record_value(field, value);
    }
    fn record_bool(&mut self, field: &Field, value: bool) {
        self.record_value(field, value);
    }
    fn record_f64(&mut self, field: &Field, value: f64) {
        self.record_value(field, value);
    }
    fn record_str(&mut self, field: &Field, value: &str) {
        self.record_value(field, value);
    }
    fn record_error(&mut self, field: &Field, value: &(dyn std::error::Error + 'static)) {
        self.record_value(field, value);
    }
    fn record_debug(&mut self, field: &Field, value: &dyn fmt::Debug) {
        self.record_value(field, format_args!("{value:?}"));
    }
}

pub struct RedactingLayer {
    ring: Arc<Mutex<VecDeque<String>>>,
}

impl RedactingLayer {
    pub fn new(ring: Arc<Mutex<VecDeque<String>>>) -> Self {
        Self { ring }
    }

    fn format_event(event: &Event<'_>) -> (Level, String) {
        let allow_bare_message = event.metadata().fields().field("public.msg").is_none();
        let mut v = RedactingVisitor::new(allow_bare_message);
        event.record(&mut v);
        let mut line = v.msg.unwrap_or_default();
        for (k, val) in v.fields {
            if !line.is_empty() {
                line.push(' ');
            }
            line.push_str(&format!("{k}={val}"));
        }
        let scrubbed = mc1_codecs::log_redaction::redact_text(&line);
        (*event.metadata().level(), scrubbed)
    }

    fn format_ring_entry(level: Level, line: &str) -> String {
        let ts_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_millis());
        let secs = ts_ms / 1_000;
        let millis = ts_ms % 1_000;
        format!("{secs}.{millis:03} [{level}] {line}")
    }

    fn push_ring(&self, line: String) {
        let mut guard = crate::error::lock_unpoisoned(&self.ring);
        if guard.len() >= DIAGNOSTICS_RING_CAPACITY {
            guard.pop_front();
        }
        guard.push_back(line);
    }
}

impl<S> Layer<S> for RedactingLayer
where
    S: Subscriber + for<'a> LookupSpan<'a>,
{
    fn on_event(&self, event: &Event<'_>, _ctx: Context<'_, S>) {
        let (level, line) = Self::format_event(event);
        emit_platform_log(level, &line);
        self.push_ring(Self::format_ring_entry(level, &line));
    }
}

fn sanitize_c_string(s: &str) -> CString {
    let sanitized: String = s.chars().map(|c| if c == '\0' { ' ' } else { c }).collect();
    CString::new(sanitized).unwrap_or_default()
}

#[cfg(target_vendor = "apple")]
mod apple_log {
    use super::*;
    use std::ffi::{c_char, c_void};

    #[repr(transparent)]
    #[derive(Clone, Copy)]
    struct OsLog(*mut c_void);

    // SAFETY: Apple os_log_t handles are immutable OS objects safe to share across threads.
    unsafe impl Send for OsLog {}
    // SAFETY: Apple os_log_t handles are immutable OS objects safe to share across threads.
    unsafe impl Sync for OsLog {}

    unsafe extern "C" {
        fn mc1_os_log_create(subsystem: *const c_char, category: *const c_char) -> *mut c_void;
        fn mc1_os_log_public(log: *mut c_void, level: u8, msg: *const c_char);
    }

    static OS_LOG_HANDLE: OnceLock<OsLog> = OnceLock::new();

    pub fn emit(level: Level, line: &str) {
        let handle = *OS_LOG_HANDLE.get_or_init(|| {
            let sub = c"com.mc1.rust";
            let cat = c"mc1";
            // SAFETY: static NUL-terminated C strings passed to os_log_create.
            OsLog(unsafe { mc1_os_log_create(sub.as_ptr(), cat.as_ptr()) })
        });
        let os_level: u8 = match level {
            Level::ERROR => 0x10,
            Level::WARN => 0x00,
            Level::INFO => 0x01,
            Level::DEBUG | Level::TRACE => 0x02,
        };
        let cstr = sanitize_c_string(line);
        // SAFETY: handle comes from mc1_os_log_create; cstr is a valid NUL-terminated CString.
        unsafe {
            mc1_os_log_public(handle.0, os_level, cstr.as_ptr());
        }
    }
}

#[cfg(target_os = "android")]
mod android_log {
    use super::*;
    use std::ffi::{c_char, c_int};

    unsafe extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    pub fn emit(level: Level, line: &str) {
        let prio: c_int = match level {
            Level::ERROR => 6,
            Level::WARN => 5,
            Level::INFO => 4,
            Level::DEBUG => 3,
            Level::TRACE => 2,
        };
        let cstr = sanitize_c_string(line);
        // SAFETY: static C tag and valid CString passed to NDK __android_log_write.
        unsafe {
            let _ = __android_log_write(prio, c"MC1Rust".as_ptr(), cstr.as_ptr());
        }
    }
}

fn emit_platform_log(level: Level, line: &str) {
    #[cfg(target_vendor = "apple")]
    apple_log::emit(level, line);
    #[cfg(target_os = "android")]
    android_log::emit(level, line);
    #[cfg(not(any(target_vendor = "apple", target_os = "android")))]
    let _ = (level, line);
}
