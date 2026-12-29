package top.e404.emorepo.diagnostics

import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

internal enum class TelemetryUploadResult {
    ACCEPTED,
    RETRYABLE_FAILURE,
    REJECTED_CLIENT_ERROR,
}

internal fun interface TelemetryTransport {
    fun postBatch(endpoint: String, ingestKey: String, payloadJson: String): TelemetryUploadResult
}

internal object HttpTelemetryTransport : TelemetryTransport {
    private const val CONNECT_TIMEOUT_MILLIS = 8_000
    private const val READ_TIMEOUT_MILLIS = 12_000
    private const val HEADER_INGEST_KEY = "X-EmoRepo-Key"

    override fun postBatch(
        endpoint: String,
        ingestKey: String,
        payloadJson: String,
    ): TelemetryUploadResult = runCatching {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            readTimeout = READ_TIMEOUT_MILLIS
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty(HEADER_INGEST_KEY, ingestKey)
        }
        try {
            val bytes = payloadJson.toByteArray(StandardCharsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { out -> out.write(bytes) }
            val code = connection.responseCode
            when {
                code in 200..299 -> TelemetryUploadResult.ACCEPTED
                // 400/413 表示结构或体积被服务端明确拒绝，丢弃该批避免毒丸永久卡住队列
                code == 400 || code == 413 -> TelemetryUploadResult.REJECTED_CLIENT_ERROR
                else -> TelemetryUploadResult.RETRYABLE_FAILURE
            }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(TelemetryUploadResult.RETRYABLE_FAILURE)
}
