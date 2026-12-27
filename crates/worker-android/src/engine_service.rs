//! JNI entry points for the `:llm` process (`dev.bicycle.app.NativeEngine`).
//!
//! One `LlamaEngine` per handle, owned by this process. Generation runs on the
//! Binder thread that called in; tokens are streamed back to Kotlin through
//! the `ILlmCallback` object passed to [`generate`]. `stop` only flips an
//! atomic flag, so it never waits for the engine lock.

use std::{
    collections::HashMap,
    sync::{
        LazyLock, Mutex,
        atomic::{AtomicBool, AtomicI64, Ordering},
    },
};

use bicycle_worker_core::engine::{Engine, EngineError, EngineToken, GenStats, GenerateInput};
use bicycle_worker_llama::{KvCacheType, LlamaEngine, LoadTuning, ModelLoadMode};
use jni::{
    JNIEnv,
    objects::{JClass, JObject, JString},
    sys::{jlong, jstring},
};
use serde_json::json;

use crate::wire::WireGenerate;

type SharedEngine = std::sync::Arc<Mutex<LlamaEngine>>;

static ENGINES: LazyLock<Mutex<HashMap<i64, SharedEngine>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
static NEXT_ENGINE: AtomicI64 = AtomicI64::new(1);
static ACTIVE_ABORTS: LazyLock<Mutex<HashMap<i64, std::sync::Arc<AtomicBool>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

// Mirrors of the engine's active model and resolved tuning, maintained outside
// the engine mutex. Generation holds that mutex for its whole run, so the
// status queries below (`activeModel` / `resolvedConfig`) must not block on it:
// they report the cached value instead (the app polls them every second and a
// stalled query used to time out and kill a slow phone generation).
static ACTIVE_MODELS: LazyLock<Mutex<HashMap<i64, String>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
static RESOLVED_CONFIGS: LazyLock<Mutex<HashMap<i64, String>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

fn set_cached(handle: i64, model: Option<&str>, resolved: Option<&str>) {
    if let Some(model) = model {
        ACTIVE_MODELS
            .lock()
            .expect("active models poisoned")
            .insert(handle, model.to_owned());
    }
    if let Some(resolved) = resolved {
        RESOLVED_CONFIGS
            .lock()
            .expect("resolved configs poisoned")
            .insert(handle, resolved.to_owned());
    }
}

fn cached_active_model(handle: i64) -> String {
    ACTIVE_MODELS
        .lock()
        .expect("active models poisoned")
        .get(&handle)
        .cloned()
        .unwrap_or_default()
}

fn cached_resolved_config(handle: i64) -> String {
    RESOLVED_CONFIGS
        .lock()
        .expect("resolved configs poisoned")
        .get(&handle)
        .cloned()
        .unwrap_or_default()
}

fn engine(handle: i64) -> Option<SharedEngine> {
    ENGINES
        .lock()
        .expect("engines poisoned")
        .get(&handle)
        .cloned()
}

fn string_arg(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    env.get_string(value)
        .map(|value| value.into())
        .map_err(|err| err.to_string())
}

fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

/// `create(modelDir: String): Long`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_create(
    mut env: JNIEnv,
    _class: JClass,
    model_dir: JString,
) -> jlong {
    let dir = match string_arg(&mut env, &model_dir) {
        Ok(dir) => dir,
        Err(err) => {
            throw(&mut env, &err);
            return 0;
        }
    };
    // The `:llm` process is separate: initialize its tracing (logcat tag
    // `BicycleRust`) so generation logs carry the propagated trace_id.
    crate::init_tracing();
    let handle = NEXT_ENGINE.fetch_add(1, Ordering::Relaxed);
    ENGINES.lock().expect("engines poisoned").insert(
        handle,
        std::sync::Arc::new(Mutex::new(LlamaEngine::new(dir))),
    );
    handle
}

/// `destroy(handle: Long)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_destroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    ENGINES.lock().expect("engines poisoned").remove(&handle);
    ACTIVE_MODELS
        .lock()
        .expect("active models poisoned")
        .remove(&handle);
    RESOLVED_CONFIGS
        .lock()
        .expect("resolved configs poisoned")
        .remove(&handle);
}

/// `load(handle: Long, modelId: String, nCtx: Int, optionsJson: String)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_load(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    model_id: JString,
    n_ctx: jni::sys::jint,
    options_json: JString,
) {
    let model_id = match string_arg(&mut env, &model_id) {
        Ok(id) => id,
        Err(err) => return throw(&mut env, &err),
    };
    let options = match string_arg(&mut env, &options_json) {
        Ok(value) => value,
        Err(err) => return throw(&mut env, &err),
    };
    let Some(engine) = engine(handle) else {
        return throw(&mut env, "unknown engine handle");
    };
    let options: serde_json::Value =
        serde_json::from_str(&options).unwrap_or(serde_json::Value::Null);
    let tuning = LoadTuning {
        auto: options["auto"].as_bool().unwrap_or(false),
        n_threads: options["n_threads"]
            .as_u64()
            .and_then(|value| u32::try_from(value).ok()),
        n_threads_batch: options["n_threads_batch"]
            .as_u64()
            .and_then(|value| u32::try_from(value).ok()),
        kv_type: options["kv_type"].as_str().map(|value| match value {
            "f16" => KvCacheType::F16,
            "q4_0" => KvCacheType::Q4_0,
            _ => KvCacheType::Q8_0,
        }),
        n_ctx_cap: options["n_ctx_cap"]
            .as_u64()
            .and_then(|value| u32::try_from(value).ok()),
        load_mode: options["load_mode"].as_str().map(|value| match value {
            "mmap" => ModelLoadMode::Mmap,
            "mlock" => ModelLoadMode::Mlock,
            "mmap_mlock" => ModelLoadMode::MmapMlock,
            _ => ModelLoadMode::Auto,
        }),
        n_gpu_layers: options["n_gpu_layers"]
            .as_i64()
            .and_then(|value| i32::try_from(value).ok()),
    };
    let mut engine = engine.lock().expect("engine poisoned");
    engine.set_tuning(tuning);
    let load = bicycle_protocol::config::LoadConfig {
        n_ctx: n_ctx.max(0) as u32,
        ..bicycle_protocol::config::LoadConfig::no_overrides()
    };
    // `LlamaEngine::load` unloads the previous model first, so clear the
    // mirrors before attempting the load.
    set_cached(handle, Some(""), Some(""));
    match engine.load(&model_id, &load) {
        Ok(()) => {
            set_cached(
                handle,
                Some(&model_id),
                Some(&engine.resolved_tuning_json()),
            );
        }
        Err(err) => throw(&mut env, &err.to_string()),
    }
}

/// `unload(handle: Long)` - never blocks on an in-flight generation.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_unload(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let Some(engine) = engine(handle) else {
        return;
    };
    match engine.try_lock() {
        Ok(mut engine) => {
            engine.unload();
            set_cached(handle, Some(""), Some(""));
        }
        // Busy: cancel instead of waiting. The caller is tearing down.
        Err(_) => {
            if let Some(abort) = ACTIVE_ABORTS
                .lock()
                .expect("aborts poisoned")
                .get(&handle)
                .cloned()
            {
                abort.store(true, Ordering::SeqCst);
            }
        }
    }
}

/// `activeModel(handle: Long): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_activeModel(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let active = match engine(handle) {
        Some(engine) => match engine.try_lock() {
            Ok(engine) => {
                let active = engine.active_model().unwrap_or_default().to_owned();
                set_cached(handle, Some(&active), None);
                active
            }
            // Generation holds the engine lock; answer from the mirror.
            Err(_) => cached_active_model(handle),
        },
        None => String::new(),
    };
    match env.new_string(active) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `resolvedConfig(handle: Long): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_resolvedConfig(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let json = match engine(handle) {
        Some(engine) => match engine.try_lock() {
            Ok(engine) => {
                let json = engine.resolved_tuning_json();
                set_cached(handle, None, Some(&json));
                json
            }
            Err(_) => cached_resolved_config(handle),
        },
        None => String::new(),
    };
    match env.new_string(json) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `calibrate(handle: Long): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_calibrate(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let Some(engine) = engine(handle) else {
        throw(&mut env, "unknown engine handle");
        return std::ptr::null_mut();
    };
    let (result, resolved) = {
        let mut engine = engine.lock().expect("engine poisoned");
        let result = engine.calibrate_threads();
        let resolved = engine.resolved_tuning_json();
        (result, resolved)
    };
    if result.is_ok() {
        set_cached(handle, None, Some(&resolved));
    }
    let json = match result {
        Ok(calibration) => json!({
            "n_threads": calibration.n_threads,
            "n_threads_batch": calibration.n_threads_batch,
            "decode_tokens_per_sec": calibration.decode_tokens_per_sec,
            "prefill_tokens_per_sec": calibration.prefill_tokens_per_sec,
        })
        .to_string(),
        Err(err) => {
            throw(&mut env, &err.to_string());
            return std::ptr::null_mut();
        }
    };
    match env.new_string(json) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `warmup(handle: Long)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_warmup(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let Some(engine) = engine(handle) else {
        return throw(&mut env, "unknown engine handle");
    };
    let result = {
        let mut engine = engine.lock().expect("engine poisoned");
        let result = engine.warmup();
        if result.is_ok() {
            set_cached(handle, None, Some(&engine.resolved_tuning_json()));
        }
        result
    };
    if let Err(err) = result {
        throw(&mut env, &err.to_string());
    }
}

/// `generate(handle: Long, requestJson: String, callback: ILlmCallback): String`
///
/// Blocks until generation ends. The returned JSON is a `done` event with the
/// stats or an `error` event with the protocol error code.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_generate(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JString,
    callback: JObject,
) -> jstring {
    let request = match string_arg(&mut env, &request) {
        Ok(request) => request,
        Err(err) => {
            return error_string(
                &mut env,
                &json!({
                    "type": "error", "code": "protocol", "message": err, "retryable": false,
                }),
            );
        }
    };
    let wire: WireGenerate = match serde_json::from_str(&request) {
        Ok(wire) => wire,
        Err(err) => {
            return error_string(
                &mut env,
                &json!({
                    "type": "error", "code": "protocol", "message": err.to_string(), "retryable": false,
                }),
            );
        }
    };
    let Some(engine) = engine(handle) else {
        return error_string(
            &mut env,
            &json!({
                "type": "error", "code": "internal", "message": "unknown engine handle", "retryable": false,
            }),
        );
    };
    let callback = match env.new_global_ref(&callback) {
        Ok(callback) => callback,
        Err(err) => {
            return error_string(
                &mut env,
                &json!({
                    "type": "error", "code": "internal", "message": err.to_string(), "retryable": false,
                }),
            );
        }
    };

    let abort = std::sync::Arc::new(AtomicBool::new(false));
    ACTIVE_ABORTS
        .lock()
        .expect("aborts poisoned")
        .insert(handle, abort.clone());

    let messages = wire.chat_messages();
    let sampling = wire.sampling();
    let trace_id = wire.trace_id.clone();
    tracing::info!(
        trace_id = %trace_id,
        model_id = %wire.model_id,
        messages = wire.messages.len(),
        max_tokens = sampling.max_tokens,
        "llm generation started"
    );
    let input = GenerateInput {
        model_id: &wire.model_id,
        session_id: &wire.session_id,
        trace_id: &trace_id,
        messages: &messages,
        sampling: &sampling,
        grammar: wire.grammar(),
        chat_template: wire.chat_template(),
    };

    let result = {
        let mut engine = engine.lock().expect("engine poisoned");
        // One JNIEnv shared by both callbacks: JNI calls are single-threaded
        // here, and two closures cannot capture the same `&mut JNIEnv`.
        let env = std::cell::RefCell::new(&mut env);
        let mut start_sink = |start: bicycle_worker_core::engine::GenStart| {
            let Ok(mut env) = env.try_borrow_mut() else {
                return;
            };
            let _ = env.call_method(
                &*callback,
                "onStart",
                "(II)V",
                &[
                    jni::objects::JValue::Int(start.prompt_tokens as i32),
                    jni::objects::JValue::Int(start.reused_tokens as i32),
                ],
            );
        };
        let mut sink = |token: EngineToken| -> bool {
            let Ok(mut env) = env.try_borrow_mut() else {
                return false;
            };
            let Ok(text) = env.new_string(&token.text) else {
                return false;
            };
            let text: &JObject = &text;
            env.call_method(
                &*callback,
                "onToken",
                "(Ljava/lang/String;I)V",
                &[
                    jni::objects::JValue::Object(text),
                    jni::objects::JValue::Int(token.token_id as i32),
                ],
            )
            .is_ok()
        };
        engine.generate(input, &abort, &mut start_sink, &mut sink)
    };

    ACTIVE_ABORTS
        .lock()
        .expect("aborts poisoned")
        .remove(&handle);

    let event = match result {
        Ok(stats) => {
            tracing::info!(
                trace_id = %trace_id,
                model_id = %wire.model_id,
                prompt_tokens = stats.prompt_tokens,
                completion_tokens = stats.completion_tokens,
                ttft_ms = stats.ttft_ms,
                "llm generation finished"
            );
            done_event(&stats)
        }
        Err(err) => {
            tracing::warn!(
                trace_id = %trace_id,
                model_id = %wire.model_id,
                error = %err,
                "llm generation failed"
            );
            error_event(&err)
        }
    };
    error_string(&mut env, &event)
}

/// `stop(handle: Long)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_bicycle_app_NativeEngine_stop(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(abort) = ACTIVE_ABORTS
        .lock()
        .expect("aborts poisoned")
        .get(&handle)
        .cloned()
    {
        abort.store(true, Ordering::SeqCst);
    }
}

fn done_event(stats: &GenStats) -> serde_json::Value {
    json!({
        "type": "done",
        "prompt_tokens": stats.prompt_tokens,
        "completion_tokens": stats.completion_tokens,
        "ttft_ms": stats.ttft_ms,
        "decode_ms": stats.decode_ms,
        "finish_reason": stats.finish_reason as i32,
    })
}

fn error_event(err: &EngineError) -> serde_json::Value {
    let mut event = json!({
        "type": "error",
        "message": err.to_string(),
        "retryable": err.retryable(),
        "code": match err {
            EngineError::NotLoaded | EngineError::ModelMissing(_) => "model_not_present",
            EngineError::Cancelled => "cancelled",
            EngineError::ContextOverflow { .. } => "context_overflow",
            EngineError::InvalidGrammar => "invalid_grammar",
            EngineError::Unsupported(_) => "not_supported",
            EngineError::Other(_) => "internal",
        },
    });
    if let EngineError::ContextOverflow {
        prompt_tokens,
        n_ctx,
    } = err
    {
        event["prompt_tokens"] = json!(prompt_tokens);
        event["n_ctx"] = json!(n_ctx);
    }
    event
}

fn error_string(env: &mut JNIEnv, event: &serde_json::Value) -> jstring {
    match env.new_string(event.to_string()) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
