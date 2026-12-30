package top.e404.emorepo.qqbot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.e404.emorepo.diagnostics.DiagnosticSanitizer

interface QqBotTransport {
    fun replyC2cMessage(openid: String, msgId: String, content: String)
    fun downloadAttachment(rawUrl: String): ByteArray
}

class QqBotApiException(
    message: String,
    val statusCode: Int = 0,
    val apiCode: String? = null,
) : IOException(message)

/**
 * 基于 OkHttp 的 QQ 开放平台 OpenAPI v2 客户端：
 * - 自动缓存并在过期前 60 秒主动刷新 access_token
 * - 获取 WebSocket Gateway URL
 * - 单聊被动回复（按 msg_id 自动递增 msg_seq 避免平台去重）
 * - 64 MiB 有界流式下载附件图片
 */
class OkHttpQqBotApiClient(
    private val appId: String,
    private val appSecret: String,
    private val apiBaseUrl: String = QQ_API_BASE_URL,
    private val tokenUrl: String = QQ_TOKEN_URL,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    internal val httpClient: OkHttpClient = defaultHttpClient(),
) : QqBotTransport {
    private val tokenLock = Any()
    private val seqLock = Any()
    private val msgSeqCache = LinkedHashMap<String, Int>()
    private var cachedToken: String? = null
    private var tokenExpiresAtMillis: Long = 0L

    fun getAccessToken(forceRefresh: Boolean = false): String = synchronized(tokenLock) {
        if (!forceRefresh && cachedToken != null && nowMillis() < tokenExpiresAtMillis - TOKEN_REFRESH_MARGIN_MILLIS) {
            return@synchronized cachedToken!!
        }
        val bodyJson = JsonObject().apply {
            addProperty("appId", appId)
            addProperty("clientSecret", appSecret)
        }
        val request = Request.Builder()
            .url(tokenUrl)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val payload = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            val token = payload?.get("access_token")?.takeIf { !it.isJsonNull }?.asString
            if (!response.isSuccessful || token.isNullOrBlank()) {
                val apiCode = payload?.get("code")?.takeIf { !it.isJsonNull }?.asString
                val detail = DiagnosticSanitizer.sanitize(
                    payload?.get("message")?.takeIf { !it.isJsonNull }?.asString ?: raw,
                    listOf(appSecret),
                ).orEmpty()
                throw QqBotApiException(
                    "获取 QQ AccessToken 失败 (HTTP ${response.code}, code=${apiCode ?: "unknown"}): $detail",
                    statusCode = response.code,
                    apiCode = apiCode,
                )
            }
            val expiresInSec = payload.get("expires_in")?.takeIf { !it.isJsonNull }?.asString?.toLongOrNull() ?: 7200L
            cachedToken = token
            tokenExpiresAtMillis = nowMillis() + expiresInSec * 1000L
            token
        }
    }

    fun getGatewayUrl(): String {
        val payload = requestJson("GET", "/gateway", body = null)
        val url = payload?.get("url")?.takeIf { !it.isJsonNull }?.asString
        if (url.isNullOrBlank() || !url.startsWith("ws")) {
            throw QqBotApiException("获取 QQ WebSocket 网关地址失败：返回缺少有效 url")
        }
        return url
    }

    override fun replyC2cMessage(openid: String, msgId: String, content: String) {
        if (content.isBlank()) return
        val seq = nextMsgSeq(msgId)
        val body = JsonObject().apply {
            addProperty("content", content)
            addProperty("msg_type", 0)
            addProperty("msg_id", msgId)
            addProperty("msg_seq", seq)
        }
        val encodedOpenid = URLEncoder.encode(openid, StandardCharsets.UTF_8.name())
        requestJson("POST", "/v2/users/$encodedOpenid/messages", body = body)
    }

    override fun downloadAttachment(rawUrl: String): ByteArray {
        val normalized = normalizeAttachmentUrl(rawUrl)
        val request = Request.Builder().url(normalized).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw QqBotApiException("下载附件失败 (HTTP ${response.code})", statusCode = response.code)
            }
            val responseBody = response.body ?: throw QqBotApiException("附件响应为空")
            val contentLength = responseBody.contentLength()
            if (contentLength > MAX_ATTACHMENT_BYTES) {
                throw QqBotApiException("附件体积超过 64 MiB 上限")
            }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            responseBody.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_ATTACHMENT_BYTES) {
                        throw QqBotApiException("附件体积超过 64 MiB 上限")
                    }
                    output.write(buffer, 0, read)
                }
            }
            return output.toByteArray()
        }
    }

    fun close() {
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    private fun requestJson(method: String, apiPath: String, body: JsonObject?, retriedAuth: Boolean = false): JsonObject? {
        val token = getAccessToken(forceRefresh = retriedAuth)
        val builder = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}$apiPath")
            .header("Authorization", "QQBot $token")
        if (method == "POST") {
            builder.post((body?.toString() ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (response.code == 401 && !retriedAuth) {
                synchronized(tokenLock) { cachedToken = null }
                return requestJson(method, apiPath, body, retriedAuth = true)
            }
            val raw = response.body?.string().orEmpty()
            val parsed = raw.takeIf(String::isNotBlank)?.let {
                runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
            }
            if (!response.isSuccessful) {
                val apiCode = parsed?.get("code")?.takeIf { !it.isJsonNull }?.asString
                val detail = DiagnosticSanitizer.sanitize(
                    parsed?.get("message")?.takeIf { !it.isJsonNull }?.asString ?: raw,
                    listOf(appSecret),
                ).orEmpty()
                throw QqBotApiException(
                    "QQ API $method $apiPath 失败 (HTTP ${response.code}, code=${apiCode ?: "unknown"}): $detail",
                    statusCode = response.code,
                    apiCode = apiCode,
                )
            }
            return parsed
        }
    }

    private fun nextMsgSeq(msgId: String): Int = synchronized(seqLock) {
        val next = (msgSeqCache.remove(msgId) ?: 0) + 1
        msgSeqCache[msgId] = next
        if (msgSeqCache.size > MAX_SEQ_CACHE_SIZE) {
            val oldest = msgSeqCache.entries.iterator().next().key
            msgSeqCache.remove(oldest)
        }
        next
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val TOKEN_REFRESH_MARGIN_MILLIS = 60_000L
        private const val MAX_ATTACHMENT_BYTES = 64L * 1024L * 1024L
        private const val MAX_SEQ_CACHE_SIZE = 2000

        fun normalizeAttachmentUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) throw QqBotApiException("附件缺少有效下载链接")
            val normalized = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
            val uri = runCatching { URI(normalized) }.getOrNull()
                ?: throw QqBotApiException("附件下载链接格式非法")
            val scheme = uri.scheme?.lowercase()
            if (scheme != "https" && scheme != "http") {
                throw QqBotApiException("附件下载链接协议不受支持")
            }
            return normalized
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(0, TimeUnit.SECONDS)
            .build()
    }
}
