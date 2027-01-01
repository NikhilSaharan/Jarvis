package com.jarvis.assistant.debug

import android.content.Context
import android.os.Build
import android.util.Log
import com.jarvis.assistant.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Ships detailed J.A.R.V.I.S. runtime logs to Grafana Cloud Loki using the same HTTP Push API
 * and label convention (`Solution`, `Environment`, `Project`) as HealthmugLogger (Serilog Loki).
 *
 * Credentials are loaded at runtime from private app SharedPreferences (configured via UI) or
 * optional BuildConfig values injected from local.properties / CI secrets — never hardcoded.
 */
object GrafanaLokiLogSink {

    private const val TAG = "GrafanaLokiLogSink"
    private const val PREFS_NAME = "jarvis_loki_config"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_URL = "loki_url"
    private const val KEY_USER = "loki_user"
    private const val KEY_TOKEN = "loki_token"
    private const val KEY_ENVIRONMENT = "environment"
    private const val KEY_PROJECT = "project"
    private const val KEY_SOLUTION = "solution"

    private const val DEFAULT_SOLUTION = "Jarvis"
    private const val DEFAULT_PROJECT = "JarvisAndroid"
    private const val DEFAULT_ENVIRONMENT = "mobile"

    private const val MAX_BUFFER_SIZE = 1000
    private const val FLUSH_BATCH_SIZE = 20
    private const val FLUSH_INTERVAL_SECONDS = 3L
    private const val MAX_BACKOFF_MS = 60_000L
    private const val BASE_BACKOFF_MS = 2_000L

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val SECRET_PATTERNS = listOf(
        Regex("""gsk_[A-Za-z0-9_\-]{10,}"""),
        Regex("""AIza[0-9A-Za-z_\-]{20,}"""),
        Regex("""glc_[A-Za-z0-9_=+\-]{16,}"""),
        Regex("""(?i)(Bearer|Basic)\s+[A-Za-z0-9_=+\-./]{12,}"""),
        Regex("""(?i)(api[_-]?key|token|password|secret)\s*[:=]\s*["']?[^\s"',;}]{8,}["']?""")
    )

    data class LokiConfig(
        val enabled: Boolean = false,
        val url: String = "",
        val user: String = "",
        val token: String = "",
        val solution: String = DEFAULT_SOLUTION,
        val project: String = DEFAULT_PROJECT,
        val environment: String = DEFAULT_ENVIRONMENT
    ) {
        fun isUsable(): Boolean = enabled && url.isNotBlank() && normalizePushUrl(url) != null
    }

    data class LogEntry(
        val timestampNanos: String,
        val level: String,
        val category: String,
        val message: String
    )

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "jarvis-loki-sink").apply { isDaemon = true }
    }

    @Volatile
    private var config: LokiConfig = LokiConfig()

    @Volatile
    private var deviceTag: String = "android"

    @Volatile
    private var backoffUntilMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var flushTask: ScheduledFuture<*>? = null

    @Volatile
    private var httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    fun init(context: Context) {
        val appCtx = context.applicationContext
        deviceTag = "${Build.MANUFACTURER}-${Build.MODEL}-v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
            .replace(" ", "_")
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_URL
        val user = prefs.getString(KEY_USER, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_USER
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_TOKEN
        val defaultEnabled = url.isNotBlank()
        val enabled = prefs.getBoolean(KEY_ENABLED, defaultEnabled)
        val env = prefs.getString(KEY_ENVIRONMENT, null)?.takeIf { it.isNotBlank() }
            ?: if (BuildConfig.DEBUG) "Development" else "Production"
        val project = prefs.getString(KEY_PROJECT, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_PROJECT
        val solution = prefs.getString(KEY_SOLUTION, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SOLUTION

        config = LokiConfig(
            enabled = enabled,
            url = url.trim(),
            user = user.trim(),
            token = token.trim(),
            solution = solution.trim(),
            project = project.trim(),
            environment = env.trim()
        )
        ensureScheduledFlush()
    }

    fun getConfig(context: Context): LokiConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_URL
        val user = prefs.getString(KEY_USER, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_USER
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.LOKI_TOKEN
        val enabled = prefs.getBoolean(KEY_ENABLED, url.isNotBlank())
        val env = prefs.getString(KEY_ENVIRONMENT, null)?.takeIf { it.isNotBlank() }
            ?: if (BuildConfig.DEBUG) "Development" else "Production"
        val project = prefs.getString(KEY_PROJECT, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_PROJECT
        val solution = prefs.getString(KEY_SOLUTION, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SOLUTION
        return LokiConfig(enabled, url, user, token, solution, project, env)
    }

    fun saveConfig(
        context: Context,
        enabled: Boolean,
        url: String,
        user: String,
        token: String,
        environment: String = if (BuildConfig.DEBUG) "Development" else "Production",
        project: String = DEFAULT_PROJECT,
        solution: String = DEFAULT_SOLUTION
    ) {
        val cleanUrl = url.trim()
        val cleanUser = user.trim()
        val cleanToken = token.trim()
        val cleanEnv = environment.trim().ifBlank { DEFAULT_ENVIRONMENT }
        val cleanProject = project.trim().ifBlank { DEFAULT_PROJECT }
        val cleanSolution = solution.trim().ifBlank { DEFAULT_SOLUTION }

        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_URL, cleanUrl)
            .putString(KEY_USER, cleanUser)
            .putString(KEY_TOKEN, cleanToken)
            .putString(KEY_ENVIRONMENT, cleanEnv)
            .putString(KEY_PROJECT, cleanProject)
            .putString(KEY_SOLUTION, cleanSolution)
            .apply()

        config = LokiConfig(enabled, cleanUrl, cleanUser, cleanToken, cleanSolution, cleanProject, cleanEnv)
        consecutiveFailures = 0
        backoffUntilMs = 0L
        ensureScheduledFlush()
    }

    fun isEnabled(): Boolean = config.isUsable()

    fun enqueue(category: String, formattedMessage: String, timestampMs: Long = System.currentTimeMillis()) {
        val cfg = config
        if (!cfg.isUsable()) return

        val level = inferLevel(category, formattedMessage)
        val safeMsg = redactSecrets(formattedMessage)
        val enriched = "device=$deviceTag category=$category $safeMsg"
        val entry = LogEntry(
            timestampNanos = "${timestampMs}000000",
            level = level,
            category = category,
            message = enriched
        )

        var shouldFlushNow = false
        synchronized(lock) {
            buffer.addLast(entry)
            while (buffer.size > MAX_BUFFER_SIZE) {
                buffer.removeFirst()
            }
            if (buffer.size >= FLUSH_BATCH_SIZE) {
                shouldFlushNow = true
            }
        }
        if (shouldFlushNow) {
            scheduler.execute { flushOnce() }
        }
    }

    /**
     * Immediately sends a single diagnostic ping log line to verify Loki connectivity.
     * Runs on caller's thread — call from a background thread.
     */
    fun sendTestLog(cfg: LokiConfig = config): Result<Int> {
        val entry = LogEntry(
            timestampNanos = "${System.currentTimeMillis()}000000",
            level = "info",
            category = "LOKI_TEST",
            message = "device=$deviceTag category=LOKI_TEST Grafana Loki test log from J.A.R.V.I.S."
        )
        return pushBatch(httpClient, cfg, listOf(entry))
    }

    internal fun flushOnce(
        client: OkHttpClient = httpClient,
        cfg: LokiConfig = config,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!cfg.isUsable()) return false
        if (nowMs < backoffUntilMs) return false

        val batch = synchronized(lock) {
            if (buffer.isEmpty()) return false
            val taken = ArrayList<LogEntry>(min(FLUSH_BATCH_SIZE, buffer.size))
            repeat(min(FLUSH_BATCH_SIZE, buffer.size)) {
                taken.add(buffer.removeFirst())
            }
            taken
        }

        val result = pushBatch(client, cfg, batch)
        return if (result.isSuccess) {
            consecutiveFailures = 0
            backoffUntilMs = 0L
            true
        } else {
            consecutiveFailures++
            val expMs = min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L shl min(consecutiveFailures, 5)))
            backoffUntilMs = nowMs + expMs
            // Re-queue dropped batch at front if capacity allows
            synchronized(lock) {
                for (item in batch.asReversed()) {
                    if (buffer.size < MAX_BUFFER_SIZE) {
                        buffer.addFirst(item)
                    }
                }
            }
            safeLogWarn("Loki push failed (attempt=$consecutiveFailures): ${result.exceptionOrNull()?.message}")
            false
        }
    }

    internal fun pushBatch(
        client: OkHttpClient,
        cfg: LokiConfig,
        entries: List<LogEntry>
    ): Result<Int> {
        val pushUrl = normalizePushUrl(cfg.url)
            ?: return Result.failure(IllegalArgumentException("Invalid Loki URL"))
        if (entries.isEmpty()) return Result.success(204)

        return try {
            val payload = buildPushPayloadJson(cfg, entries)
            val builder = Request.Builder()
                .url(pushUrl)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))

            val authHeader = buildBasicAuthHeader(cfg.user, cfg.token)
            if (authHeader != null) {
                builder.header("Authorization", authHeader)
            }

            client.newCall(builder.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    Result.success(resp.code)
                } else {
                    Result.failure(RuntimeException("HTTP ${resp.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal fun normalizePushUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return null
        return if (trimmed.endsWith("/loki/api/v1/push")) {
            trimmed
        } else {
            "$trimmed/loki/api/v1/push"
        }
    }

    internal fun buildBasicAuthHeader(user: String, token: String): String? {
        if (user.isBlank() || token.isBlank()) return null
        val encoded = Base64.getEncoder().encodeToString("$user:$token".toByteArray(Charsets.UTF_8))
        return "Basic $encoded"
    }

    internal fun inferLevel(category: String, message: String): String {
        val combined = "$category $message".lowercase()
        return when {
            combined.contains("crash") || combined.contains("exception") || combined.contains("error") || combined.contains("fail") -> "error"
            combined.contains("warn") || combined.contains("429") || combined.contains("timeout") || combined.contains("ignored") -> "warning"
            category.equals("UI_TREE", ignoreCase = true) -> "debug"
            else -> "info"
        }
    }

    internal fun redactSecrets(input: String): String {
        var out = input
        for (pattern in SECRET_PATTERNS) {
            out = pattern.replace(out) { m ->
                val value = m.value
                when {
                    value.startsWith("gsk_") -> "gsk_[REDACTED]"
                    value.startsWith("AIza") -> "AIza[REDACTED]"
                    value.startsWith("glc_") -> "glc_[REDACTED]"
                    value.lowercase().startsWith("bearer ") -> "Bearer [REDACTED]"
                    value.lowercase().startsWith("basic ") -> "Basic [REDACTED]"
                    value.contains('=') -> "${value.substringBefore('=')}=[REDACTED]"
                    value.contains(':') -> "${value.substringBefore(':')}: [REDACTED]"
                    else -> "[REDACTED]"
                }
            }
        }
        return out
    }

    internal fun buildPushPayloadJson(cfg: LokiConfig, entries: List<LogEntry>): String {
        val grouped = entries.groupBy { it.level }
        val sb = StringBuilder()
        sb.append("""{"streams":[""")
        var firstStream = true
        for ((level, items) in grouped) {
            if (!firstStream) sb.append(',')
            firstStream = false
            sb.append("""{"stream":{""")
            sb.append(""""Solution":"${escapeJson(cfg.solution)}",""")
            sb.append(""""Environment":"${escapeJson(cfg.environment)}",""")
            sb.append(""""Project":"${escapeJson(cfg.project)}",""")
            sb.append(""""level":"${escapeJson(level)}"""")
            sb.append("""},"values":[""")
            items.forEachIndexed { idx, entry ->
                if (idx > 0) sb.append(',')
                sb.append("""["${escapeJson(entry.timestampNanos)}","${escapeJson(entry.message)}"]""")
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    internal fun clearBufferForTest() {
        synchronized(lock) { buffer.clear() }
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    internal fun bufferSizeForTest(): Int = synchronized(lock) { buffer.size }

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun ensureScheduledFlush() {
        synchronized(lock) {
            if (flushTask != null) return
            flushTask = scheduler.scheduleAtFixedRate(
                {
                    try {
                        flushOnce()
                    } catch (e: Exception) {
                        safeLogWarn("Scheduled Loki flush error: ${e.message}")
                    }
                },
                FLUSH_INTERVAL_SECONDS,
                FLUSH_INTERVAL_SECONDS,
                TimeUnit.SECONDS
            )
        }
    }

    private fun safeLogWarn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: Throwable) {
            // Ignored in plain JVM unit tests where android.util.Log is not mocked
        }
    }
}
