package top.e404.emorepo.qqbot

import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.DiagnosticSanitizer
import top.e404.emorepo.git.GitCommitResult
import top.e404.emorepo.protocol.ProtocolException
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.ImageContentInspector
import top.e404.emorepo.repository.ImportCandidate
import top.e404.emorepo.repository.ManagementStatus

interface QqBotLogger {
    fun info(event: String, fields: Map<String, Any?> = emptyMap())
    fun error(event: String, message: String, error: Throwable? = null, secrets: List<String> = emptyList())

    companion object {
        val DIAGNOSTIC = object : QqBotLogger {
            override fun info(event: String, fields: Map<String, Any?>) {
                DiagnosticLogger.info("qqbot_processor", event, fields = fields)
            }

            override fun error(event: String, message: String, error: Throwable?, secrets: List<String>) {
                DiagnosticLogger.error("qqbot_processor", event, message = message, error = error, secrets = secrets)
            }
        }
    }
}

/**
 * 纯 Kotlin QQ 官方机器人单聊表情收录业务编排：
 * - msg_id 幂等去重
 * - 一次性内存配对码 / 白名单鉴权（非授权消息静默忽略）
 * - 附件下载与魔数校验（不支持的消息/图片回复 msgUnsupported）
 * - 与 App 手动添加共用同一路径：直写 EmoticonRepository -> 立刻本地 commit -> 立刻回复 -> 登记统一 10 秒防抖推送
 */
class QqBotProcessor(
    private val settings: QqBotSettings,
    private val pairing: QqBotPairingSession,
    private val repository: EmoticonRepository,
    private val transport: QqBotTransport,
    private val secrets: List<String>,
    private val commitAndSchedulePush: (commitMessage: String) -> GitCommitResult,
    private val onLocalRepositoryChanged: () -> Unit = {},
    private val onPairedChanged: () -> Unit = {},
    private val onActivityError: (String) -> Unit = {},
    private val logger: QqBotLogger = QqBotLogger.DIAGNOSTIC,
) {
    private val dedupLock = Any()
    private val seenMsgIds = LinkedHashSet<String>()

    suspend fun handleMessage(event: QqC2cMessageEvent) {
        if (event.msgId.isBlank() || event.userOpenid.isBlank()) return
        if (isDuplicateEvent(event.msgId)) return

        // 未完成配对时仅匹配内存一次性配对码，其他消息静默忽略
        if (!pairing.isPaired()) {
            if (!pairing.tryPair(event.userOpenid, event.content)) {
                return
            }
            logger.info("paired")
            onPairedChanged()
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgPairingSuccess,
                mapOf("package" to settings.defaultPackage),
            )
            return
        }

        // 已配对后非授权用户一律静默忽略
        if (!pairing.isAuthorized(event.userOpenid)) {
            return
        }

        if (event.attachments.isEmpty()) {
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgUnsupported,
                mapOf("package" to settings.defaultPackage),
            )
            return
        }

        val validCandidates = mutableListOf<ImportCandidate>()
        var unsupportedCount = 0
        for ((index, attachment) in event.attachments.withIndex()) {
            if (attachment.url.isBlank()) {
                unsupportedCount += 1
                continue
            }
            val bytes = try {
                transport.downloadAttachment(attachment.url)
            } catch (error: Exception) {
                val safeError = DiagnosticSanitizer.mostSpecificMessage(error, secrets)
                logger.error("download_failed", safeError, error, secrets)
                safeReply(
                    event.userOpenid,
                    event.msgId,
                    settings.msgOnError,
                    mapOf("package" to settings.defaultPackage, "error" to safeError),
                )
                return
            }

            try {
                ImageContentInspector.inspect(bytes)
                validCandidates += ImportCandidate("qqbot-$index", bytes)
            } catch (_: ProtocolException) {
                unsupportedCount += 1
            }
        }

        if (validCandidates.isEmpty()) {
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgUnsupported,
                mapOf("package" to settings.defaultPackage),
            )
            return
        }

        val batchResult = try {
            repository.import(settings.defaultPackage, validCandidates)
        } catch (error: Exception) {
            val safeError = DiagnosticSanitizer.mostSpecificMessage(error, secrets)
            logger.error("import_failed", safeError, error, secrets)
            onActivityError(safeError)
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgOnError,
                mapOf("package" to settings.defaultPackage, "error" to safeError),
            )
            return
        }

        val added = batchResult.items.filter { it.status == ManagementStatus.SUCCESS && it.record != null }
        val duplicates = batchResult.items.filter { it.status == ManagementStatus.DUPLICATE && it.record != null }
        val failed = batchResult.items.filter { it.status == ManagementStatus.FAILED }

        if (added.isNotEmpty()) {
            onLocalRepositoryChanged()
            val filenames = added.mapNotNull { it.record?.name }
            val commitMsg = renderQqBotTemplate(
                settings.commitMessage,
                mapOf(
                    "package" to settings.defaultPackage,
                    "count" to added.size.toString(),
                    "filename" to filenames.joinToString(","),
                ),
            ).trim().ifEmpty { DEFAULT_BOT_COMMIT_MESSAGE }

            val commitResult = try {
                commitAndSchedulePush(commitMsg)
            } catch (error: Exception) {
                val safeError = DiagnosticSanitizer.mostSpecificMessage(error, secrets)
                logger.error("commit_failed", safeError, error, secrets)
                onActivityError(safeError)
                safeReply(
                    event.userOpenid,
                    event.msgId,
                    settings.msgOnError,
                    mapOf(
                        "package" to settings.defaultPackage,
                        "count" to added.size.toString(),
                        "filename" to filenames.joinToString(","),
                        "error" to safeError,
                    ),
                )
                return
            }

            logger.info(
                "local_added_and_committed",
                mapOf(
                    "package" to settings.defaultPackage,
                    "count" to added.size,
                    "committed" to commitResult.committed,
                    "commit" to (commitResult.headShortHash ?: ""),
                ),
            )
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgOnAdded,
                mapOf(
                    "package" to settings.defaultPackage,
                    "count" to added.size.toString(),
                    "duplicate_count" to duplicates.size.toString(),
                    "filename" to filenames.joinToString(","),
                    "commit" to commitResult.headShortHash.orEmpty(),
                ),
            )
        }

        if (duplicates.isNotEmpty()) {
            val dupNames = duplicates.mapNotNull { it.record?.name }
            logger.info("duplicate_skipped", mapOf("package" to settings.defaultPackage, "count" to duplicates.size))
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgOnDuplicate,
                mapOf(
                    "package" to settings.defaultPackage,
                    "count" to added.size.toString(),
                    "duplicate_count" to duplicates.size.toString(),
                    "filename" to dupNames.joinToString(","),
                ),
            )
        }

        if (failed.isNotEmpty()) {
            val safeError = DiagnosticSanitizer.sanitize(
                failed.firstNotNullOfOrNull { it.message } ?: "导入失败",
                secrets,
            ).orEmpty()
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgOnError,
                mapOf("package" to settings.defaultPackage, "error" to safeError),
            )
        }

        if (unsupportedCount > 0) {
            safeReply(
                event.userOpenid,
                event.msgId,
                settings.msgUnsupported,
                mapOf("package" to settings.defaultPackage),
            )
        }
    }

    private fun safeReply(openid: String, msgId: String, template: String, vars: Map<String, String>) {
        val text = renderQqBotTemplate(template, vars).trim()
        if (text.isEmpty()) return
        runCatching {
            transport.replyC2cMessage(openid, msgId, text)
        }.onFailure { error ->
            logger.error(
                "reply_failed",
                DiagnosticSanitizer.mostSpecificMessage(error, secrets),
                error,
                secrets,
            )
        }
    }

    private fun isDuplicateEvent(msgId: String): Boolean = synchronized(dedupLock) {
        if (!seenMsgIds.add(msgId)) return@synchronized true
        if (seenMsgIds.size > MAX_SEEN_MSG_IDS) {
            val iterator = seenMsgIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        false
    }

    companion object {
        private const val MAX_SEEN_MSG_IDS = 5000
    }
}
