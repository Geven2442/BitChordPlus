package com.music.bitchord.data.connector

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.music.bitchord.BuildConfig
import com.music.bitchord.auth.EncryptedPrefs
import com.music.bitchord.data.DebugLog as Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The phone's half of the Claude connector.
 *
 * The connector server (in `connector/` at the root of this repo) is what
 * Claude talks to. The phone can't be reached from the internet, so it dials
 * out instead: one WebSocket to `<server>/device`, held open while the feature
 * is on, over which the server sends commands and the phone answers them. The
 * commands themselves are in [ConnectorCommands].
 *
 * Off by default. Turning it on needs the server's address and the device
 * token from its `.env`; both are kept in the encrypted prefs only, and if
 * the Keystore can't open those the feature stays off rather than keep the
 * token in plain text.
 */
object ClaudeLink {

    private const val TAG = "ClaudeLink"
    private const val SECRET_PREFS = "claude_connector_secure"
    private const val KEY_SERVER = "server_url"
    private const val KEY_TOKEN = "device_token"
    private const val KEY_ENABLED = "enabled"

    /** Same as the server's own limit; a bigger answer is cut rather than dropped. */
    private const val MAX_FRAME_CHARS = 500_000

    /** The server gives up on a command after its own timeout; this is the phone's ceiling. */
    private const val COMMAND_TIMEOUT_MS = 60_000L

    enum class Connection { OFF, CONNECTING, LIVE, REJECTED }

    /** Why the last attempt didn't hold; the settings row words it. */
    enum class Problem { UNREACHABLE, BAD_TOKEN, REPLACED }

    /** Why [configure] refused to save. */
    enum class ConfigError { STORAGE, BAD_URL, SHORT_TOKEN }

    data class State(
        val enabled: Boolean = false,
        val serverUrl: String = "",
        val hasToken: Boolean = false,
        val connection: Connection = Connection.OFF,
        val problem: Problem? = null,
        /** False when the Keystore couldn't open the encrypted prefs. */
        val storageAvailable: Boolean = true,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val http by lazy {
        HttpClient(OkHttp) {
            engine {
                config {
                    // A socket that waits for Claude can be quiet for hours; the
                    // pings below and the server's own are what say it's alive.
                    readTimeout(0, TimeUnit.MILLISECONDS)
                    connectTimeout(15, TimeUnit.SECONDS)
                    pingInterval(20, TimeUnit.SECONDS)
                    retryOnConnectionFailure(true)
                }
            }
            install(WebSockets)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private lateinit var appContext: Context
    private var prefs: SharedPreferences? = null
    private var token: String? = null
    private val sendLock = Mutex()

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = EncryptedPrefs.openSecure(appContext, SECRET_PREFS)
        val p = prefs
        if (p == null) {
            _state.value = State(storageAvailable = false)
            return
        }
        token = p.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        _state.value = State(
            enabled = p.getBoolean(KEY_ENABLED, false),
            serverUrl = p.getString(KEY_SERVER, "").orEmpty(),
            hasToken = token != null,
        )
        if (_state.value.enabled) start()
    }

    /**
     * Saves the address and, when [newToken] isn't blank, the token, then
     * (re)connects if the feature is on. A blank [newToken] keeps the old one,
     * so the settings dialog never has to show it back.
     */
    fun configure(serverUrl: String, newToken: String, enabled: Boolean): ConfigError? {
        val p = prefs ?: return ConfigError.STORAGE
        val url = normalizeServer(serverUrl) ?: return ConfigError.BAD_URL
        val tokenToKeep = newToken.trim().ifEmpty { token.orEmpty() }
        if (enabled && tokenToKeep.length < 32) return ConfigError.SHORT_TOKEN
        p.edit()
            .putString(KEY_SERVER, url)
            .putString(KEY_TOKEN, tokenToKeep)
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        token = tokenToKeep.ifEmpty { null }
        _state.update {
            it.copy(enabled = enabled, serverUrl = url, hasToken = token != null, problem = null)
        }
        stop()
        if (enabled) start()
        return null
    }

    fun forget() {
        prefs?.edit()?.clear()?.apply()
        token = null
        stop()
        _state.update { State(storageAvailable = it.storageAvailable) }
    }

    private fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch { runSocketLoop() }
    }

    private fun stop() {
        loop?.cancel()
        loop = null
        _state.update { it.copy(connection = Connection.OFF) }
    }

    private suspend fun runSocketLoop() {
        var backoffMs = 1_000L
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val held = token ?: return
            val url = deviceUrl(_state.value.serverUrl) ?: return
            var rejected = false
            try {
                _state.update { it.copy(connection = Connection.CONNECTING) }
                http.webSocket(urlString = url, request = { header("Authorization", "Bearer $held") }) {
                    backoffMs = 1_000L
                    _state.update { it.copy(connection = Connection.LIVE, problem = null) }
                    sendJson(hello())
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            val text = frame.readText()
                            launch { onFrame(this@webSocket, text) }
                        }
                    }
                    val reason = closeReason.await()
                    when (reason?.code?.toInt()) {
                        4401 -> {
                            rejected = true
                            _state.update {
                                it.copy(connection = Connection.REJECTED, problem = Problem.BAD_TOKEN)
                            }
                        }
                        4409 -> {
                            // Another phone took over. Reconnecting would only take it
                            // back, and the two would trade places forever; this one
                            // waits until it's switched off and on again.
                            rejected = true
                            _state.update { it.copy(connection = Connection.OFF, problem = Problem.REPLACED) }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "connector socket dropped: ${failure.javaClass.simpleName}")
                _state.update { it.copy(problem = Problem.UNREACHABLE) }
            }
            // A wrong token stays wrong, and a replaced phone shouldn't fight back.
            if (rejected) return
            _state.update { it.copy(connection = Connection.CONNECTING) }
            delay(backoffMs / 2 + Random.nextLong(backoffMs + 1))
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun onFrame(session: DefaultClientWebSocketSession, text: String) {
        val msg = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        if (msg["type"]?.jsonPrimitive?.contentOrNull != "cmd") return
        val id = msg["id"]?.jsonPrimitive?.contentOrNull ?: return
        val name = msg["name"]?.jsonPrimitive?.contentOrNull ?: return
        val args = (msg["args"] as? JsonObject) ?: JsonObject(emptyMap())
        val reply = try {
            val data = withTimeout(COMMAND_TIMEOUT_MS) { ConnectorCommands.run(appContext, name, args) }
            buildJsonObject {
                put("id", id)
                put("type", "result")
                put("ok", true)
                put("data", data)
            }
        } catch (refused: ConnectorCommands.Refused) {
            failure(id, refused.message ?: "refused")
        } catch (timeout: TimeoutCancellationException) {
            failure(id, "The phone took too long to answer.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "command $name failed: ${error.javaClass.simpleName}")
            failure(id, "The phone couldn't do that: ${error.message ?: error.javaClass.simpleName}")
        }
        session.sendJson(reply)
    }

    private fun failure(id: String, message: String) = buildJsonObject {
        put("id", id)
        put("type", "result")
        put("ok", false)
        put("error", message.take(500))
    }

    private fun hello() = buildJsonObject {
        put("type", "hello")
        put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        put("version", BuildConfig.VERSION_NAME)
    }

    private suspend fun DefaultClientWebSocketSession.sendJson(obj: JsonObject) {
        var text = obj.toString()
        if (text.length > MAX_FRAME_CHARS) {
            val id = (obj["id"] ?: JsonNull)
            text = buildJsonObject {
                put("id", id)
                put("type", "result")
                put("ok", false)
                put("error", "The answer was too large; ask for fewer items.")
            }.toString()
        }
        sendLock.withLock { outgoing.send(Frame.Text(text)) }
    }

    private fun normalizeServer(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "https://${uri.host}$port"
    }

    private fun deviceUrl(server: String): String? =
        normalizeServer(server)?.replaceFirst("https://", "wss://")?.plus("/device")
}
