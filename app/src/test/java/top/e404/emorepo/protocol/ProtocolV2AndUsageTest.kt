package top.e404.emorepo.protocol

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.config.AppSettings
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.validated
import top.e404.emorepo.git.ProtocolConflictResolver
import top.e404.emorepo.panel.filterSharedPanelItems
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.panel.SharedPanelPack
import top.e404.emorepo.panel.selectInputSuggestions
import top.e404.emorepo.protocol.index.EmoticonRecord
import top.e404.emorepo.protocol.index.IndexJsonlCodec
import top.e404.emorepo.protocol.search.EmoticonSearchMatcher
import top.e404.emorepo.protocol.search.SearchMatchTier
import top.e404.emorepo.protocol.usage.FrecencyScore
import top.e404.emorepo.protocol.usage.FrecencyScorer
import top.e404.emorepo.protocol.usage.UsageDeviceHistory
import top.e404.emorepo.protocol.usage.UsageEventRecord
import top.e404.emorepo.protocol.usage.UsageHistoryCodec
import top.e404.emorepo.protocol.usage.UsageKey
import top.e404.emorepo.protocol.usage.UsageMonthRecord
import top.e404.emorepo.protocol.version.ProtocolVersion
import top.e404.emorepo.protocol.version.UnsupportedProtocolVersionException
import top.e404.emorepo.protocol.version.VersionJsonCodec
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.ImportCandidate
import top.e404.emorepo.repository.PackDirectoryMismatchException
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.UsageHistoryRepository

class ProtocolV2AndUsageTest {

    @Test
    fun `version json encodes deterministically and rejects higher versions`() {
        val encoded = VersionJsonCodec.encode(ProtocolVersion(2))
        assertEquals("{\"version\":2}\n", encoded)
        assertEquals(2, VersionJsonCodec.decode(encoded).version)

        val unsupported = runCatching {
            VersionJsonCodec.requireSupported(4)
        }.exceptionOrNull()
        assertTrue(unsupported is UnsupportedProtocolVersionException)

        val unknownField = runCatching {
            VersionJsonCodec.decode("{\"version\":2,\"time\":123}\n")
        }.exceptionOrNull()
        assertTrue(unknownField is ProtocolException)
    }

    @Test
    fun `repository upgrades v1 to v3 deterministically and fails fast on unsupported version`() {
        val root = Files.createTempDirectory("emorepo-v2-upgrade").toFile()
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("demo")
            assertEquals(1, repo.readProtocolVersion())
            assertTrue(repo.upgradeProtocolIfNeeded())
            assertEquals(3, repo.readProtocolVersion())
            assertEquals("{\"version\":3}\n", File(root, ProtocolNames.VERSION_FILE_NAME).readText(StandardCharsets.UTF_8))
            assertFalse(repo.upgradeProtocolIfNeeded())

            File(root, ProtocolNames.VERSION_FILE_NAME).writeText("{\"version\":99}\n", StandardCharsets.UTF_8)
            val readError = runCatching { repo.listPacks() }.exceptionOrNull()
            assertTrue(readError is UnsupportedProtocolVersionException)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `v1 upgrade keeps overlapping pack names and seeds the most recent usage once`() {
        val root = Files.createTempDirectory("emorepo-v1-history").toFile()
        try {
            val now = 1_775_000_000_000L
            val repo = EmoticonRepository(root)
            repo.createPack("usage")
            repo.createPack("version.json")
            val item = repo.import("usage", listOf(ImportCandidate("cat.png", minimalPng(1)))).items.single().record!!
            val stale = RecentUsageRepository(root, "phone")
            stale.recordUse("usage", item.name, now - 2_000)
            stale.recordUse("deleted", "cat.png", now - 3_000)
            RecentUsageRepository(root, "tablet").recordUse("usage", item.name, now - 1_000)

            val usage = UsageHistoryRepository(root, "tablet") { now }
            val key = UsageKey("usage", item.name)
            assertEquals(now - 1_000, usage.computeScores().getValue(key).lastUsedTime)
            assertTrue(repo.upgradeProtocolIfNeeded())
            assertFalse(repo.upgradeProtocolIfNeeded())
            assertEquals(listOf("usage", "version.json"), repo.listPacks().map { it.name })
            assertEquals(listOf(UsageEventRecord("usage", item.name, now - 1_000)), usage.readCurrentDevice().events)
            assertEquals(setOf(key), usage.computeScores().keys)
            assertFalse(File(root, ProtocolNames.LEGACY_RECENT_DIRECTORY_NAME).exists())
            assertEquals(2, stale.readMerged().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `v2 upgrade keeps existing monthly statistics and seeds only missing items`() {
        val root = Files.createTempDirectory("emorepo-v2-history").toFile()
        try {
            val now = 1_775_000_000_000L
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            val existing = repo.import("cats", listOf(ImportCandidate("first.png", minimalPng(1)))).items.single().record!!
            val missing = repo.import("cats", listOf(ImportCandidate("second.png", minimalPng(2)))).items.single().record!!
            File(root, ProtocolNames.LEGACY_VERSION_FILE_NAME).writeText(VersionJsonCodec.encode(ProtocolVersion(2)))
            val history = UsageDeviceHistory(
                months = listOf(UsageMonthRecord("cats", existing.name, "2026-01", 7)),
            )
            val oldUsage = File(root, ProtocolNames.LEGACY_USAGE_DIRECTORY_NAME).apply { mkdir() }
            File(oldUsage, "index.jsonl").writeText(UsageHistoryCodec.encode(history))
            val recent = RecentUsageRepository(root, "index")
            recent.recordUse("cats", existing.name, now - 1_000)
            recent.recordUse("cats", missing.name, now - 2_000)

            assertEquals(2, repo.readProtocolVersion())
            assertEquals(listOf("cats"), repo.listPacks().map { it.name })
            assertTrue(repo.upgradeProtocolIfNeeded())
            assertEquals(3, repo.readProtocolVersion())
            val migrated = UsageHistoryRepository(root, "index") { now }.readCurrentDevice()
            assertEquals(history.months, migrated.months)
            assertEquals(listOf(UsageEventRecord("cats", missing.name, now - 2_000)), migrated.events)
            assertFalse(oldUsage.exists())
            assertFalse(File(root, ProtocolNames.LEGACY_VERSION_FILE_NAME).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `v1 upgrade preserves an unrelated version file`() {
        val root = Files.createTempDirectory("emorepo-custom-version-file").toFile()
        try {
            val unrelated = File(root, ProtocolNames.LEGACY_VERSION_FILE_NAME)
            unrelated.writeText("{\"build\":2026}\n")
            val repo = EmoticonRepository(root)
            repo.createPack("usage")
            assertEquals(1, repo.readProtocolVersion())
            assertTrue(repo.upgradeProtocolIfNeeded())
            assertEquals("{\"build\":2026}\n", unrelated.readText())
            assertEquals(listOf("usage"), repo.listPacks().map { it.name })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `upgrade recognizes v2 offline usage written before a version marker`() {
        val root = Files.createTempDirectory("emorepo-offline-v2-history").toFile()
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            val history = UsageDeviceHistory(events = listOf(UsageEventRecord("cats", "cat.png", 1000L)))
            File(root, "usage").mkdir()
            File(root, "usage/phone.jsonl").writeText(UsageHistoryCodec.encode(history))

            assertEquals(1, repo.readProtocolVersion())
            assertEquals(listOf("cats"), repo.listPacks().map { it.name })
            assertTrue(repo.upgradeProtocolIfNeeded())
            assertEquals(history, UsageHistoryRepository(root, "phone").readCurrentDevice())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `v3 repository reads and imports with empty legacy usage remnants`() {
        for (deviceFile in listOf(null, "phone.jsonl")) {
            val root = Files.createTempDirectory("emorepo-v3-empty-usage").toFile()
            try {
                val repo = EmoticonRepository(root)
                repo.createPack("cats")
                repo.upgradeProtocolIfNeeded()
                val first = repo.import("cats", listOf(ImportCandidate("first.png", minimalPng(1))))
                val legacy = File(root, "usage").apply { mkdir() }
                deviceFile?.let { File(legacy, it).writeText("") }

                assertEquals(first.items.single().record, repo.getPack("cats").records.single())
                val second = repo.import("cats", listOf(ImportCandidate("second.png", minimalPng(2))))
                assertEquals(1, second.succeeded)
                assertTrue(repo.upgradeProtocolIfNeeded())
                assertFalse(legacy.exists())
                assertFalse(repo.upgradeProtocolIfNeeded())
                assertEquals(2, repo.getPack("cats").records.size)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `ambiguous v3 usage directory fails import before writing and stays intact`() {
        val root = Files.createTempDirectory("emorepo-v3-ambiguous-usage").toFile()
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            repo.upgradeProtocolIfNeeded()
            val legacy = File(root, "usage").apply { mkdir() }
            File(legacy, "index.jsonl").writeText("")

            assertThrows(PackDirectoryMismatchException::class.java) { repo.checkImportTargetBeforeWrite("cats") }
            assertThrows(PackDirectoryMismatchException::class.java) {
                repo.import("cats", listOf(ImportCandidate("cat.png", minimalPng(1))))
            }
            assertEquals(listOf("index.jsonl"), File(root, "cats").list()?.toList())
            assertTrue(File(legacy, "index.jsonl").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `v3 migration leaves linked legacy usage paths untouched`() {
        val workspace = Files.createTempDirectory("emorepo-linked-usage").toFile()
        val root = File(workspace, "repo")
        val outside = File(workspace, "outside").apply { mkdir() }
        val outsideRecord = File(outside, "phone.jsonl").apply { writeText("") }
        val legacy = File(root, "usage")
        val linkedRecord = File(legacy, "phone.jsonl")
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            repo.upgradeProtocolIfNeeded()
            Files.createSymbolicLink(legacy.toPath(), outside.toPath())

            assertThrows(PackDirectoryMismatchException::class.java) { repo.upgradeProtocolIfNeeded() }
            assertTrue(Files.isSymbolicLink(legacy.toPath()))
            assertTrue(outsideRecord.isFile)
            Files.delete(legacy.toPath())

            assertTrue(legacy.mkdir())
            Files.createSymbolicLink(linkedRecord.toPath(), outsideRecord.toPath())

            assertThrows(PackDirectoryMismatchException::class.java) { repo.upgradeProtocolIfNeeded() }
            assertTrue(Files.isSymbolicLink(linkedRecord.toPath()))
            assertTrue(outsideRecord.isFile)
        } finally {
            if (Files.isSymbolicLink(legacy.toPath())) Files.delete(legacy.toPath())
            if (Files.isSymbolicLink(linkedRecord.toPath())) Files.delete(linkedRecord.toPath())
            workspace.deleteRecursively()
        }
    }

    @Test
    fun `import detects another unreadable pack before saving a picture`() {
        val root = Files.createTempDirectory("emorepo-import-precheck").toFile()
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            repo.createPack("dogs")
            File(root, "dogs/index.jsonl").writeText("{\"name\":\"bad.png\"}\n")

            assertThrows(ProtocolException::class.java) {
                repo.import("cats", listOf(ImportCandidate("cat.png", minimalPng(1))))
            }
            assertEquals(listOf("index.jsonl"), File(root, "cats").list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `index jsonl round-trips optional label and updateLabel preserves physical order`() {
        val first = EmoticonRecord("00000000000000000000000000000001.png", "00000000000000000000000000000001", "png", 100L, icon = true, label = "哈哈大笑")
        val second = EmoticonRecord("00000000000000000000000000000002.png", "00000000000000000000000000000002", "png", 200L)
        val encoded = IndexJsonlCodec.encode(listOf(first, second))
        assertTrue(encoded.contains("\"label\":\"哈哈大笑\""))
        assertFalse(encoded.lines()[1].contains("label"))
        assertEquals(listOf(first, second), IndexJsonlCodec.decode(encoded))

        val root = Files.createTempDirectory("emorepo-label").toFile()
        try {
            val repo = EmoticonRepository(root)
            repo.createPack("cats")
            val r1 = repo.import("cats", listOf(ImportCandidate("a.png", minimalPng(1)))).items.single().record!!
            val r2 = repo.import("cats", listOf(ImportCandidate("b.png", minimalPng(2)))).items.single().record!!
            val beforeOrder = repo.getPack("cats").records.map { it.md5 }
            assertEquals(listOf(r2.md5, r1.md5), beforeOrder)

            val updated = repo.updateLabel("cats", r1.md5, "  猫猫震惊  ")
            assertEquals(beforeOrder, updated.records.map { it.md5 })
            assertEquals("猫猫震惊", updated.records.first { it.md5 == r1.md5 }.label)
            assertEquals(3, repo.readProtocolVersion())

            val cleared = repo.updateLabel("cats", r1.md5, "   ")
            assertNull(cleared.records.first { it.md5 == r1.md5 }.label)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `usage history rolls up events older than 30 days into utc months and merges idempotently`() {
        val now = 1_775_000_000_000L // 2026-04-01 UTC approx
        val oldEvent1 = UsageEventRecord("pack", "a.png", now - 40L * 86_400_000L)
        val oldEvent2 = UsageEventRecord("pack", "a.png", now - 35L * 86_400_000L)
        val recentEvent = UsageEventRecord("pack", "a.png", now - 2L * 86_400_000L)

        val rolled = UsageHistoryCodec.rollup(
            UsageDeviceHistory(events = listOf(oldEvent1, oldEvent2, recentEvent)),
            now,
        )
        assertEquals(listOf(recentEvent), rolled.events)
        assertEquals(2L, rolled.months.sumOf { it.count })

        val encoded = UsageHistoryCodec.encode(rolled)
        assertEquals(rolled, UsageHistoryCodec.decode(encoded))

        val merged = UsageHistoryCodec.mergeConflict(
            UsageDeviceHistory(
                months = listOf(UsageMonthRecord("pack", "a.png", "2026-02", 5)),
                events = listOf(recentEvent),
            ),
            UsageDeviceHistory(
                months = listOf(UsageMonthRecord("pack", "a.png", "2026-02", 8)),
                events = listOf(recentEvent, UsageEventRecord("pack", "b.png", now - 1_000L)),
            ),
        )
        assertEquals(1, merged.months.size)
        assertEquals(8L, merged.months.single().count)
        assertEquals(2, merged.events.size)
    }

    @Test
    fun `frecency scorer dampens 5-minute bursts and preserves original order for ties`() {
        val now = 1_775_000_000_000L
        // 表情 A：5 分钟内连发 6 次（窗口封顶 1.5）
        val burstEvents = (0 until 6).map { i ->
            UsageEventRecord("pack", "a.png", now - 60_000L + i * 10_000L)
        }
        // 表情 B：分散在两天各发 1 次（总权重 > 1.5）
        val steadyEvents = listOf(
            UsageEventRecord("pack", "b.png", now - 86_400_000L),
            UsageEventRecord("pack", "b.png", now - 3_600_000L),
        )
        val scores = FrecencyScorer.scoreAll(
            listOf(UsageDeviceHistory(events = burstEvents + steadyEvents)),
            nowMillis = now,
        )
        val scoreA = scores[UsageKey("pack", "a.png")]!!.score
        val scoreB = scores[UsageKey("pack", "b.png")]!!.score
        assertTrue("分散两天使用($scoreB)应高于单次5分钟刷屏($scoreA)", scoreB > scoreA)

        val records = listOf(
            EmoticonRecord("z.png", "00000000000000000000000000000001", "png", 10L),
            EmoticonRecord("a.png", "00000000000000000000000000000002", "png", 20L),
            EmoticonRecord("y.png", "00000000000000000000000000000003", "png", 30L),
            EmoticonRecord("b.png", "00000000000000000000000000000004", "png", 40L),
        )
        val ranked = FrecencyScorer.rankPackRecords("pack", records, scores)
        assertEquals(listOf("b.png", "a.png", "z.png", "y.png"), ranked.map { it.name })
    }

    @Test
    fun `frecency pack ranking sorts by total pack score while keeping collapsed packs at bottom`() {
        data class FakePack(val name: String, val collapsed: Boolean, val files: List<String>)

        val scores = mapOf(
            UsageKey("normalLow", "1.png") to FrecencyScore(score = 1.0, lastUsedTime = 100L),
            UsageKey("normalHigh", "1.png") to FrecencyScore(score = 2.5, lastUsedTime = 100L),
            UsageKey("normalHigh", "2.png") to FrecencyScore(score = 2.0, lastUsedTime = 200L),
            UsageKey("collapsedTop", "1.png") to FrecencyScore(score = 99.0, lastUsedTime = 300L),
            UsageKey("collapsedMid", "1.png") to FrecencyScore(score = 10.0, lastUsedTime = 250L),
        )
        val packs = listOf(
            FakePack("normalZeroFirst", collapsed = false, files = listOf("a.png")),
            FakePack("collapsedMid", collapsed = true, files = listOf("1.png")),
            FakePack("normalLow", collapsed = false, files = listOf("1.png")),
            FakePack("collapsedZero", collapsed = true, files = listOf("x.png")),
            FakePack("normalHigh", collapsed = false, files = listOf("1.png", "2.png")),
            FakePack("normalZeroSecond", collapsed = false, files = listOf("b.png")),
            FakePack("collapsedTop", collapsed = true, files = listOf("1.png")),
        )

        val ranked = FrecencyScorer.rankPacks(
            packs = packs,
            nameOf = { it.name },
            collapsedOf = { it.collapsed },
            recordNamesOf = { it.files },
            scores = scores,
        )
        // 普通包按包总分降序（4.5 > 1.0 > 0），0 分严格保留物理行序；折叠包即便总分高达 99 仍保持置底并区内按总分降序。
        assertEquals(
            listOf(
                "normalHigh",
                "normalLow",
                "normalZeroFirst",
                "normalZeroSecond",
                "collapsedTop",
                "collapsedMid",
                "collapsedZero",
            ),
            ranked.map { it.name },
        )
    }

    @Test
    fun `usage history repository follows pack rename delete and device rename`() {
        val root = Files.createTempDirectory("emorepo-usage-repo").toFile()
        try {
            val now = 1_775_000_000_000L
            val usageA = UsageHistoryRepository(root, "dev-a") { now }
            usageA.recordUse("oldPack", "1.png", now - 1_000L)
            usageA.renamePackageAcrossDevices("oldPack", "newPack")
            assertEquals("newPack", usageA.readCurrentDevice().events.single().packageName)

            val renamed = usageA.renameDevice("dev-b")
            assertEquals(1, renamed.readCurrentDevice().events.size)
            assertFalse(File(root, "usage/dev-a.jsonl").exists())

            renamed.removePackageAcrossDevices("newPack")
            assertTrue(renamed.readCurrentDevice().isEmpty)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `conflict resolver merges version json label field and usage jsonl`() {
        val vMerged = ProtocolConflictResolver.resolve(
            path = "version.json",
            base = null,
            local = "{\"version\":2}\n".toByteArray(),
            remote = "{\"version\":2}\n".toByteArray(),
        )
        assertEquals("{\"version\":2}\n", String(vMerged.content!!, StandardCharsets.UTF_8))

        val baseRec = EmoticonRecord("00000000000000000000000000000001.png", "00000000000000000000000000000001", "png", 10L)
        val localRec = baseRec.copy(icon = true)
        val remoteRec = baseRec.copy(label = "打工人")
        val indexMerged = ProtocolConflictResolver.resolve(
            path = "pack/index.jsonl",
            base = IndexJsonlCodec.encode(listOf(baseRec)).toByteArray(),
            local = IndexJsonlCodec.encode(listOf(localRec)).toByteArray(),
            remote = IndexJsonlCodec.encode(listOf(remoteRec)).toByteArray(),
        )
        val decoded = IndexJsonlCodec.decode(String(indexMerged.content!!, StandardCharsets.UTF_8)).single()
        assertTrue(decoded.icon)
        assertEquals("打工人", decoded.label)

        val localUsage = UsageHistoryCodec.encode(
            UsageDeviceHistory(
                months = listOf(UsageMonthRecord("p", "a.png", "2026-01", 4)),
                events = listOf(UsageEventRecord("p", "a.png", 1000L)),
            ),
        )
        val remoteUsage = UsageHistoryCodec.encode(
            UsageDeviceHistory(
                months = listOf(UsageMonthRecord("p", "a.png", "2026-01", 7)),
                events = listOf(UsageEventRecord("p", "a.png", 2000L)),
            ),
        )
        val usageMerged = ProtocolConflictResolver.resolve(
            path = "${ProtocolNames.USAGE_DIRECTORY_NAME}/index.jsonl",
            base = null,
            local = localUsage.toByteArray(),
            remote = remoteUsage.toByteArray(),
        )
        val decodedUsage = UsageHistoryCodec.decode(String(usageMerged.content!!, StandardCharsets.UTF_8))
        assertEquals(7L, decodedUsage.months.single().count)
        assertEquals(2, decodedUsage.events.size)
    }

    @Test
    fun `search matcher supports chinese pinyin initials and respects panel vs suggestion scope`() {
        assertEquals(
            SearchMatchTier.LABEL_EXACT,
            EmoticonSearchMatcher.matchPanelItem("哈哈大笑", "默认包", "hhdx"),
        )
        assertEquals(
            SearchMatchTier.LABEL_PREFIX,
            EmoticonSearchMatcher.matchPanelItem("哈哈大笑", "默认包", "hh"),
        )
        assertEquals(
            SearchMatchTier.LABEL_CONTAINS,
            EmoticonSearchMatcher.matchPanelItem("猫猫哈哈", "默认包", "hh"),
        )
        assertEquals(
            SearchMatchTier.PACK_EXACT,
            EmoticonSearchMatcher.matchPanelItem(null, "日常猫猫", "rcmm"),
        )
        assertEquals(
            SearchMatchTier.PACK_PREFIX,
            EmoticonSearchMatcher.matchPanelItem(null, "日常猫猫", "rc"),
        )
        assertNull(EmoticonSearchMatcher.matchInputSuggestion(null, "rcmm"))
        assertNull(EmoticonSearchMatcher.matchInputSuggestion("哈哈", "这是一段超过十个字的正常聊天句子"))

        val itemExact = SharedPanelItem("1", "1.png", "image/png", false, "p", label = "哈哈")
        val itemPrefix = SharedPanelItem("2", "2.png", "image/png", false, "p", label = "哈哈大笑")
        val itemNoLabel = SharedPanelItem("3", "3.png", "image/png", false, "p", label = null)
        val suggested = selectInputSuggestions(listOf(listOf(itemPrefix, itemNoLabel, itemExact)), "hh")
        assertEquals(listOf("1", "2"), suggested.map { it.id })
    }

    @Test
    fun panelSearchPreservesPackageContentsAndOrder() {
        val pack = SharedPanelPack("pack", "日常", null, null, false, 3, writable = true, collapsed = true)
        val items = listOf(
            SharedPanelItem("1", "1.png", "image/png", false, "pack", "小猫"),
            SharedPanelItem("2", "2.png", "image/png", false, "pack"),
            SharedPanelItem("3", "3.png", "image/png", false, "pack", "猫"),
        )
        assertEquals(items, filterSharedPanelItems(pack, items, "rc"))
        assertEquals(listOf(items[0], items[2]), filterSharedPanelItems(pack, items, "mao"))
        assertEquals(emptyList<SharedPanelItem>(), filterSharedPanelItems(pack, items, "dog"))
        assertEquals(emptyList<SharedPanelItem>(), filterSharedPanelItems(pack.copy(writable = false), items, "mao"))
    }

    @Test
    fun `input suggestions accept long names only as complete matches`() {
        val name = "今天辛苦了早点回家好好休息"
        val exact = SharedPanelItem("1", "1.png", "image/png", false, "p", label = name)
        val longer = SharedPanelItem("2", "2.png", "image/png", false, "p", label = "$name 吧")

        assertEquals(listOf(exact), selectInputSuggestions(listOf(listOf(longer, exact)), " $name "))
        assertNull(EmoticonSearchMatcher.matchInputSuggestion(name, name.dropLast(1)))
        assertEquals(
            SearchMatchTier.LABEL_EXACT,
            EmoticonSearchMatcher.matchInputSuggestion("a".repeat(ProtocolNames.MAX_LABEL_LENGTH), "A".repeat(ProtocolNames.MAX_LABEL_LENGTH)),
        )
        val tooLong = "a".repeat(ProtocolNames.MAX_LABEL_LENGTH + 1)
        assertNull(EmoticonSearchMatcher.matchInputSuggestion(tooLong, tooLong))
    }

    @Test
    fun `app settings enforces sortByFrequency prerequisite on recordUsageHistory`() {
        val base = AppSettings(
            setupComplete = true,
            remoteUrl = "https://example.com/repo.git",
            authorName = "Tester",
            authorEmail = "tester@example.com",
            deviceId = "android-01020304",
            recordUsageHistory = false,
            sortByFrequency = true,
            qqIntegrationMode = QqIntegrationMode.LSPOSED,
            qqInputSuggestionEnabled = true,
        ).validated()
        assertFalse(base.sortByFrequency)
        assertFalse(base.effectiveSortByFrequency)
        assertTrue(base.isQqInputSuggestionEnabledFor(QqIntegrationMode.LSPOSED))
        assertFalse(base.isQqInputSuggestionEnabledFor(QqIntegrationMode.ACCESSIBILITY))

        val enabled = base.copy(recordUsageHistory = true, sortByFrequency = true).validated()
        assertTrue(enabled.effectiveSortByFrequency)
        assertNotNull(enabled)
    }

    @Test
    fun `named emoticon message previews require LSPosed and an enabled switch`() {
        val default = AppSettings(
            setupComplete = true,
            remoteUrl = "https://example.com/repo.git",
            authorName = "Tester",
            authorEmail = "tester@example.com",
            deviceId = "android-01020304",
        )
        assertFalse(default.effectiveQqNamedEmoticonPreviewEnabled)

        val enabled = default.copy(qqNamedEmoticonPreviewEnabled = true)
        assertTrue(enabled.effectiveQqNamedEmoticonPreviewEnabled)
        for (mode in listOf(QqIntegrationMode.ACCESSIBILITY, QqIntegrationMode.DISABLED)) {
            val otherMode = enabled.copy(qqIntegrationMode = mode)
            assertFalse(otherMode.effectiveQqNamedEmoticonPreviewEnabled)
            assertTrue(otherMode.qqNamedEmoticonPreviewEnabled)
        }
    }

    private fun minimalPng(seed: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            fun writeInt(v: Int) {
                out.write((v ushr 24) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
            writeInt(data.size)
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            out.write(typeBytes)
            out.write(data)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value.toInt()
            writeInt(crc)
        }
        val ihdr = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0)
        chunk("IHDR", ihdr)
        val raw = byteArrayOf(0, seed.toByte(), (seed * 7).toByte(), (seed * 13).toByte())
        val compressed = ByteArrayOutputStream().also { baos ->
            java.util.zip.DeflaterOutputStream(baos).use { it.write(raw) }
        }.toByteArray()
        chunk("IDAT", compressed)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }
}
