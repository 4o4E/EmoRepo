package top.e404.emorepo.repository

import java.io.IOException
import top.e404.emorepo.protocol.ProtocolException
import top.e404.emorepo.protocol.version.UnsupportedProtocolVersionException

private const val PACK_DIRECTORY_MISMATCH_DIAGNOSTIC = "root index.jsonl does not match pack directories"
private const val PACK_DIRECTORY_MISMATCH_MESSAGE = "表情包列表与仓库里的文件夹对不上，请在设置中导出诊断日志"

internal class PackDirectoryMismatchException(missing: List<String>, extra: List<String>) :
    ProtocolException("$PACK_DIRECTORY_MISMATCH_DIAGNOSTIC; missing=$missing, extra=$extra")

internal class ImportPackUnavailableException(packName: String) :
    ProtocolException("emoticon pack does not exist: $packName")

internal class ImportInputException(val userMessage: String) : ProtocolException(userMessage)

internal fun storedRepositoryErrorMessage(message: String): String =
    if (PACK_DIRECTORY_MISMATCH_DIAGNOSTIC in message) PACK_DIRECTORY_MISMATCH_MESSAGE else message

internal fun repositoryUserReason(error: Throwable): String? =
    generateSequence(error, Throwable::cause).firstNotNullOfOrNull {
        when (it) {
            is PackDirectoryMismatchException -> PACK_DIRECTORY_MISMATCH_MESSAGE
            is UnsupportedProtocolVersionException -> "表情仓由较新的版本创建，请更新 EmoRepo"
            is ImportPackUnavailableException -> "所选表情包不存在，请重新选择"
            is ImportInputException -> it.userMessage
            else -> it.message?.let { message ->
                storedRepositoryErrorMessage(message).takeIf { translated -> translated != message }
            }
        }
    }

internal fun importFailureReason(error: Throwable): String = repositoryUserReason(error) ?: when (error) {
    is SecurityException -> "无法访问所选图片，请重新选择"
    is IOException -> "无法读取或保存图片，请检查文件和手机存储空间"
    else -> "无法读取表情仓，请在 EmoRepo 设置中导出诊断日志"
}

internal data class ImportFeedback(
    val succeeded: Int,
    val duplicates: Int,
    val failed: Int,
    val failureReason: String? = null,
    val localCommitWarning: String? = null,
) {
    fun message(): String = buildString {
        when {
            succeeded == 0 && duplicates == 0 && failed > 0 -> append("未添加表情")
            succeeded == 0 -> append("未添加新表情，已有 ${duplicates} 张")
            else -> append("已添加 ${succeeded} 张到本机")
        }
        if (succeeded > 0 && duplicates > 0) append("，重复 ${duplicates} 张")
        if (failed > 0 && succeeded + duplicates > 0) append("，${failed} 张未添加")
        localCommitWarning?.let { append("。").append(it) }
        failureReason?.let { append("。").append(it) }
    }

    companion object {
        fun from(result: ManagementBatchResult, localCommitWarning: String? = null): ImportFeedback =
            ImportFeedback(
                succeeded = result.succeeded,
                duplicates = result.duplicated,
                failed = result.failed,
                failureReason = result.items.firstOrNull { it.status == ManagementStatus.FAILED }
                    ?.importError?.let(::importFailureReason),
                localCommitWarning = localCommitWarning,
            )
    }
}
