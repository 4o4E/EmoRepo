package top.e404.emorepo.repository

import java.net.SocketTimeoutException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.git.GitSyncStage
import top.e404.emorepo.git.importCommitWarning
import top.e404.emorepo.git.syncFailureMessage

class ImportFeedbackTest {
    @Test
    fun `import distinguishes an unsaved item from a saved item awaiting commit`() {
        val error = PackDirectoryMismatchException(listOf("usage"), emptyList())
        val failed = ManagementItemResult(
            "test.png", ManagementStatus.FAILED, message = error.message, importError = error,
        )
        val beforeSave = ImportFeedback.from(ManagementBatchResult(listOf(failed))).message()
        assertTrue(beforeSave.startsWith("未添加表情"))
        assertFalse(beforeSave.contains("index.jsonl"))

        val saved = ManagementItemResult("saved.png", ManagementStatus.SUCCESS)
        val afterSave = ImportFeedback.from(
            ManagementBatchResult(listOf(saved, failed)),
            importCommitWarning(error),
        ).message()
        assertTrue(afterSave.startsWith("已添加 1 张到本机"))
        assertTrue(afterSave.contains("本地提交未完成，稍后会重试"))
        assertFalse(afterSave.contains("index.jsonl"))
    }

    @Test
    fun `partial import reports a saved sticker and an inaccessible picture separately`() {
        val saved = ManagementItemResult("saved.png", ManagementStatus.SUCCESS)
        val denied = ManagementItemResult(
            "denied.png", ManagementStatus.FAILED, importError = SecurityException("private content URI"),
        )
        val message = ImportFeedback.from(ManagementBatchResult(listOf(saved, denied))).message()
        assertTrue(message.startsWith("已添加 1 张到本机"))
        assertTrue(message.contains("1 张未添加"))
        assertTrue(message.contains("无法访问所选图片，请重新选择"))
        assertFalse(message.contains("private content URI"))
    }

    @Test
    fun `remote timeout explains what happened to the local stickers`() {
        val message = syncFailureMessage(GitSyncStage.PUSH, SocketTimeoutException("internal URL"))
        assertTrue(message.contains("本机已有的表情仍保留"))
        assertTrue(message.contains("请检查网络连接后重试"))
        assertFalse(message.contains("internal URL"))
    }
}
