package dev.bicycle.app.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dev.bicycle.app.MainActivity
import dev.bicycle.app.ModelStorage
import dev.bicycle.app.NativeWorker
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.core.ModelQuota
import dev.bicycle.app.discovery.RouterCandidate
import dev.bicycle.app.discovery.RouterDiscovery
import dev.bicycle.app.discovery.RouterMatcher
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.state.DeleteModelResult
import dev.bicycle.app.state.ModelSourceInfo
import dev.bicycle.app.state.RepoModelInfo
import dev.bicycle.app.state.RepoSnapshot
import dev.bicycle.app.state.SyncStatus
import dev.bicycle.app.state.SyncTaskState
import dev.bicycle.app.state.SyncTasks
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.profileOf
import dev.bicycle.app.ui.UiMessages
import org.json.JSONArray
import org.json.JSONObject

/**
 * Foreground service that keeps the Rust worker session alive while the app
 * is in the background or the screen is off.
 *
 * It owns the JNI handle: starting the service starts the session, stopping
 * (or the OS killing the service) cancels it. The wake lock is held only while
 * a session is running.
 */
class WorkerService : Service() {
    companion object {
        private const val TAG = "BicycleWorker"
        private const val CHANNEL_ID = "worker"
        private const val NOTIFICATION_ID = 1
        private const val STATUS_INTERVAL_MS = 1_000L
        /// Set when the service is started by [BootReceiver].
        const val EXTRA_FROM_BOOT = "dev.bicycle.app.extra.FROM_BOOT"
        const val ACTION_START = "dev.bicycle.app.action.START"
        const val ACTION_STOP = "dev.bicycle.app.action.STOP"
        const val ACTION_RESTART = "dev.bicycle.app.action.RESTART"
        const val ACTION_CALIBRATE = "dev.bicycle.app.action.CALIBRATE"
        const val ACTION_SWITCH_MODEL = "dev.bicycle.app.action.SWITCH_MODEL"
        const val ACTION_PAUSE_SYNC = "dev.bicycle.app.action.PAUSE_SYNC"
        const val EXTRA_OPEN_ROUTE = "dev.bicycle.app.extra.OPEN_ROUTE"
        private const val EXTRA_MODEL_ID = "dev.bicycle.app.extra.MODEL_ID"

        /** 通知栏动作打开的目标路由键（与 BicycleApp 详情路由一致）。 */
        const val ROUTE_SYNC_TASKS = "sync-tasks"

        @Volatile
        var running: Boolean = false
            private set

        /** Native session handle while the service is running (0 = stopped). */
        @Volatile
        private var handle = 0L

        /** 服务启动/切换/同步前必须已授权共享存储且公共目录就绪。 */
        private fun storageReady(context: Context): Boolean =
            ModelStorage.hasPublicAccess(context) && ModelStorage.isReady(context)

        fun start(context: Context, fromBoot: Boolean = false) {
            if (!storageReady(context)) {
                AppLog.warn(TAG, context.getString(R.string.worker_storage_not_ready_start))
                return
            }
            PairingStore(context).wantsRunning = true
            val intent = Intent(context, WorkerService::class.java).setAction(ACTION_START)
            if (fromBoot) intent.putExtra(EXTRA_FROM_BOOT, true)
            context.startForegroundService(intent)
        }

        /** Runs CPU thread calibration on the resident model. */
        fun calibrate(context: Context) {
            context.startService(
                Intent(context, WorkerService::class.java).setAction(ACTION_CALIBRATE),
            )
        }

        /**
         * Loads [modelId] into the `:llm` engine immediately without tearing
         * down the router session. Starts the foreground service first when
         * it is not running yet.
         */
        fun switchModel(context: Context, modelId: String) {
            if (!storageReady(context)) {
                AppLog.warn(
                    TAG,
                    context.getString(R.string.worker_storage_not_ready_switch, modelId),
                )
                return
            }
            val intent = Intent(context, WorkerService::class.java)
                .setAction(ACTION_SWITCH_MODEL)
                .putExtra(EXTRA_MODEL_ID, modelId)
            context.startForegroundService(intent)
        }

        /** Tear the current session down and connect again (re-pairing). */
        fun restart(context: Context) {
            if (!storageReady(context)) {
                AppLog.warn(TAG, context.getString(R.string.worker_storage_not_ready_restart))
                return
            }
            context.startForegroundService(
                Intent(context, WorkerService::class.java).setAction(ACTION_RESTART),
            )
        }

        fun stop(context: Context) {
            PairingStore(context).wantsRunning = false
            context.stopService(Intent(context, WorkerService::class.java))
        }

        /**
         * Deletes a synced model (files + `state.json` record) on this phone.
         *
         * Uses the running session when present so active/sync checks apply;
         * when the service is stopped it deletes directly from the model store
         * on disk (no model is loaded or syncing then). Blocking disk IO: call
         * from a background thread.
         */
        fun deleteLocalModel(context: Context, modelId: String): DeleteModelResult {
            if (!NativeWorker.available()) {
                return DeleteModelResult(
                    false,
                    "no_library",
                    context.getString(R.string.worker_rust_not_loaded),
                )
            }
            if (!storageReady(context)) {
                return DeleteModelResult(
                    false,
                    "no_store",
                    context.getString(R.string.worker_storage_not_ready),
                )
            }
            val current = handle
            val json = runCatching {
                if (current != 0L) {
                    NativeWorker.deleteModel(current, modelId)
                } else {
                    NativeWorker.deleteModelAt(AppConfig.modelsDir(context).absolutePath, modelId)
                }
            }.getOrElse { err ->
                return DeleteModelResult(false, "internal", err.message.orEmpty())
            }
            return DeleteModelResult.parse(json)
        }

        /**
         * Asks the router for its model repository. The reply arrives
         * asynchronously in the session status (`repo`) and is published to
         * [WorkerState] by the ticker.
         */
        fun requestRepoModels() {
            val current = handle
            if (current != 0L && NativeWorker.available()) NativeWorker.listRepoModels(current)
        }

        /** Asks the router to download (if needed) and sync [modelId] here. */
        fun wantModel(modelId: String) {
            val current = handle
            if (current != 0L && NativeWorker.available()) NativeWorker.wantModel(current, modelId)
        }
        /**
         * Queues a model sync and makes sure the foreground service runs it.
         *
         * The queue is persisted by [SyncTasks]: when the service is stopped
         * it is started here, and the task is dispatched as soon as the worker
         * is online (the session also flushes the queue after a reconnect).
         */
        fun requestModelSync(
            context: Context,
            modelId: String,
            displayName: String,
            sizeBytes: Long,
        ): Boolean {
            if (!storageReady(context)) {
                AppLog.warn(
                    TAG,
                    context.getString(R.string.worker_storage_not_ready_download, modelId),
                )
                return false
            }
            SyncTasks.ensureLoaded(context)
            SyncTasks.enqueue(context, modelId, displayName, sizeBytes)
            if (!running) {
                if (PairingStore(context).paired) start(context)
            } else {
                dispatchNextSync(context)
            }
            return true
        }

        /**
         * Pauses a queued or running sync. A running download is cancelled
         * through the native session; its `.part` file is kept for resume.
         */
        fun pauseSync(context: Context, modelId: String) {
            when (SyncTasks.find(modelId)?.state) {
                SyncTaskState.Downloading, SyncTaskState.Verifying -> {
                    val cancelled = cancelActiveSync()
                    SyncTasks.markPaused(context, modelId)
                    if (cancelled.isEmpty()) {
                        AppLog.warn(
                            TAG,
                            context.getString(R.string.worker_pause_sync_no_response, modelId),
                        )
                    }
                }
                SyncTaskState.Queued, SyncTaskState.WaitingPc -> SyncTasks.markPaused(context, modelId)
                else -> Unit
            }
        }

        /** Re-queues a paused or failed task and dispatches it when possible. */
        fun resumeSync(context: Context, modelId: String) {
            if (!storageReady(context)) {
                AppLog.warn(
                    TAG,
                    context.getString(R.string.worker_storage_not_ready_resume, modelId),
                )
                return
            }
            SyncTasks.markQueued(context, modelId)
            if (!running) {
                if (PairingStore(context).paired) start(context)
            } else {
                dispatchNextSync(context)
            }
        }

        /** Pauses (when needed) and forgets one task. */
        fun removeSyncTask(context: Context, modelId: String) {
            if (SyncTasks.find(modelId)?.waiting == true) pauseSync(context, modelId)
            SyncTasks.remove(context, modelId)
        }

        /** Drops finished and failed sync records. */
        fun clearFinishedSyncs(context: Context) = SyncTasks.clearFinished(context)

        /** Cancels the running download; returns its model id. */
        fun cancelActiveSync(): String {
            val current = handle
            if (current == 0L || !NativeWorker.available()) return ""
            return runCatching { NativeWorker.cancelSync(current) }.getOrDefault("")
        }

        /**
         * Sends `ModelWanted` for the next queued task when the worker is
         * online and no sync is running. Called from the ticker thread.
         */
        fun dispatchNextSync(context: Context) {
            val current = handle
            if (current == 0L || !NativeWorker.available()) return
            val status = WorkerState.status.value
            if (!status.online) return
            val running = status.sync
            if (running != null && running.phase in setOf("downloading", "verifying")) {
                // Only block on real transfers; a task already failed/paused
                // locally must not deadlock the queue on a stale status frame.
                val tracked = SyncTasks.find(running.modelId)
                if (tracked == null || tracked.active) return
            }
            val next = SyncTasks.nextQueued() ?: return
            val queued = runCatching { NativeWorker.wantModel(current, next.modelId) }.getOrDefault(0) == 1
            if (queued) {
                SyncTasks.markDispatched(context, next.modelId)
            } else {
                AppLog.warn(
                    TAG,
                    context.getString(R.string.worker_sync_request_not_sent, next.modelId),
                )
            }
        }
    }

    @Volatile
    private var bridge: LlmBridge? = null

    private val switchInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var store: PairingStore

    /** Notification refresher runs off the main thread: it calls Binder. */
    private var tickerThread: HandlerThread? = null
    private var tickerHandler: Handler? = null
    /** Last notification content, so identical refreshes are skipped. */
    private data class NotificationState(
        val text: String,
        val progress: Int?,
        val reconnect: Boolean,
        val pauseSync: Boolean = false,
        val showTasks: Boolean = false,
    )

    private var lastNotification: NotificationState? = null

    /** mDNS rediscovery, driven by network changes while the session is offline. */
    @Volatile
    private var discovery: RouterDiscovery? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discoverCheck = Runnable { maybeDiscover() }

    /** 后台准备存储/同步队列，避免在 Service 主线程扫描模型目录。 */
    private val prepareExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bicycle-start-prepare")
    }
    private var startSequence = 0
    private var workerStarting = false
    private val startWaiters = mutableListOf<(Boolean) -> Unit>()

    override fun onCreate() {
        super.onCreate()
        AppLog.attach(this)
        store = PairingStore(this)
        createChannel()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                store.wantsRunning = false
                stopDiscovery()
                teardownWorker()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                promoteToForeground(getString(R.string.worker_reconnecting))
                // Keep the model resident across the reconnect.
                teardownWorker(keepModel = true)
                launchWorker(
                    onStarted = { scheduleDiscoverCheck(1_000) },
                    onFailed = { stopSelf() },
                )
                return START_STICKY
            }

            ACTION_CALIBRATE -> {
                if (!running) {
                    WorkerState.publishCalibration(
                        error = getString(R.string.worker_inference_service_not_running),
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                calibrateThreads()
                return START_STICKY
            }

            ACTION_PAUSE_SYNC -> {
                if (!running) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                pauseActiveSync()
                return START_STICKY
            }

            ACTION_SWITCH_MODEL -> {
                val modelId = intent.getStringExtra(EXTRA_MODEL_ID).orEmpty()
                if (modelId.isEmpty()) {
                    UiMessages.show(getString(R.string.worker_model_id_empty))
                    if (!running) stopSelf()
                    return if (running) START_STICKY else START_NOT_STICKY
                }
                promoteToForeground(getString(R.string.worker_switching_model, modelId))
                WorkerState.publishSwitching(modelId)
                if (handle == 0L) {
                    launchWorker(
                        onStarted = {
                            scheduleDiscoverCheck(1_000)
                            switchModelInternal(modelId)
                        },
                        onFailed = {
                            WorkerState.publishSwitching("")
                            UiMessages.show(getString(R.string.worker_switch_start_failed))
                            stopSelf()
                        },
                    )
                } else {
                    scheduleDiscoverCheck(1_000)
                    switchModelInternal(modelId)
                }
                return START_STICKY
            }

            else -> {
                // A null intent means the system restarted the service after
                // killing the process: reconnect with the stored pairing.
                val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true
                promoteToForeground(
                    if (handle == 0L) {
                        getString(R.string.worker_connecting_router)
                    } else {
                        getString(R.string.worker_service_running)
                    },
                    fromBoot,
                )
                if (handle == 0L) {
                    launchWorker(
                        onStarted = { scheduleDiscoverCheck(1_000) },
                        onFailed = { stopSelf() },
                    )
                } else {
                    scheduleDiscoverCheck(1_000)
                }
                return START_STICKY
            }
        }
    }

    /**
     * Benchmarks CPU thread counts on the resident model and stores the
     * result.
     *
     * Runs on its own thread: the Binder call blocks and [LlmBridge] refuses
     * to run on the main thread. [EnginePrefs] applies a calibration only to
     * parameters the user has not pinned.
     */
    private fun calibrateThreads() {
        val bridge = this.bridge
        if (bridge == null) {
            WorkerState.publishCalibration(
                error = getString(R.string.worker_inference_service_not_running),
            )
            return
        }
        if (WorkerState.status.value.generating) {
            WorkerState.publishCalibration(error = getString(R.string.worker_calibrating_generating))
            return
        }
        WorkerState.publishCalibration(running = true)
        Thread({
            runCatching { bridge.calibrate() }
                .onSuccess { json ->
                    val model = runCatching { bridge.activeModel() }.getOrDefault("")
                    EnginePrefs(this@WorkerService).saveCalibration(model, json)
                    WorkerState.publishCalibration(resultJson = json)
                    AppLog.info(
                        TAG,
                        getString(R.string.worker_calibration_complete_log, json),
                    )
                }
                .onFailure { err ->
                    WorkerState.publishCalibration(
                        error = err.message ?: getString(R.string.worker_calibration_failed),
                    )
                    AppLog.warn(
                        TAG,
                        getString(R.string.worker_calibration_failed_log, err.message.orEmpty()),
                    )
                }
        }, "thread-calibration").start()
    }

    /**
     * Switches the resident model on a background thread via [LlmBridge.load].
     *
     * Keeping the session alive means `activeModel` on the router updates on
     * the next status report, and a later router load for another model still
     * works normally. On success the switched model also becomes the startup
     * preload default so a restart keeps it.
     */
    private fun switchModelInternal(modelId: String) {
        val bridge = this.bridge
        if (bridge == null) {
            WorkerState.publishSwitching("")
            UiMessages.show(getString(R.string.worker_engine_not_ready))
            return
        }
        if (WorkerState.status.value.generating) {
            WorkerState.publishSwitching("")
            UiMessages.show(getString(R.string.worker_generating_try_later))
            return
        }
        if (!switchInProgress.compareAndSet(false, true)) {
            // Another switch thread owns clearing `switchingModel`.
            UiMessages.show(getString(R.string.worker_switching_wait))
            return
        }
        WorkerState.publishSwitching(modelId)
        val displayName = profileOf(modelId).displayName
        Thread({
            try {
                val prefs = EnginePrefs(this@WorkerService)
                bridge.load(modelId, prefs.lastNCtx)
                prefs.defaultModel = modelId
                AppLog.info(TAG, getString(R.string.worker_switched_model_log, modelId))
                UiMessages.show(getString(R.string.worker_switched_model, displayName))
                // Push the switched model and its inference parameters to the
                // router right away instead of waiting for the next tick.
                val config = bridge.currentEngineConfig().ifEmpty {
                    WorkerState.status.value.engineConfig
                }
                if (config.isNotEmpty()) WorkerState.publishEngineConfig(config)
                lastReportedEngine = modelId to config
                val currentHandle = handle
                if (currentHandle != 0L) {
                    runCatching { NativeWorker.reportEngineState(currentHandle, modelId, config) }
                }
            } catch (err: Exception) {
                AppLog.error(
                    TAG,
                    getString(
                        R.string.worker_switch_failed_log,
                        err.message ?: err.toString(),
                    ),
                )
                UiMessages.show(
                    getString(
                        R.string.worker_switch_failed,
                        err.message ?: getString(R.string.worker_load_exception),
                    ),
                )
            } finally {
                WorkerState.publishSwitching("")
                switchInProgress.set(false)
                tickerHandler?.post { refreshNotification() }
            }
        }, "model-switch").start()
    }

    /** 响应通知栏「暂停同步」动作。 */
    private fun pauseActiveSync() {
        val statusSync = WorkerState.status.value.sync?.takeIf { it.modelId.isNotEmpty() }
        val modelId = statusSync?.modelId
            ?: SyncTasks.tasks.value.firstOrNull { it.active }?.modelId
            ?: return
        when (SyncTasks.find(modelId)?.state) {
            SyncTaskState.Downloading, SyncTaskState.Verifying -> pauseSync(this, modelId)
            SyncTaskState.Queued, SyncTaskState.WaitingPc -> SyncTasks.markPaused(this, modelId)
            null -> {
                // 状态帧先到、SyncTasks 尚未登记：取消原生下载并补建暂停记录。
                val cancelled = cancelActiveSync()
                if (cancelled.isNotEmpty()) {
                    SyncTasks.pauseActive(
                        context = this,
                        sync = statusSync ?: SyncStatus(modelId, 0, 0, "downloading", "", ""),
                    )
                } else {
                    AppLog.warn(
                        TAG,
                        getString(R.string.worker_pause_sync_no_response, modelId),
                    )
                }
            }
            else -> Unit
        }
    }

    /** 启动前快速校验，不触碰磁盘；存储与队列准备放到后台线程。 */
    private fun preflightWorkerError(): String? {
        if (!NativeWorker.available()) {
            return getString(R.string.worker_rust_not_loaded)
        }
        // Without a credential the worker may still ask the router to pair it
        // (the router console confirms the device).
        val pairRequest = !store.paired && store.pairRequest && store.endpoint.isNotEmpty()
        if (!store.paired && !pairRequest) {
            return getString(R.string.worker_unpaired_hint)
        }
        return null
    }

    /** 中止尚未完成的异步启动准备，忽略过期的后台结果。 */
    private fun cancelPendingStart() {
        startSequence++
        workerStarting = false
        startWaiters.clear()
    }

    private fun finishStartAttempt(ok: Boolean) {
        workerStarting = false
        val waiters = startWaiters.toList()
        startWaiters.clear()
        waiters.forEach { it(ok) }
    }

    /**
     * 在后台线程准备同步队列与共享存储，完成后回到主线程创建原生会话。
     * 多次启动请求会合并等待同一轮准备结果，取消/销毁后过期结果会被丢弃。
     */
    private fun launchWorker(
        onStarted: (() -> Unit)? = null,
        onFailed: (() -> Unit)? = null,
    ) {
        val error = preflightWorkerError()
        if (error != null) {
            AppLog.warn(TAG, error)
            updateNotification(error)
            onFailed?.invoke()
            return
        }
        if (handle != 0L) {
            onStarted?.invoke()
            return
        }
        startWaiters.add { ok ->
            if (ok) onStarted?.invoke() else onFailed?.invoke()
        }
        if (workerStarting) return
        workerStarting = true
        val sequence = ++startSequence
        prepareExecutor.execute {
            SyncTasks.ensureLoaded(this)
            val storage = ModelStorage.prepare(this, allowCopy = false)
            mainHandler.post {
                if (sequence != startSequence || !workerStarting) return@post
                if (!storage.ready) {
                    val message = storage.error.ifEmpty {
                        getString(R.string.worker_storage_not_ready_authorize)
                    }
                    AppLog.warn(TAG, message)
                    updateNotification(message)
                    finishStartAttempt(false)
                    return@post
                }
                finishStartAttempt(startWorkerSession(storage))
            }
        }
    }

    /** 在存储已准备就绪后创建原生会话；仅从主线程调用。 */
    private fun startWorkerSession(storage: ModelStorage.Preparation): Boolean {
        val pairRequest = !store.paired && store.pairRequest && store.endpoint.isNotEmpty()
        val modelDir = storage.dir
        val token = store.deviceToken
        // Registration uplink: identity and limits are collected from the
        // platform, never typed by the user.
        val device = DeviceInfo.collect(this)
        val config = JSONObject().apply {
            put("endpoint", store.endpoint)
            put("device_id", store.deviceId)
            put("device_token", token)
            // Once the router has issued a token the pairing secret is spent.
            put("pairing_secret", if (token.isEmpty()) store.pairingSecret else "")
            // Lets the router require console approval for discovery pairing.
            put("discovered", store.pairingViaDiscovery)
            // No secret: ask the router console to confirm this device.
            put("pair_request", pairRequest)
            put("device_token_file", store.tokenPath())
            if (store.fingerprint.isNotEmpty()) {
                put("tls_fingerprint", store.fingerprint)
            }
            put("client_name", store.clientName)
            // The model the user picked in the app; the router shows it as
            // this phone's default even while nothing is loaded.
            put("default_model", EnginePrefs(this@WorkerService).defaultModel)
            put("model_dir", modelDir.absolutePath)
            put("quota_bytes", ModelQuota.forDirectory(modelDir))
            put("installed_models", JSONArray())
            put("battery_percent", DeviceInfo.batteryPercent(this@WorkerService))
            put("temp_c", DeviceInfo.batteryTemperature(this@WorkerService))
            for (key in device.keys()) {
                put(key, device.get(key))
            }
        }

        // Reuse the bridge kept across a reconnect so the model stays loaded.
        val bridge = this.bridge ?: LlmBridge(this).also { this.bridge = it }
        val newHandle = runCatching {
            NativeWorker.startRemote(config.toString(), bridge)
        }.getOrElse { err ->
            Log.e(TAG, "remote start failed, falling back to in-process engine", err)
            runCatching { NativeWorker.start(config.toString()) }.getOrDefault(0L)
        }
        if (newHandle == 0L) {
            runCatching { bridge.close() }
            this.bridge = null
            updateNotification(getString(R.string.worker_start_failed_logcat))
            return false
        }
        handle = newHandle
        running = true
        acquireWakeLock()
        startTicker()
        // Notification refresh crosses Binder, so it must stay off the main
        // thread: the :llm binding callback is delivered there too.
        tickerHandler?.post { refreshNotification() }
        // Preload the user's default model in the background: the router's
        // first load for the same model then becomes a no-op.
        Thread({ bridge.preloadDefault() }, "model-preload").start()
        AppLog.info(TAG, getString(R.string.worker_service_started_log))
        Log.i(TAG, "worker started: handle=$newHandle ${NativeWorker.version()}")
        return true
    }

    /**
     * Stops the session and releases everything it held.
     *
     * With [keepModel] the `:llm` binding stays open, so the resident model
     * survives a reconnect or a router address change and a task arriving
     * right after does not fail with `model_not_present`.
     */
    private fun teardownWorker(keepModel: Boolean = false) {
        cancelPendingStart()
        stopTicker()
        running = false
        val hadSession = handle != 0L
        if (handle != 0L) {
            NativeWorker.stop(handle)
            handle = 0L
        }
        if (!keepModel) {
            // Unbinding lets the :llm process exit, which frees model memory.
            bridge?.let { runCatching { it.close() } }
            bridge = null
        }
        releaseWakeLock()
        // Keep the queue consistent: an interrupted download is re-queued (or
        // stays paused) and resumes from its .part file on the next run.
        SyncTasks.onSessionStopped(this)
        lastOnline = null
        lastSyncPhase = null
        lastModel = null
        lastReportedEngine = null
        WorkerState.publishCalibration()
        WorkerState.publishStopped()
        if (hadSession) AppLog.info(TAG, getString(R.string.worker_service_stopped_log))
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = power
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Bicycle::worker")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        // The CPU wake lock does not stop Wi-Fi power saving; without this the
        // model download drops to a fraction of the link speed when the screen
        // is off.
        runCatching {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifi.createWifiLock(mode, "Bicycle::worker").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { err -> Log.w(TAG, "wifi lock unavailable", err) }
    }

    private fun releaseWakeLock() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---------------------------------------------------------------------
    // Automatic rediscovery
    // ---------------------------------------------------------------------

    /**
     * Watches the default network. A Wi-Fi switch or a new DHCP lease is the
     * moment the cached router address can be stale; docs/worker-protocol.md
     * §4.4 asks for an immediate retry that ignores the session backoff.
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // A LAN-only Wi-Fi without internet never becomes the system
                // default network, but the worker only talks to the router on
                // the LAN: pin the process to it so its sockets have a route.
                runCatching { manager.bindProcessToNetwork(network) }
                mainHandler.post {
                    stopDiscovery()
                    scheduleDiscoverCheck(1_000)
                }
            }

            override fun onLost(network: Network) {
                runCatching { manager.bindProcessToNetwork(null) }
            }
        }
        // Not the default-network callback: that one never fires while the
        // Wi-Fi is unvalidated, which is the normal case on a LAN-only setup.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { manager.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "network callback unavailable", it) }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let { callback ->
            runCatching {
                (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
    }

    private fun scheduleDiscoverCheck(delayMs: Long) {
        mainHandler.removeCallbacks(discoverCheck)
        mainHandler.postDelayed(discoverCheck, delayMs)
    }

    /** Starts one mDNS browse when paired and not connected. */
    private fun maybeDiscover() {
        if (!store.paired || discovery != null) return
        if (handle != 0L && sessionStatus()?.online == true) return
        Log.i(TAG, "browsing for the paired router")
        discovery = RouterDiscovery(
            this,
            onFound = { candidate -> mainHandler.post { onCandidate(candidate) } },
        ).also { it.start() }
    }

    private fun stopDiscovery() {
        discovery?.stop()
        discovery = null
    }

    /**
     * Adopts a discovered address only when it matches the saved pairing and
     * the session is offline; an online session keeps its working address.
     */
    private fun onCandidate(candidate: RouterCandidate) {
        if (!RouterMatcher.matches(candidate, store.routerId, store.fingerprint)) {
            Log.d(TAG, "ignoring unmatched router ${candidate.name} (${candidate.endpoint})")
            return
        }
        val endpoint = candidate.endpoint.trimEnd('/')
        if (endpoint == store.endpoint.trimEnd('/')) return
        if (handle != 0L && sessionStatus()?.online == true) return

        Log.i(TAG, "router ${candidate.name} moved to $endpoint")
        AppLog.info(
            getString(R.string.log_tag_discovery),
            getString(R.string.worker_router_address_updated_log, endpoint),
        )
        store.endpoint = endpoint
        // This address came from discovery: the router may ask its console to
        // approve a first pairing.
        store.pairingViaDiscovery = true
        stopDiscovery()

        if (handle != 0L) {
            promoteToForeground(getString(R.string.worker_reconnecting))
            // The router moved, not the model: keep it loaded.
            teardownWorker(keepModel = true)
        }
        launchWorker(onFailed = { stopSelf() })
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        mainHandler.removeCallbacksAndMessages(null)
        stopDiscovery()
        teardownWorker()
        prepareExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------------
    // Status ticker
    // ---------------------------------------------------------------------

    private fun startTicker() {
        stopTicker()
        val thread = HandlerThread("bicycle-status").also { it.start() }
        tickerThread = thread
        val handler = Handler(thread.looper)
        tickerHandler = handler
        val tick = object : Runnable {
            override fun run() {
                drainWorkerLogs()
                pushDeviceFacts()
                refreshNotification()
                handler.postDelayed(this, STATUS_INTERVAL_MS)
            }
        }
        handler.postDelayed(tick, STATUS_INTERVAL_MS)
    }

    /**
     * Feeds battery, thermal, memory and disk facts to the Rust status
     * reporter. It throttles the frames itself and pushes immediately when a
     * value crosses a scheduling threshold, so this runs on the plain tick.
     */
    private fun pushDeviceFacts() {
        val current = handle
        if (current == 0L || !NativeWorker.available()) return
        runCatching {
            NativeWorker.updateFacts(
                current,
                DeviceInfo.batteryPercent(this),
                DeviceInfo.batteryTemperature(this),
                DeviceInfo.availableMemoryBytes(this),
                DeviceInfo.freeDiskBytes(this),
            )
        }
    }

    /**
     * Moves Rust tracing events into the in-app log ring. Runs on the ticker
     * thread: the JNI call is cheap and AppLog is thread-safe.
     */
    private fun drainWorkerLogs() {
        if (!NativeWorker.available()) return
        val json = runCatching { NativeWorker.drainLogs() }.getOrNull().orEmpty()
        if (json.isEmpty() || json == "[]") return
        runCatching {
            val entries = JSONArray(json)
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val level = when (entry.optString("level")) {
                    "ERROR" -> AppLog.Level.ERROR
                    "WARN" -> AppLog.Level.WARN
                    else -> AppLog.Level.INFO
                }
                val module = entry.optString("target").substringAfterLast("::")
                AppLog.record(
                    level,
                    if (module.isEmpty()) "worker" else "worker·$module",
                    entry.optString("message"),
                )
            }
        }
    }

    private fun stopTicker() {
        tickerHandler?.removeCallbacksAndMessages(null)
        tickerHandler = null
        tickerThread?.quitSafely()
        tickerThread = null
    }

    /**
     * Rebuilds the notification text from the current state and publishes the
     * same snapshot to [WorkerState] for the UI. Runs on the ticker thread
     * because `activeModel` crosses Binder.
     */
    private fun refreshNotification() {
        // Rust 会话首次配对成功后会把明文令牌写入私有文件；这里及时迁移进 Keystore 加密存储。
        if (store.importTokenFileIfPresent()) {
            AppLog.info(TAG, getString(R.string.worker_token_saved_encrypted_log))
        }
        val status = sessionStatus()
        // Connected: no need to keep browsing for the router.
        if (status?.online == true && discovery != null) mainHandler.post { stopDiscovery() }
        val model = runCatching { bridge?.activeModel() }.getOrNull().orEmpty()
        reportEngineToRouter(status, model)
        WorkerState.publishSession(
            running = status?.running == true,
            online = status?.online == true,
            activeModel = model,
            sync = status?.sync,
            syncFailed = status?.sync?.phase == "failed",
            repo = status?.repo,
            linkError = status?.linkError.orEmpty(),
            failedAttempts = status?.failedAttempts ?: 0,
            retryInMs = status?.retryInMs ?: 0,
        )
        // Fold every progress frame (not just the latest one) into the sync
        // queue, overlay PC download progress/errors, expire stalled tasks
        // and start the next queued download once the worker is online.
        val syncEvents = status?.syncEvents?.takeIf { it.isNotEmpty() } ?: listOfNotNull(status?.sync)
        for (event in syncEvents) SyncTasks.observe(this, event)
        SyncTasks.mergePcState(this, status?.repo?.models, status?.repo?.error.orEmpty())
        SyncTasks.tick(this)
        dispatchNextSync(this)
        logTransitions(status, model, syncEvents)

        val sync = status?.sync
        val queued = SyncTasks.queuedCount()
        val text = when {
            handle == 0L -> getString(R.string.worker_notif_status_stopped)
            status == null || !status.running -> getString(R.string.worker_notif_status_exited)
            sync?.phase == "downloading" ->
                getString(R.string.worker_notif_syncing_model, sync.modelId, sync.percent)
            sync?.phase == "verifying" ->
                getString(R.string.worker_notif_verifying_model, sync.modelId)
            sync?.phase == "failed" && sync.error != "cancelled" ->
                getString(R.string.worker_notif_sync_failed)
            !status.online ->
                if (status.failedAttempts > 0) {
                    getString(R.string.worker_notif_reconnecting_attempt, status.failedAttempts)
                } else {
                    getString(R.string.worker_notif_connecting_router)
                }
            !LlmBridge.connected -> getString(R.string.worker_notif_waiting_llm)
            model.isEmpty() ->
                if (queued > 0) {
                    getString(R.string.worker_notif_queue_models, queued)
                } else {
                    getString(R.string.worker_notif_waiting_model)
                }
            else -> getString(R.string.worker_notif_running_model, model)
        }
        val pauseSync = sync?.phase == "downloading" || sync?.phase == "verifying"
        val showTasks = sync != null || SyncTasks.tasks.value.any { it.state != SyncTaskState.Done }
        updateNotification(
            text = text,
            progress = sync?.takeIf { it.phase == "downloading" }?.percent,
            reconnect = handle != 0L && status?.online != true,
            pauseSync = pauseSync,
            showTasks = showTasks,
        )
    }

    // Last values logged, so the log only records transitions.
    private var lastOnline: Boolean? = null
    private var lastSyncPhase: String? = null
    private var lastModel: String? = null
    /** Last (activeModel, engineConfigJson) pair pushed to the Rust session. */
    private var lastReportedEngine: Pair<String, String>? = null

    /**
     * Reconciles the model actually resident in `:llm` (and its resolved
     * inference parameters) into the Rust session whenever connected.
     *
     * Covers states the Rust runner did not itself initiate: startup
     * `preloadDefault`, local switches, and reloads after a `:llm` restart.
     * Reconnects re-push from a clean baseline because offline resets
     * `lastReportedEngine`.
     */
    private fun reportEngineToRouter(status: NativeStatus?, model: String) {
        val currentHandle = handle
        if (currentHandle == 0L || status?.online != true || !NativeWorker.available()) {
            lastReportedEngine = null
            return
        }
        val config = if (model.isEmpty()) {
            ""
        } else {
            WorkerState.status.value.engineConfig.ifEmpty {
                bridge?.currentEngineConfig().orEmpty().also {
                    if (it.isNotEmpty()) WorkerState.publishEngineConfig(it)
                }
            }
        }
        val next = model to config
        if (next == lastReportedEngine) return
        runCatching { NativeWorker.reportEngineState(currentHandle, model, config) }
            .onSuccess { lastReportedEngine = next }
    }

    private fun logTransitions(status: NativeStatus?, model: String, syncEvents: List<SyncStatus>) {
        val online = status?.online == true
        val previousOnline = lastOnline
        lastOnline = online
        if (previousOnline != null && previousOnline != online) {
            if (online) {
                AppLog.info(TAG, getString(R.string.worker_log_router_connected))
            } else {
                AppLog.info(TAG, getString(R.string.worker_log_router_disconnected))
            }
        }

        // Non-terminal phases from the latest frame; terminal frames are
        // logged once each from the full event list below.
        val sync = status?.sync
        if (sync?.phase != lastSyncPhase) {
            lastSyncPhase = sync?.phase
            when (sync?.phase) {
                "downloading" -> AppLog.info(
                    TAG,
                    getString(R.string.worker_log_sync_started, sync.modelId),
                )
                "verifying" -> AppLog.info(
                    TAG,
                    getString(R.string.worker_log_sync_verifying, sync.modelId),
                )
            }
        }
        for (event in syncEvents) {
            when (event.phase) {
                "done" -> AppLog.info(
                    TAG,
                    getString(R.string.worker_log_sync_done, event.modelId),
                )
                "failed" -> if (event.error != "cancelled") {
                    AppLog.error(
                        TAG,
                        getString(
                            R.string.worker_log_sync_failed,
                            event.modelId,
                            event.error.ifEmpty { getString(R.string.worker_llm_unknown_error) },
                        ),
                    )
                } else {
                    AppLog.warn(
                        TAG,
                        getString(R.string.worker_log_sync_cancelled, event.modelId),
                    )
                }
            }
        }

        if (lastModel == null) {
            lastModel = model
        } else if (model != lastModel) {
            lastModel = model
            if (model.isNotEmpty()) {
                AppLog.info(TAG, getString(R.string.worker_log_model_loaded, model))
            } else {
                AppLog.info(TAG, getString(R.string.worker_log_model_unloaded))
            }
        }
    }

    /** Status snapshot of the native session, parsed from the JNI JSON. */
    private data class NativeStatus(
        val running: Boolean,
        val online: Boolean,
        val sync: SyncStatus?,
        /** Ordered progress events since the previous status poll. */
        val syncEvents: List<SyncStatus> = emptyList(),
        /** PC model repository, present after a repository request. */
        val repo: RepoSnapshot? = null,
        /** Why the last connect attempt failed; empty once online. */
        val linkError: String = "",
        /** Consecutive failed connect attempts since the last success. */
        val failedAttempts: Int = 0,
        /** Milliseconds until the next automatic reconnect (0 = none). */
        val retryInMs: Long = 0,
    )

    private fun parseSync(obj: JSONObject): SyncStatus = SyncStatus(
        modelId = obj.optString("model_id"),
        receivedBytes = obj.optLong("received_bytes"),
        totalBytes = obj.optLong("total_bytes"),
        phase = obj.optString("phase"),
        error = obj.optString("error"),
        url = obj.optString("url"),
    )

    private fun sessionStatus(): NativeStatus? {
        val json = runCatching { NativeWorker.status(handle) }.getOrNull() ?: return null
        return runCatching {
            val obj = JSONObject(json)
            val sync = obj.optJSONObject("sync")?.let(::parseSync)
            val eventsJson = obj.optJSONArray("sync_events")
            val syncEvents = buildList {
                if (eventsJson != null) {
                    for (index in 0 until eventsJson.length()) {
                        val item = eventsJson.optJSONObject(index) ?: continue
                        add(parseSync(item))
                    }
                }
            }
            NativeStatus(
                running = obj.optBoolean("running"),
                online = obj.optBoolean("online"),
                sync = sync,
                syncEvents = syncEvents,
                repo = parseRepo(obj),
                linkError = obj.optString("link_error"),
                failedAttempts = obj.optInt("failed_attempts"),
                retryInMs = obj.optLong("retry_in_ms"),
            )
        }.getOrNull()
    }

    /** Parses the `repo` object of the status JSON (absent until requested). */
    private fun parseRepo(status: JSONObject): RepoSnapshot? {
        val repo = status.optJSONObject("repo") ?: return null
        val modelsJson = repo.optJSONArray("models") ?: JSONArray()
        val models = buildList {
            for (index in 0 until modelsJson.length()) {
                val model = modelsJson.optJSONObject(index) ?: continue
                val sourcesJson = model.optJSONArray("sources") ?: JSONArray()
                val sources = buildList {
                    for (sourceIndex in 0 until sourcesJson.length()) {
                        val source = sourcesJson.optJSONObject(sourceIndex) ?: continue
                        add(
                            ModelSourceInfo(
                                kind = source.optString("kind"),
                                url = source.optString("url"),
                                priority = source.optInt("priority"),
                            ),
                        )
                    }
                }
                add(
                    RepoModelInfo(
                        id = model.optString("id"),
                        displayName = model.optString("display_name"),
                        quant = model.optString("quant"),
                        sizeBytes = model.optLong("size_bytes"),
                        nCtxMax = model.optInt("n_ctx_max"),
                        nCtxDefault = model.optInt("n_ctx_default"),
                        downloaded = model.optBoolean("downloaded"),
                        installed = model.optBoolean("installed"),
                        downloadState = model.optString("download_state"),
                        downloadError = model.optString("download_error"),
                        sources = sources,
                        file = model.optString("file"),
                        sha256 = model.optString("sha256"),
                        pcReceivedBytes = model.optLong("pc_received_bytes"),
                    ),
                )
            }
        }
        return RepoSnapshot(models = models, error = repo.optString("error"))
    }

    // ---------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------

    private fun createChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.worker_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.worker_notif_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun promoteToForeground(text: String, fromBoot: Boolean = false) {
        val notification = buildNotification(text)
        lastNotification = NotificationState(text, null, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 15+ cannot launch a dataSync FGS from BOOT_COMPLETED;
            // specialUse is still allowed there.
            val dataSync =
                if (fromBoot) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or dataSync,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        text: String,
        progress: Int? = null,
        reconnect: Boolean = false,
        pauseSync: Boolean = false,
        showTasks: Boolean = false,
    ): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, WorkerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val restart = PendingIntent.getService(
            this,
            2,
            Intent(this, WorkerService::class.java).setAction(ACTION_RESTART),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Bicycle Worker")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
        if (showTasks) {
            val tasks = PendingIntent.getActivity(
                this,
                4,
                Intent(this, MainActivity::class.java)
                    .putExtra(EXTRA_OPEN_ROUTE, ROUTE_SYNC_TASKS),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.worker_notif_action_tasks),
                    tasks,
                ).build(),
            )
        }
        if (pauseSync) {
            val pause = PendingIntent.getService(
                this,
                3,
                Intent(this, WorkerService::class.java).setAction(ACTION_PAUSE_SYNC),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.worker_notif_action_pause_sync),
                    pause,
                ).build(),
            )
        }
        // While the router is unreachable, offer a manual retry next to stop.
        if (reconnect) {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.worker_notif_action_reconnect),
                    restart,
                ).build(),
            )
        }
        builder.addAction(
            Notification.Action.Builder(
                null,
                getString(R.string.worker_notif_action_stop),
                stop,
            ).build(),
        )
        if (progress != null) {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    @Synchronized
    private fun updateNotification(
        text: String,
        progress: Int? = null,
        reconnect: Boolean = false,
        pauseSync: Boolean = false,
        showTasks: Boolean = false,
    ) {
        val state = NotificationState(text, progress, reconnect, pauseSync, showTasks)
        if (state == lastNotification) return
        lastNotification = state
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            NOTIFICATION_ID,
            buildNotification(text, progress, reconnect, pauseSync, showTasks),
        )
    }
}
