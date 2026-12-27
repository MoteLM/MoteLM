package dev.bicycle.app.worker

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import dev.bicycle.app.R
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.WorkerState
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** `:llm` Binder 调用的超时策略，抽成纯逻辑便于单测。 */
internal object LlmBridgeTimeouts {
    const val QUERY_MS = 5_000L
    const val STOP_MS = 10_000L
    const val UNLOAD_MS = 15_000L

    // Phone-hosted small models can be very slow: loading a multi-GB GGUF,
    // prefill with a long prompt, or a slow decode step may take minutes.
    // LOAD_MS / GENERATE_IDLE_MS sit one step above the router's 30-minute
    // model-switch / TTFT budget so the router decides first and reports a
    // clean error instead of this layer killing a still-working :llm process.
    const val LOAD_MS = 2_400_000L
    const val CALIBRATE_MS = 600_000L
    const val WARMUP_MS = 600_000L
    const val GENERATE_IDLE_MS = 2_400_000L
    const val GENERATE_POLL_MS = 1_000L

    fun idleExpired(
        lastActivityMs: Long,
        nowMs: Long,
        timeoutMs: Long = GENERATE_IDLE_MS,
    ): Boolean = nowMs - lastActivityMs >= timeoutMs
}

/**
 * App-process client of the `:llm` AIDL service, called from Rust through JNI
 * by `RemoteEngine`.
 *
 * `startGenerate` runs the blocking AIDL call on its own thread and forwards
 * streamed tokens into a queue; `pollEvent` drains that queue from the Rust
 * runner without ever blocking on Binder from the runner thread.
 */
class LlmBridge(context: Context) {
    companion object {
        /** Whether the `:llm` service is currently bound (shown in the UI). */
        @Volatile
        var connected: Boolean = false
            private set

        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val EVENT_QUEUE_CAPACITY = 4096
        private const val REBIND_MIN_MS = 1_000L
        private const val REBIND_MAX_MS = 30_000L
    }

    private val app = context.applicationContext
    private val tag = app.getString(R.string.log_tag_model)
    private val lock = Object()
    private var service: ILlmService? = null
    private val queues = ConcurrentHashMap<Long, LinkedBlockingQueue<String>>()
    private val nextHandle = AtomicLong(1)

    // Handle of the generation currently running in `:llm`. A late stop from an
    // older request (session torn down while the next one already started) must
    // not abort the new generation.
    private val activeHandle = AtomicLong(0)

    // Model currently resident in the `:llm` engine, as requested here:
    // lets the startup preload satisfy the router's first load for free.
    private var loadedModel: String? = null
    private var loadedNCtx: Int = 0
    // Model the worker wants kept resident. It survives a `:llm` process
    // death so the service can reload it instead of answering the next task
    // with `model_not_present`.
    private var desiredModel: String? = null
    private var desiredNCtx: Int = 0

    @Volatile
    private var bound = false

    @Volatile
    private var closed = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val callExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "llm-binder-call").apply { isDaemon = true }
    }

    /** Backoff for rebinding after the `:llm` process died. */
    private var rebindDelayMs = REBIND_MIN_MS

    /**
     * 在同一线程池里执行同步 Binder 调用。耗时操作（load / generate）超时会
     * 回收并重启 `:llm` 绑定；只读状态查询传 `restartOnTimeout = false`，超时
     * 只抛错而不打断正在进行的推理。
     */
    private fun <T> callWithTimeout(
        method: String,
        timeoutMs: Long,
        svc: ILlmService? = null,
        restartOnTimeout: Boolean = true,
        block: (ILlmService) -> T,
    ): T {
        val target = svc ?: awaitService()
        val future = callExecutor.submit(Callable { block(target) })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: TimeoutException) {
            future.cancel(true)
            if (restartOnTimeout) onCallTimeout(method, target, timeoutMs)
            throw IllegalStateException(
                app.getString(R.string.worker_llm_call_timeout, method, timeoutMs),
                err,
            )
        } catch (err: ExecutionException) {
            val cause = err.cause
            if (cause is Exception) throw cause
            throw IllegalStateException(
                app.getString(R.string.worker_llm_call_failed, method),
                cause,
            )
        } catch (err: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException(
                app.getString(R.string.worker_llm_call_interrupted, method),
                err,
            )
        }
    }

    private fun onCallTimeout(method: String, svc: ILlmService, timeoutMs: Long) {
        AppLog.error(
            tag,
            app.getString(R.string.worker_llm_timeout_rebind_log, method, timeoutMs),
        )
        Thread({
            runCatching { svc.stop() }
        }, "llm-timeout-stop").apply { isDaemon = true }.start()
        lost(rebind = true)
    }

    // Declared before init: bind() runs during construction and needs it.
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = binder?.let { ILlmService.Stub.asInterface(it) }
            synchronized(lock) {
                service = svc
                connected = svc != null
                lock.notifyAll()
            }
            if (svc != null) {
                // The process may be a fresh one with an empty engine: put
                // the model the worker had back in memory.
                forgetLoaded()
                restoreDesired()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Keep the desired model: it is reloaded once the service is back.
            lost(rebind = true)
        }

        override fun onNullBinding(name: ComponentName?) {
            // The service started but returned no binder: stop waiting.
            lost(rebind = false)
        }

        override fun onBindingDied(name: ComponentName?) {
            // The process behind the binding died: unbind and bind again so
            // later calls reach a fresh instance.
            lost(rebind = true)
        }
    }

    /** Handles a lost binding: drop cached state and optionally rebind. */
    private fun lost(rebind: Boolean) {
        forgetLoaded()
        WorkerState.publishEngineConfig("")
        synchronized(lock) {
            service = null
            connected = false
            lock.notifyAll()
        }
        if (!rebind) {
            unbind()
            return
        }
        mainHandler.post {
            if (closed) return@post
            unbind()
            scheduleRebind()
        }
    }

    /** The engine process is gone: nothing is loaded anymore. */
    private fun forgetLoaded() {
        synchronized(this) {
            loadedModel = null
            loadedNCtx = 0
        }
    }

    init {
        bind()
    }

    private fun bind(): Boolean = synchronized(lock) {
        if (bound || closed) return bound
        val intent = Intent(app, LlmService::class.java)
        bound = app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        bound
    }

    private fun unbind() {
        synchronized(lock) {
            if (!bound) return
            bound = false
            runCatching { app.unbindService(connection) }
        }
    }

    /** Binds again after a crash, backing off so a crash loop stays cheap. */
    private fun scheduleRebind() {
        if (closed) return
        mainHandler.postDelayed({
            if (closed || bound) return@postDelayed
            if (!bind()) scheduleRebind()
        }, rebindDelayMs)
        rebindDelayMs = (rebindDelayMs * 2).coerceAtMost(REBIND_MAX_MS)
    }

    fun close() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
        unbind()
        connected = false
        synchronized(lock) {
            service = null
            lock.notifyAll()
        }
        synchronized(this) {
            desiredModel = null
            desiredNCtx = 0
        }
        forgetLoaded()
        // Wake producers blocked on backpressure and drop buffered events.
        queues.values.forEach { it.clear() }
        queues.clear()
        callExecutor.shutdownNow()
    }

    private fun awaitService(): ILlmService {
        // The binding callback is delivered on the main thread, so waiting
        // for it there can only end at the timeout (and freezes the UI).
        check(Looper.myLooper() != Looper.getMainLooper()) {
            ":llm calls must not run on the main thread"
        }
        // A dead `:llm` process unbinds the bridge: bind again so a task that
        // arrives later still finds a service.
        bind()
        synchronized(lock) {
            val deadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS
            while (service == null) {
                if (closed) error(":llm service is closed")
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) error(":llm service is not connected")
                // The binding can be dropped while a rebind is pending: bind
                // again here instead of failing the task outright.
                if (!bound && !bind()) error(":llm service is not bound")
                lock.wait(left)
            }
            return service!!
        }
    }

    fun load(modelId: String, nCtx: Int) = load(modelId, nCtx, "")

    /**
     * Loads [modelId] applying the app's persisted tuning plus optional router
     * overrides ([overridesJson] uses the same keys as `optionsJson`, e.g.
     * `n_threads`, `kv_type`, `load_mode`, `n_gpu_layers`).
     */
    fun load(modelId: String, nCtx: Int, overridesJson: String) {
        val overrides = if (overridesJson.isBlank()) {
            null
        } else {
            runCatching { JSONObject(overridesJson) }.getOrNull()
        }
        val svc = awaitService()
        synchronized(this) {
            // The startup preload may already hold this exact model+context.
            if (loadedModel == modelId && loadedNCtx == nCtx && overrides == null) {
                publishResolvedConfig(svc)
                return
            }
        }
        // After a rebind the cache is empty but the process may still hold
        // the model: adopt it instead of paying a full reload.
        if (overrides == null &&
            runCatching {
                callWithTimeout(
                    "activeModel",
                    LlmBridgeTimeouts.QUERY_MS,
                    svc,
                    restartOnTimeout = false,
                ) { it.activeModel() }
            }.getOrDefault("") == modelId
        ) {
            remember(modelId, nCtx)
            publishResolvedConfig(svc)
            return
        }
        // Persisted app-side tuning is the base, router overrides win on the
        // keys the router explicitly set; survives service restarts via remember.
        val merged = JSONObject(EnginePrefs(app).optionsJson(modelId))
        if (overrides != null) {
            for (key in overrides.keys()) {
                merged.put(key, overrides.get(key))
            }
        }
        callWithTimeout("load", LlmBridgeTimeouts.LOAD_MS, svc) {
            it.load(modelId, nCtx, merged.toString())
        }
        publishResolvedConfig(svc)
        if (nCtx > 0) EnginePrefs(app).lastNCtx = nCtx
        remember(modelId, nCtx)
    }

    /** Mirrors the engine's resolved parameters into the UI state. */
    private fun publishResolvedConfig(svc: ILlmService) {
        val json = runCatching {
            callWithTimeout(
                "resolvedConfig",
                LlmBridgeTimeouts.QUERY_MS,
                svc,
                restartOnTimeout = false,
            ) { it.resolvedConfig() }
        }.getOrDefault("")
        WorkerState.publishEngineConfig(json)
    }

    /** Records the resident model and keeps it as the reload target. */
    private fun remember(modelId: String, nCtx: Int) {
        synchronized(this) {
            loadedModel = modelId
            loadedNCtx = nCtx
            desiredModel = modelId
            desiredNCtx = nCtx
            // A load that worked resets the rebind backoff.
            rebindDelayMs = REBIND_MIN_MS
        }
    }

    /** Reloads the desired model after the `:llm` process restarted. */
    private fun restoreDesired() {
        val model: String
        val nCtx: Int
        synchronized(this) {
            model = desiredModel ?: return
            nCtx = desiredNCtx
        }
        Thread({
            try {
                load(model, nCtx)
                AppLog.info(tag, app.getString(R.string.worker_llm_restore_model, model))
            } catch (err: Exception) {
                AppLog.error(
                    tag,
                    app.getString(R.string.worker_llm_restore_failed, err.message ?: err.toString()),
                )
            }
        }, "model-restore").start()
    }

    /**
     * Loads the user's default model when the worker service starts, so the
     * first router request does not pay the model load.
     *
     * The router still decides what runs: [load] is a no-op when it asks for
     * the same model, and anything else simply unloads the preloaded model.
     */
    fun preloadDefault() {
        // A resident model is never replaced by the preload: keeping it
        // loaded is what lets a sudden task succeed.
        if (activeModel().isNotEmpty()) return
        // A manual switch already in flight decides which model to load.
        if (WorkerState.status.value.switchingModel.isNotEmpty()) return
        val prefs = EnginePrefs(app)
        val catalog = ModelCatalog.load(app)
        // Explicit app default wins; otherwise preload the last model the
        // phone loaded (worker-core persists it as state.json active_model).
        val model = prefs.defaultModel.ifEmpty { catalog.activeModel.orEmpty() }
        if (model.isEmpty()) return
        val installed = catalog.models.any { it.id == model && it.installed }
        if (!installed) {
            AppLog.warn(tag, app.getString(R.string.worker_llm_default_not_installed, model))
            return
        }
        try {
            load(model, prefs.lastNCtx)
            AppLog.info(tag, app.getString(R.string.worker_llm_default_preloaded, model))
        } catch (err: Exception) {
            AppLog.error(
                tag,
                app.getString(R.string.worker_llm_preload_failed, err.message ?: err.toString()),
            )
        }
    }

    fun warmup() {
        callWithTimeout("warmup", LlmBridgeTimeouts.WARMUP_MS) { it.warmup() }
    }

    /** Measures CPU thread throughput on the resident model. */
    fun calibrate(): String =
        callWithTimeout("calibrate", LlmBridgeTimeouts.CALIBRATE_MS) { it.calibrate() }

    /** Current resolved inference parameters JSON of the resident model. */
    fun currentEngineConfig(): String =
        runCatching {
            callWithTimeout(
                "resolvedConfig",
                LlmBridgeTimeouts.QUERY_MS,
                restartOnTimeout = false,
            ) { it.resolvedConfig() }
        }.getOrDefault("")

    fun unload() {
        synchronized(this) {
            // Explicit unload: do not reload it behind the router's back.
            desiredModel = null
            desiredNCtx = 0
        }
        runCatching {
            callWithTimeout("unload", LlmBridgeTimeouts.UNLOAD_MS) { it.unload() }
        }
        WorkerState.publishEngineConfig("")
        forgetLoaded()
    }

    fun activeModel(): String = runCatching {
        callWithTimeout(
            "activeModel",
            LlmBridgeTimeouts.QUERY_MS,
            restartOnTimeout = false,
        ) { it.activeModel() }
    }.getOrDefault("")

    /**
     * A task can arrive after the `:llm` process was killed or the model was
     * dropped: load the model the request names instead of letting the engine
     * answer with `model_not_present`.
     */
    private fun ensureModelLoaded(svc: ILlmService, request: JSONObject?) {
        val model = request?.optString("model_id").orEmpty()
        if (model.isEmpty()) return
        val traceId = request?.optString("trace_id").orEmpty()
        val traceSuffix = if (traceId.isEmpty()) "" else " · trace=$traceId"
        val active = runCatching {
            callWithTimeout(
                "activeModel",
                LlmBridgeTimeouts.QUERY_MS,
                svc,
                restartOnTimeout = false,
            ) { it.activeModel() }
        }.getOrDefault("")
        if (active == model) {
            synchronized(this) {
                if (loadedModel != model) {
                    loadedModel = model
                    desiredModel = model
                }
            }
            return
        }
        val nCtx = synchronized(this) {
            if (desiredModel == model) desiredNCtx else 0
        }.takeIf { it > 0 } ?: EnginePrefs(app).lastNCtx
        AppLog.warn(tag, app.getString(R.string.worker_llm_lazy_load, "$model$traceSuffix"))
        callWithTimeout("load", LlmBridgeTimeouts.LOAD_MS, svc) {
            it.load(model, nCtx, EnginePrefs(app).optionsJson(model))
        }
        publishResolvedConfig(svc)
        if (nCtx > 0) EnginePrefs(app).lastNCtx = nCtx
        remember(model, nCtx)
    }

    /** Starts a generation; returns a handle for [pollEvent] / [stop]. */
    fun startGenerate(requestJson: String): Long {
        val handle = nextHandle.getAndIncrement()
        activeHandle.set(handle)
        val request = runCatching { JSONObject(requestJson) }.getOrNull()
        val model = request?.optString("model_id").orEmpty()
            .ifEmpty { app.getString(R.string.worker_llm_unknown_model) }
        val messages = request?.optJSONArray("messages")?.length() ?: 0
        val maxTokens = request?.optJSONObject("sampling")?.optInt("max_tokens") ?: 0
        val traceId = request?.optString("trace_id").orEmpty()
        val traceSuffix = if (traceId.isEmpty()) "" else " · trace=$traceId"
        AppLog.info(
            tag,
            app.getString(
                R.string.worker_llm_generate_start,
                "$model$traceSuffix",
                messages,
                maxTokens,
            ),
        )
        WorkerState.publishGenerationStart()
        val startedAt = SystemClock.elapsedRealtime()
        // Bounded: a slow consumer applies backpressure to the :llm process.
        val queue = LinkedBlockingQueue<String>(EVENT_QUEUE_CAPACITY)
        queues[handle] = queue
        Thread({
            var streamedTokens = 0
            var lastUiReportAt = 0L
            val lastActivity = AtomicLong(SystemClock.elapsedRealtime())
            // Deliver with backpressure, but stop as soon as release() drops
            // the queue so the thread cannot block forever.
            fun emit(text: String) {
                while (queues[handle] === queue) {
                    if (queue.offer(text, 250, TimeUnit.MILLISECONDS)) return
                }
            }
            try {
                // Re-acquire inside the thread: the binding may have died
                // since the request was queued.
                val svc = awaitService()
                ensureModelLoaded(svc, request)
                lastActivity.set(SystemClock.elapsedRealtime())
                val callback = object : ILlmCallback.Stub() {
                    override fun onToken(text: String, tokenId: Int) {
                        lastActivity.set(SystemClock.elapsedRealtime())
                        streamedTokens += 1
                        val now = SystemClock.elapsedRealtime()
                        if (streamedTokens == 1 || now - lastUiReportAt >= 120L) {
                            lastUiReportAt = now
                            WorkerState.publishGenerationProgress(streamedTokens)
                        }
                        emit(
                            JSONObject()
                                .put("type", "token")
                                .put("text", text)
                                .put("token_id", tokenId)
                                .toString(),
                        )
                    }

                    override fun onStart(promptTokens: Int, reusedTokens: Int) {
                        lastActivity.set(SystemClock.elapsedRealtime())
                        emit(
                            JSONObject()
                                .put("type", "started")
                                .put("prompt_tokens", promptTokens)
                                .put("reused_tokens", reusedTokens)
                                .toString(),
                        )
                    }
                }
                val result = run {
                    val future = callExecutor.submit(Callable { svc.generate(requestJson, callback) })
                    while (true) {
                        try {
                            return@run future.get(
                                LlmBridgeTimeouts.GENERATE_POLL_MS,
                                TimeUnit.MILLISECONDS,
                            )
                        } catch (_: TimeoutException) {
                            if (LlmBridgeTimeouts.idleExpired(
                                    lastActivity.get(),
                                    SystemClock.elapsedRealtime(),
                                )
                            ) {
                                future.cancel(true)
                                onCallTimeout("generate", svc, LlmBridgeTimeouts.GENERATE_IDLE_MS)
                                throw IllegalStateException(
                                    app.getString(
                                        R.string.worker_llm_generate_timeout_log,
                                        (LlmBridgeTimeouts.GENERATE_IDLE_MS / 1000).toInt(),
                                    ),
                                )
                            }
                        } catch (err: ExecutionException) {
                            val cause = err.cause
                            if (cause is Exception) throw cause
                            throw IllegalStateException(
                                app.getString(R.string.worker_llm_generate_failed),
                                cause,
                            )
                        } catch (err: InterruptedException) {
                            future.cancel(true)
                            Thread.currentThread().interrupt()
                            throw IllegalStateException(
                                app.getString(R.string.worker_llm_generate_interrupted),
                                err,
                            )
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    ""
                }
                logFinished(model, result, SystemClock.elapsedRealtime() - startedAt, traceId)
                emit(result)
            } catch (err: Exception) {
                WorkerState.publishGenerationEnd()
                AppLog.error(
                    tag,
                    app.getString(
                        R.string.worker_llm_generate_error,
                        model,
                        "${err.message ?: "llm call failed"}$traceSuffix",
                    ),
                )
                emit(
                    JSONObject()
                        .put("type", "error")
                        .put("code", "internal")
                        .put("message", err.message ?: "llm call failed")
                        .toString(),
                )
            }
        }, "llm-generate-$handle").start()
        return handle
    }

    /** Records the outcome of one generation in the in-app log and UI state. */
    private fun logFinished(
        model: String,
        resultJson: String,
        elapsedMs: Long,
        traceId: String,
    ) {
        val traceSuffix = if (traceId.isEmpty()) "" else " · trace=$traceId"
        val event = runCatching { JSONObject(resultJson) }.getOrNull()
        if (event == null) {
            WorkerState.publishGenerationEnd()
            return
        }
        when (event.optString("type")) {
            "done" -> {
                val prompt = event.optInt("prompt_tokens")
                val completion = event.optInt("completion_tokens")
                val ttft = event.optDouble("ttft_ms")
                val decode = event.optDouble("decode_ms")
                val tps = if (decode > 0) completion * 1000.0 / decode else 0.0
                WorkerState.publishGenerationDone(
                    completionTokens = completion,
                    ttftMs = ttft.toInt(),
                    tokPerSec = tps,
                )
                val reason = when (event.optInt("finish_reason")) {
                    1 -> "stop"
                    2 -> "length"
                    3 -> "cancelled"
                    4 -> "error"
                    else -> "unknown"
                }
                AppLog.info(
                    tag,
                    app.getString(
                        R.string.worker_llm_generate_stats,
                        model,
                        prompt,
                        completion,
                        ttft.toInt(),
                        tps,
                        elapsedMs / 1000.0,
                        "$reason$traceSuffix",
                    ),
                )
            }

            "error" -> {
                WorkerState.publishGenerationEnd()
                val message = event.optString("message")
                    .ifEmpty { app.getString(R.string.worker_llm_unknown_error) }
                val code = event.optString("code")
                val detail = if (code.isEmpty()) message else "$code: $message"
                AppLog.error(
                    tag,
                    app.getString(R.string.worker_llm_generate_failed_reason, model, "$detail$traceSuffix"),
                )
            }

            else -> WorkerState.publishGenerationEnd()
        }
    }

    /** Next event for [handle], or null when the timeout expires. */
    fun pollEvent(handle: Long, timeoutMs: Int): String? =
        queues[handle]?.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)

    fun stop(handle: Long) {
        // Stale stop from a request that already ended: the engine is serving
        // a newer generation now, so leave it alone.
        if (activeHandle.get() != handle) return
        AppLog.info(tag, app.getString(R.string.worker_llm_stop))
        runCatching {
            callWithTimeout("stop", LlmBridgeTimeouts.STOP_MS) { it.stop() }
        }
    }

    fun release(handle: Long) {
        activeHandle.compareAndSet(handle, 0)
        // Drop buffered events so a producer blocked on backpressure wakes up.
        queues.remove(handle)?.clear()
    }
}
