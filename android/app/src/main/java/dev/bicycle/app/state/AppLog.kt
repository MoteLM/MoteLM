package dev.bicycle.app.state

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory log ring shown on the 日志 page.
 *
 * Holds the Kotlin layer's events (service lifecycle, connection and sync
 * transitions, pairing, model interactions) plus the Rust worker's tracing
 * events, drained through JNI by the foreground service.
 */
object AppLog {
    enum class Level { INFO, WARN, ERROR }

    data class Entry(
        /** Monotonic id: stable LazyColumn key while old entries fall off. */
        val id: Long,
        val timestamp: Long,
        val level: Level,
        val tag: String,
        val message: String,
    ) {
        // Formatted once: the log page renders every visible entry and used
        // to allocate a SimpleDateFormat per line on every recomposition.
        private val timeText: String by lazy(LazyThreadSafetyMode.NONE) {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
        }

        fun time(): String = timeText

        /** One plain-text line, used when copying the log. */
        fun line(): String = "$timeText ${level.name} $tag: $message"
    }

    const val CAPACITY = 500
    private const val PREFS = "app_logs"
    private const val KEY_ENTRIES = "entries"

    private val nextId = AtomicLong(1)
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "app-log-persist").apply { isDaemon = true }
    }
    private val persistLock = Any()
    private var persistScheduled = false

    @Volatile
    private var appContext: Context? = null
    private var attached = false

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** 绑定应用上下文并恢复上次进程保存的历史日志（幂等）。 */
    fun attach(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            appContext = app
            if (attached) return
            attached = true
            val raw = runCatching {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_ENTRIES, null)
            }.getOrNull() ?: return
            val restored = decodeEntries(raw)
            if (restored.isEmpty()) return
            val maxId = restored.maxOfOrNull { it.id } ?: 0L
            nextId.updateAndGet { current -> maxOf(current, maxId + 1L) }
            _entries.update { old ->
                (restored + old)
                    .distinctBy { it.id }
                    .sortedBy { it.id }
                    .takeLast(CAPACITY)
            }
        }
    }

    internal fun encodeEntries(entries: List<Entry>): String = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject()
                    .put("id", entry.id)
                    .put("timestamp", entry.timestamp)
                    .put("level", entry.level.name)
                    .put("tag", entry.tag)
                    .put("message", entry.message),
            )
        }
    }.toString()

    internal fun decodeEntries(raw: String): List<Entry> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: continue
                val level = runCatching {
                    Level.valueOf(obj.optString("level"))
                }.getOrDefault(Level.INFO)
                add(
                    Entry(
                        id = obj.optLong("id"),
                        timestamp = obj.optLong("timestamp"),
                        level = level,
                        tag = obj.optString("tag"),
                        message = obj.optString("message"),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun schedulePersist() {
        val context = appContext ?: return
        synchronized(persistLock) {
            if (persistScheduled) return
            persistScheduled = true
        }
        val snapshot = _entries.value
        persistExecutor.execute {
            runCatching {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (snapshot.isEmpty()) {
                    prefs.edit().remove(KEY_ENTRIES).apply()
                } else {
                    prefs.edit().putString(KEY_ENTRIES, encodeEntries(snapshot)).apply()
                }
            }
            synchronized(persistLock) { persistScheduled = false }
            if (_entries.value !== snapshot) schedulePersist()
        }
    }

    fun info(tag: String, message: String) = add(Level.INFO, tag, message)
    fun warn(tag: String, message: String) = add(Level.WARN, tag, message)
    fun error(tag: String, message: String) = add(Level.ERROR, tag, message)

    /** Records an entry forwarded from the Rust worker's tracing. */
    fun record(level: Level, tag: String, message: String) = add(level, tag, message)

    fun clear() {
        _entries.value = emptyList()
        schedulePersist()
    }

    private fun add(level: Level, tag: String, message: String) {
        _entries.update { old ->
            (
                old + Entry(
                    id = nextId.getAndIncrement(),
                    timestamp = System.currentTimeMillis(),
                    level = level,
                    tag = tag,
                    message = message,
                )
                ).takeLast(CAPACITY)
        }
        schedulePersist()
    }
}
