package top.e404.emorepo.qqbot

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.DiagnosticSanitizer

data class QqC2cAttachment(
    val url: String,
    val contentType: String? = null,
)

data class QqC2cMessageEvent(
    val msgId: String,
    val userOpenid: String,
    val content: String,
    val attachments: List<QqC2cAttachment>,
)

/**
 * QQ 官方机器人 WebSocket 网关客户端：
 * 订阅 GROUP_AND_C2C_EVENT（1 << 25），仅分发单聊 C2C_MESSAGE_CREATE，维护心跳、Resume 与指数退避重连。
 */
class QqBotGatewayClient(
    private val apiClient: OkHttpQqBotApiClient,
    private val scope: CoroutineScope,
    private val secrets: List<String>,
    private val onStatusChanged: (connected: Boolean, botUsername: String?, error: String?) -> Unit,
    private val onC2cMessage: suspend (QqC2cMessageEvent) -> Unit,
) {
    private val lock = Any()
    private val stopped = AtomicBoolean(false)
    private var activeWebSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var sessionId: String? = null
    private var lastSeq: Long? = null
    private var reconnectAttempt = 0
    private var currentBotUsername: String? = null

    fun start() {
        stopped.set(false)
        scope.launch(Dispatchers.IO) {
            connectInternal()
        }
    }

    fun stop() {
        stopped.set(true)
        synchronized(lock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            activeWebSocket?.close(1000, "shutdown")
            activeWebSocket = null
        }
        onStatusChanged(false, null, null)
    }

    private fun connectInternal() {
        if (stopped.get()) return
        onStatusChanged(false, currentBotUsername, null)
        val gatewayUrl: String
        val token: String
        try {
            gatewayUrl = apiClient.getGatewayUrl()
            token = apiClient.getAccessToken()
        } catch (error: Exception) {
            val safeError = DiagnosticSanitizer.mostSpecificMessage(error, secrets)
            DiagnosticLogger.error("qqbot_gateway", "connect_failed", message = safeError, error = error, secrets = secrets)
            onStatusChanged(false, null, safeError)
            scheduleReconnect()
            return
        }

        DiagnosticLogger.info("qqbot_gateway", "connecting", fields = mapOf("url" to gatewayUrl))
        val request = Request.Builder().url(gatewayUrl).build()
        val ws = apiClient.httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleFrame(webSocket, token, text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleDisconnected(webSocket, code, reason.ifBlank { null })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val safeError = DiagnosticSanitizer.mostSpecificMessage(t, secrets)
                    DiagnosticLogger.warn("qqbot_gateway", "socket_failure", message = safeError, error = t, secrets = secrets)
                    handleDisconnected(webSocket, 0, safeError)
                }
            },
        )
        synchronized(lock) {
            if (stopped.get()) {
                ws.close(1000, "shutdown")
                return
            }
            activeWebSocket?.close(1000, "replaced")
            activeWebSocket = ws
        }
    }

    private fun handleFrame(webSocket: WebSocket, token: String, rawText: String) {
        val payload = runCatching { JsonParser.parseString(rawText).asJsonObject }.getOrNull() ?: return
        val seq = payload.get("s")?.takeIf { !it.isJsonNull }?.asLong
        if (seq != null) {
            synchronized(lock) { lastSeq = seq }
        }
        val op = payload.get("op")?.takeIf { !it.isJsonNull }?.asInt ?: return
        when (op) {
            OP_HELLO -> {
                val intervalMs = payload.getAsJsonObject("d")
                    ?.get("heartbeat_interval")
                    ?.takeIf { !it.isJsonNull }
                    ?.asLong
                    ?: 30_000L
                startHeartbeat(webSocket, intervalMs)
                val (resumeSession, resumeSeq) = synchronized(lock) { sessionId to lastSeq }
                if (!resumeSession.isNullOrBlank() && resumeSeq != null) {
                    sendJson(
                        webSocket,
                        JsonObject().apply {
                            addProperty("op", OP_RESUME)
                            add(
                                "d",
                                JsonObject().apply {
                                    addProperty("token", "QQBot $token")
                                    addProperty("session_id", resumeSession)
                                    addProperty("seq", resumeSeq)
                                },
                            )
                        },
                    )
                } else {
                    sendJson(
                        webSocket,
                        JsonObject().apply {
                            addProperty("op", OP_IDENTIFY)
                            add(
                                "d",
                                JsonObject().apply {
                                    addProperty("token", "QQBot $token")
                                    addProperty("intents", GROUP_AND_C2C_INTENT)
                                    add("shard", JsonArray().apply { add(0); add(1) })
                                    add(
                                        "properties",
                                        JsonObject().apply {
                                            addProperty("\$os", "android")
                                            addProperty("\$browser", "emorepo-android")
                                            addProperty("\$device", "emorepo-android")
                                        },
                                    )
                                },
                            )
                        },
                    )
                }
            }

            OP_DISPATCH -> {
                val eventType = payload.get("t")?.takeIf { !it.isJsonNull }?.asString ?: return
                val data = payload.get("d")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
                when (eventType) {
                    "READY" -> {
                        val sid = data.get("session_id")?.takeIf { !it.isJsonNull }?.asString
                        val botName = data.getAsJsonObject("user")
                            ?.get("username")
                            ?.takeIf { !it.isJsonNull }
                            ?.asString
                        synchronized(lock) {
                            sessionId = sid
                            reconnectAttempt = 0
                            currentBotUsername = botName
                        }
                        DiagnosticLogger.info(
                            "qqbot_gateway",
                            "ready",
                            fields = mapOf("bot" to (botName ?: "unknown")),
                        )
                        onStatusChanged(true, botName, null)
                    }

                    "RESUMED" -> {
                        synchronized(lock) { reconnectAttempt = 0 }
                        DiagnosticLogger.info("qqbot_gateway", "resumed")
                        onStatusChanged(true, currentBotUsername, null)
                    }

                    "C2C_MESSAGE_CREATE" -> {
                        val event = parseC2cEvent(data) ?: return
                        scope.launch(Dispatchers.IO) {
                            runCatching { onC2cMessage(event) }.onFailure { error ->
                                DiagnosticLogger.error(
                                    "qqbot_gateway",
                                    "message_handler_failed",
                                    message = DiagnosticSanitizer.mostSpecificMessage(error, secrets),
                                    error = error,
                                    secrets = secrets,
                                )
                            }
                        }
                    }
                }
            }

            OP_RECONNECT -> {
                DiagnosticLogger.info("qqbot_gateway", "server_reconnect")
                webSocket.close(4000, "reconnect")
            }

            OP_INVALID_SESSION -> {
                DiagnosticLogger.warn("qqbot_gateway", "invalid_session")
                synchronized(lock) {
                    sessionId = null
                    lastSeq = null
                }
                webSocket.close(4000, "invalid_session")
            }
        }
    }

    private fun startHeartbeat(webSocket: WebSocket, intervalMs: Long) {
        synchronized(lock) {
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive && !stopped.get()) {
                    delay(intervalMs)
                    val seq = synchronized(lock) { lastSeq }
                    sendJson(
                        webSocket,
                        JsonObject().apply {
                            addProperty("op", OP_HEARTBEAT)
                            if (seq == null) add("d", null) else addProperty("d", seq)
                        },
                    )
                }
            }
        }
    }

    private fun handleDisconnected(webSocket: WebSocket, code: Int, reason: String?) {
        val wasActive = synchronized(lock) {
            if (activeWebSocket !== webSocket) return@synchronized false
            activeWebSocket = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            if (code in FATAL_SESSION_CODES) {
                sessionId = null
                lastSeq = null
            }
            true
        }
        if (!wasActive || stopped.get()) return
        onStatusChanged(false, currentBotUsername, reason)
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (stopped.get()) return
        synchronized(lock) {
            if (reconnectJob?.isActive == true) return
            reconnectAttempt += 1
            val shift = (reconnectAttempt - 1).coerceAtMost(5)
            val delayMs = (1000L shl shift).coerceAtMost(30_000L)
            reconnectJob = scope.launch(Dispatchers.IO) {
                delay(delayMs)
                synchronized(lock) { reconnectJob = null }
                connectInternal()
            }
        }
    }

    private fun sendJson(webSocket: WebSocket, json: JsonObject) {
        webSocket.send(json.toString())
    }

    companion object {
        private const val GROUP_AND_C2C_INTENT = 1 shl 25
        private const val OP_DISPATCH = 0
        private const val OP_HEARTBEAT = 1
        private const val OP_IDENTIFY = 2
        private const val OP_RESUME = 6
        private const val OP_RECONNECT = 7
        private const val OP_INVALID_SESSION = 9
        private const val OP_HELLO = 10
        private val FATAL_SESSION_CODES = setOf(4004, 4010, 4011, 4012, 4013, 4014)

        internal fun parseC2cEvent(data: JsonObject): QqC2cMessageEvent? {
            val msgId = data.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val author = data.get("author")?.takeIf { it.isJsonObject }?.asJsonObject
            val openid = author?.get("user_openid")?.takeIf { !it.isJsonNull }?.asString?.trim()
                ?: author?.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim()
                ?: ""
            if (msgId.isEmpty() || openid.isEmpty()) return null
            val content = data.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val attachments = data.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { element ->
                    val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val url = obj.get("url")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                    val contentType = obj.get("content_type")?.takeIf { !it.isJsonNull }?.asString
                    QqC2cAttachment(url = url, contentType = contentType)
                }
                .orEmpty()
            return QqC2cMessageEvent(
                msgId = msgId,
                userOpenid = openid,
                content = content,
                attachments = attachments,
            )
        }
    }
}
