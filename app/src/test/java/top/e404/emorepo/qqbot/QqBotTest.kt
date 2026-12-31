package top.e404.emorepo.qqbot

import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import top.e404.emorepo.config.AppSettings
import top.e404.emorepo.git.JGitRepositoryService
import top.e404.emorepo.repository.EmoticonRepository

class QqBotTest {
    @Test
    fun `validateForActivation rejects missing config or nonexistent pack`() {
        val base = QqBotSettings(
            enabled = true,
            appId = "10001",
            defaultPackage = "收件箱",
        )
        assertThrowsIllegalArgument {
            base.copy(appId = "").validateForActivation(hasSecret = true, setupComplete = true, existingPackNames = setOf("收件箱"))
        }
        assertThrowsIllegalArgument {
            base.validateForActivation(hasSecret = false, setupComplete = true, existingPackNames = setOf("收件箱"))
        }
        assertThrowsIllegalArgument {
            base.validateForActivation(hasSecret = true, setupComplete = false, existingPackNames = setOf("收件箱"))
        }
        assertThrowsIllegalArgument {
            base.validateForActivation(hasSecret = true, setupComplete = true, existingPackNames = setOf("其他包"))
        }
        val validated = base.validateForActivation(
            hasSecret = true,
            setupComplete = true,
            existingPackNames = setOf("收件箱"),
        )
        assertEquals(QqBotKeepAliveMode.ACCESSIBILITY_SERVICE, validated.keepAliveMode)
        assertFalse(validated.autoStartOnBoot)
        assertEquals("更新表情", validated.commitMessage)
        assertEquals("已添加到<package>表情包中", validated.msgOnAdded)
    }

    @Test
    fun `resolveMigratedAddedMessage upgrades legacy default and custom push templates`() {
        // 旧版默认组合（added="" + pushed="已添加到<package>表情包中"）直接更新为新默认
        assertEquals(
            "已添加到<package>表情包中",
            resolveMigratedAddedMessage(
                hasLegacyPushedKey = true,
                storedAdded = "",
                storedLegacyPushed = "已添加到<package>表情包中",
            ),
        )
        // 旧版用户自定义了 pushed 文案时无缝搬运到 added
        assertEquals(
            "收到：<package>",
            resolveMigratedAddedMessage(
                hasLegacyPushedKey = true,
                storedAdded = "",
                storedLegacyPushed = "收到：<package>",
            ),
        )
        // 旧版已配置自定义 added 文案时保持优先
        assertEquals(
            "立刻收到",
            resolveMigratedAddedMessage(
                hasLegacyPushedKey = true,
                storedAdded = "立刻收到",
                storedLegacyPushed = "推送完成",
            ),
        )
        // 旧版显式清空两个模板时保留留空
        assertEquals(
            "",
            resolveMigratedAddedMessage(
                hasLegacyPushedKey = true,
                storedAdded = "",
                storedLegacyPushed = "",
            ),
        )
    }

    @Test
    fun `renderQqBotTemplate preserves empty template and substitutes placeholders`() {
        assertEquals("", renderQqBotTemplate("", mapOf("package" to "收件箱")))
        assertEquals(
            "已添加到收件箱表情包中（2张，abc1234）",
            renderQqBotTemplate(
                "已添加到<package>表情包中（<count>张，<commit>）",
                mapOf("package" to "收件箱", "count" to "2", "commit" to "abc1234"),
            ),
        )
    }

    @Test
    fun `pairing session generates rotating in-memory codes until paired and accepts fullwidth hyphen`() {
        var persisted: String? = null
        val session1 = QqBotPairingSession(
            allowedOpenids = emptyList(),
            savedPairedOpenid = null,
            persistPairedOpenid = { persisted = it },
        )
        val session2 = QqBotPairingSession(
            allowedOpenids = emptyList(),
            savedPairedOpenid = null,
            persistPairedOpenid = { persisted = it },
        )
        val code1 = session1.pendingPairingCode()
        val code2 = session2.pendingPairingCode()
        assertNotNull(code1)
        assertNotNull(code2)
        assertNotEquals(code1, code2)
        assertFalse(session2.tryPair("OPENID_A", "WRONG-0000"))
        assertNull(persisted)

        val fullwidthLower = "  ${code2!!.lowercase().replace('-', '－')}  "
        assertTrue(session2.tryPair("OPENID_A", fullwidthLower))
        assertEquals("OPENID_A", persisted)
        assertNull(session2.pendingPairingCode())
        assertTrue(session2.isAuthorized("OPENID_A"))
        assertFalse(session2.isAuthorized("OPENID_B"))

        val restarted = QqBotPairingSession(
            allowedOpenids = emptyList(),
            savedPairedOpenid = persisted,
            persistPairedOpenid = { fail("should not re-persist") },
        )
        assertNull(restarted.pendingPairingCode())
        assertTrue(restarted.isAuthorized("OPENID_A"))
    }

    @Test
    fun `parseC2cEvent extracts openid content and attachments`() {
        val json = JsonParser.parseString(
            """
            {
              "id": "msg-1",
              "content": "hello",
              "author": { "user_openid": "OPENID_1" },
              "attachments": [{ "url": "//img.example/a.png", "content_type": "image/png" }]
            }
            """.trimIndent(),
        ).asJsonObject
        val event = QqBotGatewayClient.parseC2cEvent(json)
        assertNotNull(event)
        assertEquals("msg-1", event!!.msgId)
        assertEquals("OPENID_1", event.userOpenid)
        assertEquals(1, event.attachments.size)
        assertEquals(
            "https://img.example/a.png",
            OkHttpQqBotApiClient.normalizeAttachmentUrl(event.attachments.first().url),
        )
    }

    @Test
    fun `processor commits immediately replies immediately and queues unified debounced push`() = runBlocking {
        val rootTmp = Files.createTempDirectory("emorepo-qqbot-test-").toFile()
        try {
            val bareDir = File(rootTmp, "remote.git")
            Git.init().setBare(true).setDirectory(bareDir).call().close()

            val localDir = File(rootTmp, "local")
            val gitService = JGitRepositoryService(remoteValidator = {})
            val seedDir = File(rootTmp, "seed")
            Git.cloneRepository().setURI(bareDir.toURI().toString()).setDirectory(seedDir).call().use { git ->
                val seedRepo = EmoticonRepository(seedDir)
                seedRepo.createPack("收件箱")
                git.add().addFilepattern(".").call()
                git.commit().setAuthor("Seed", "seed@example.com").setMessage("init").call()
                git.push().call()
            }
            gitService.cloneRepository(bareDir.toURI().toString(), null, localDir)

            val repo = EmoticonRepository(localDir)
            val appSettings = AppSettings(
                setupComplete = true,
                remoteUrl = bareDir.toURI().toString(),
                authorName = "BotTester",
                authorEmail = "bot@example.com",
                deviceId = "android-12345678",
            )
            val botSettings = QqBotSettings(
                enabled = true,
                appId = "12345",
                defaultPackage = "收件箱",
                commitMessage = "更新表情",
                msgOnAdded = "已添加到<package>表情包中（<count>张，<commit>）",
                msgOnDuplicate = "重复：<package>",
                msgUnsupported = "不支持",
            )
            var savedOpenid: String? = null
            val pairing = QqBotPairingSession(
                allowedOpenids = emptyList(),
                savedPairedOpenid = null,
                persistPairedOpenid = { savedOpenid = it },
                codeGenerator = { "TEST-2026" },
            )

            val replies = mutableListOf<Triple<String, String, String>>()
            val samplePng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x01, 0x02, 0x03,
            )
            val downloads = mapOf(
                "https://img.test/ok.png" to samplePng,
                "https://img.test/bad.bin" to "not-an-image".toByteArray(),
            )
            val transport = object : QqBotTransport {
                override fun replyC2cMessage(openid: String, msgId: String, content: String) {
                    replies += Triple(openid, msgId, content)
                }

                override fun downloadAttachment(rawUrl: String): ByteArray =
                    downloads[rawUrl] ?: error("missing url: $rawUrl")
            }

            var localChanges = 0
            var scheduledPushCount = 0
            val processor = QqBotProcessor(
                settings = botSettings,
                pairing = pairing,
                repository = repo,
                transport = transport,
                secrets = listOf("secret"),
                commitAndSchedulePush = { commitMsg ->
                    val committed = gitService.commitLocalChanges(
                        localDir,
                        appSettings.copy(commitMessage = commitMsg),
                    )
                    if (committed.committed) scheduledPushCount += 1
                    committed
                },
                onLocalRepositoryChanged = { localChanges += 1 },
                logger = object : QqBotLogger {
                    override fun info(event: String, fields: Map<String, Any?>) = Unit
                    override fun error(event: String, message: String, error: Throwable?, secrets: List<String>) = Unit
                },
            )

            // 1. 未配对时普通消息静默忽略
            processor.handleMessage(QqC2cMessageEvent("m0", "USER_1", "hello", emptyList()))
            assertTrue(replies.isEmpty())

            // 2. 一次性配对码绑定成功
            processor.handleMessage(QqC2cMessageEvent("m1", "USER_1", "TEST-2026", emptyList()))
            assertEquals("USER_1", savedOpenid)
            assertEquals(1, replies.size)

            // 3. 陌生人消息静默忽略
            processor.handleMessage(QqC2cMessageEvent("m2", "STRANGER", "hi", emptyList()))
            assertEquals(1, replies.size)

            // 4. 授权用户发纯文本与非图片附件均回复不支持
            processor.handleMessage(QqC2cMessageEvent("m3", "USER_1", "纯文本", emptyList()))
            processor.handleMessage(
                QqC2cMessageEvent("m4", "USER_1", "", listOf(QqC2cAttachment("https://img.test/bad.bin"))),
            )
            assertEquals("不支持", replies[1].third)
            assertEquals("不支持", replies[2].third)

            // 5. 发送有效图片 -> 立刻本地 commit、立刻回复默认文案并登记防抖推送
            processor.handleMessage(
                QqC2cMessageEvent("m5", "USER_1", "", listOf(QqC2cAttachment("https://img.test/ok.png"))),
            )
            // 同 msgId 重投幂等去重
            processor.handleMessage(
                QqC2cMessageEvent("m5", "USER_1", "", listOf(QqC2cAttachment("https://img.test/ok.png"))),
            )
            assertEquals(4, replies.size)
            assertEquals(1, scheduledPushCount)
            assertTrue(localChanges >= 1)
            assertTrue(replies[3].third.startsWith("已添加到收件箱表情包中（1张，"))

            // 本地工作区已干净且最新 commit message 为“更新表情”
            Git.open(localDir).use { git ->
                assertTrue(git.status().call().isClean)
                val latest = git.log().setMaxCount(1).call().first()
                assertEquals("更新表情", latest.shortMessage)
            }

            // 后台统一同步把本地提交推至远端，不额外产生二次回复
            val syncResult = gitService.sync(localDir, appSettings, token = null)
            assertTrue(syncResult.pushed)
            assertEquals(4, replies.size)

            // 6. 重复发送同一张图回复重复提示，且不触发新提交和推送
            processor.handleMessage(
                QqC2cMessageEvent("m6", "USER_1", "", listOf(QqC2cAttachment("https://img.test/ok.png"))),
            )
            assertEquals(5, replies.size)
            assertEquals("重复：收件箱", replies[4].third)
            assertEquals(1, scheduledPushCount)
        } finally {
            rootTmp.deleteRecursively()
        }
    }

    @Test
    fun `processor reports error when immediate local commit fails`() = runBlocking {
        val rootTmp = Files.createTempDirectory("emorepo-qqbot-commit-fail-").toFile()
        try {
            val repo = EmoticonRepository(rootTmp)
            repo.createPack("收件箱")
            val pairing = QqBotPairingSession(
                allowedOpenids = listOf("USER_1"),
                savedPairedOpenid = null,
                persistPairedOpenid = {},
            )
            val replies = mutableListOf<String>()
            val samplePng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x05, 0x06,
            )
            val transport = object : QqBotTransport {
                override fun replyC2cMessage(openid: String, msgId: String, content: String) {
                    replies += content
                }

                override fun downloadAttachment(rawUrl: String): ByteArray = samplePng
            }
            var activityError: String? = null
            val processor = QqBotProcessor(
                settings = QqBotSettings(
                    enabled = true,
                    appId = "1",
                    defaultPackage = "收件箱",
                ),
                pairing = pairing,
                repository = repo,
                transport = transport,
                secrets = emptyList(),
                commitAndSchedulePush = { throw IllegalStateException("缺少 Git 作者名或邮箱") },
                onActivityError = { activityError = it },
                logger = object : QqBotLogger {
                    override fun info(event: String, fields: Map<String, Any?>) = Unit
                    override fun error(event: String, message: String, error: Throwable?, secrets: List<String>) = Unit
                },
            )
            processor.handleMessage(
                QqC2cMessageEvent("m1", "USER_1", "", listOf(QqC2cAttachment("https://img.test/a.png"))),
            )
            assertNotNull(activityError)
            assertTrue(activityError!!.contains("缺少 Git 作者名或邮箱"))
            assertEquals(1, replies.size)
            assertTrue(replies[0].contains("缺少 Git 作者名或邮箱"))
        } finally {
            rootTmp.deleteRecursively()
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
