package top.e404.emorepo.protocol.version

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import top.e404.emorepo.protocol.ProtocolException

data class ProtocolVersion(
    val version: Int,
)

class UnsupportedProtocolVersionException(
    val repositoryVersion: Int,
    val supportedVersion: Int = VersionJsonCodec.CURRENT_PROTOCOL_VERSION,
) : ProtocolException(
    "仓库协议版本（v$repositoryVersion）高于当前客户端支持版本（v$supportedVersion），请更新 EmoRepo",
)

object VersionJsonCodec {
    const val IMPLICIT_LEGACY_VERSION = 1
    const val LEGACY_USAGE_VERSION = 2
    const val CURRENT_PROTOCOL_VERSION = 3

    private val fieldNames = setOf("version")
    private val integerPattern = Regex("[1-9][0-9]*")
    private val gson: Gson = GsonBuilder()
        .disableHtmlEscaping()
        .setStrictness(Strictness.STRICT)
        .create()

    fun decode(content: String): ProtocolVersion {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            throw ProtocolException("version.json must not be empty")
        }
        val element = try {
            val reader = JsonReader(StringReader(trimmed)).apply {
                strictness = Strictness.STRICT
            }
            val parsed = JsonParser.parseReader(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw ProtocolException("version.json contains trailing data")
            }
            parsed
        } catch (error: ProtocolException) {
            throw error
        } catch (error: Exception) {
            throw ProtocolException("version.json is not valid JSON", error)
        }
        if (!element.isJsonObject) {
            throw ProtocolException("version.json must be a JSON object")
        }
        val obj = element.asJsonObject
        val unknown = obj.keySet() - fieldNames
        if (unknown.isNotEmpty()) {
            throw ProtocolException("version.json has unknown fields: ${unknown.sorted().joinToString()}")
        }
        val raw = obj.get("version") ?: throw ProtocolException("version.json is missing version")
        if (!raw.isJsonPrimitive || !raw.asJsonPrimitive.isNumber || !integerPattern.matches(raw.asString)) {
            throw ProtocolException("version.json version must be a positive integer")
        }
        val version = try {
            raw.asString.toInt()
        } catch (error: NumberFormatException) {
            throw ProtocolException("version.json version is outside int32 range", error)
        }
        return ProtocolVersion(version)
    }

    fun encode(protocolVersion: ProtocolVersion): String {
        if (protocolVersion.version <= 0) {
            throw ProtocolException("version must be a positive integer")
        }
        val obj = JsonObject().apply {
            addProperty("version", protocolVersion.version)
        }
        return gson.toJson(obj) + "\n"
    }

    fun requireSupported(version: Int, supportedVersion: Int = CURRENT_PROTOCOL_VERSION) {
        if (version <= 0) {
            throw ProtocolException("protocol version must be positive: $version")
        }
        if (version > supportedVersion) {
            throw UnsupportedProtocolVersionException(version, supportedVersion)
        }
    }
}
