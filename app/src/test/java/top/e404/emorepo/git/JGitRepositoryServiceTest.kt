package top.e404.emorepo.git

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Random
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.e404.emorepo.config.AppSettings
import top.e404.emorepo.protocol.index.EmoticonRecord
import top.e404.emorepo.protocol.index.IndexJsonlCodec
import top.e404.emorepo.protocol.pack.PackIndexRecord
import top.e404.emorepo.protocol.pack.RootIndexJsonlCodec
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.PackDirectoryMismatchException
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.RepositoryLocks

class JGitRepositoryServiceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `sync commits local change rebases and pushes`() {
        val remote = createRemoteWithInitialCommit()
        val local = File(temporaryFolder.root, "local")
        Git.cloneRepository().setURI(remote.toURI().toString()).setDirectory(local).call().close()
        File(local, "local-change.txt").writeText("local")

        val result = JGitRepositoryService().sync(local, settings(), token = null)

        assertTrue(result.committed)
        val verification = File(temporaryFolder.root, "verification")
        Git.cloneRepository().setURI(remote.toURI().toString()).setDirectory(verification).call().close()
        assertEquals("local", File(verification, "local-change.txt").readText())
        assertEquals("{\"version\":3}\n", File(verification, "__emorepo_version.json").readText())
    }

    @Test
    fun `sync pushes a v2 to v3 migration once`() {
        val detail = "{\"type\":\"event\",\"package\":\"cats\",\"name\":\"cat.png\",\"time\":1000}\n"
        val recent = "package,name,time\ncats,cat.png,1000\n"
        val remote = createRemoteWithInitialCommit { root ->
            createEmptyPack(root, "cats")
            File(root, "version.json").writeText("{\"version\":2}\n")
            File(root, "usage").mkdir()
            File(root, "recent").mkdir()
            File(root, "usage/phone.jsonl").writeText(detail)
            File(root, "recent/phone.csv").writeText(recent)
        }
        val local = clone(remote, "protocol-migration")
        val service = JGitRepositoryService()
        assertTrue(service.sync(local, settings(), token = null).pushed)
        assertFalse(service.sync(local, settings(), token = null).committed)

        val verified = clone(remote, "protocol-migration-verification")
        assertEquals("{\"version\":3}\n", File(verified, "__emorepo_version.json").readText())
        assertEquals(detail, File(verified, "__emorepo_usage/phone.jsonl").readText())
        assertEquals(recent, File(verified, "__emorepo_recent/phone.csv").readText())
        assertFalse(File(verified, "version.json").exists())
        assertFalse(File(verified, "usage").exists())
        assertFalse(File(verified, "recent").exists())
    }

    @Test
    fun `sync migrates empty trial version history pulled into a v3 repository`() {
        val remote = createRemoteWithInitialCommit { root ->
            createEmptyPack(root, "cats")
            File(root, "index.jsonl").writeText(RootIndexJsonlCodec.encode(listOf(PackIndexRecord("cats"))))
            File(root, "__emorepo_version.json").writeText("{\"version\":3}\n")
        }
        val local = clone(remote, "v3-local")
        val olderClient = clone(remote, "old-client")
        File(olderClient, "usage").mkdir()
        File(olderClient, "usage/phone.jsonl").writeText("")
        Git.open(olderClient).use { git ->
            git.add().addFilepattern("usage").call()
            val identity = PersonIdent("Older client", "old@example.com")
            git.commit().setMessage("Empty trial-version record").setAuthor(identity).setCommitter(identity).call()
            git.push().call()
        }

        val service = JGitRepositoryService()
        assertTrue(service.sync(local, settings(), token = null).pushed)
        assertEquals("cats", EmoticonRepository(local).listPacks().single().name)
        val verified = clone(remote, "v3-verified")
        assertTrue(File(verified, "__emorepo_usage/phone.jsonl").isFile)
        assertFalse(File(verified, "usage").exists())
        assertFalse(service.sync(local, settings(), token = null).committed)
    }

    @Test
    fun `sync reports a persistent directory mismatch before staging`() {
        val remote = createRemoteWithInitialCommit { root ->
            createEmptyPack(root, "cats")
            File(root, "index.jsonl").writeText(RootIndexJsonlCodec.encode(listOf(PackIndexRecord("cats"))))
        }
        val local = clone(remote, "invalid-local")
        createEmptyPack(local, "unlisted")
        val stages = mutableListOf<GitSyncStage>()
        val error = assertThrows(PackDirectoryMismatchException::class.java) {
            JGitRepositoryService().sync(local, settings(), token = null) { stages += it.stage }
        }
        assertTrue(stages.isNotEmpty())
        assertTrue(stages.all { it == GitSyncStage.PRECHECK })
        val message = syncFailureMessage(GitSyncStage.PRECHECK, error)
        assertTrue(message.contains("表情包列表与仓库里的文件夹对不上"))
        assertFalse(message.contains("index.jsonl"))
    }

    @Test
    fun `network fetch releases content lock and captures concurrent local change`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "fetch-concurrent-local")
        val lockProbe = Executors.newSingleThreadExecutor()
        var wroteDuringFetch = false

        try {
            val result = JGitRepositoryService().sync(local, settings(), token = null) { event ->
                if (event.stage == GitSyncStage.FETCH && event.outcome == GitSyncStageOutcome.STARTED) {
                    val readable = lockProbe.submit(Callable {
                        val lock = RepositoryLocks.forMutation(local)
                        if (!lock.tryLock(1, TimeUnit.SECONDS)) return@Callable false
                        try {
                            File(local, "during-fetch.txt").writeText("available")
                            true
                        } finally {
                            lock.unlock()
                        }
                    }).get(2, TimeUnit.SECONDS)
                    assertTrue("fetch 不应占用仓库写入锁", readable)
                    wroteDuringFetch = true
                }
            }

            assertTrue(wroteDuringFetch)
            assertTrue(result.committed)
            val verification = clone(remote, "fetch-concurrent-verification")
            assertEquals("available", File(verification, "during-fetch.txt").readText())
        } finally {
            lockProbe.shutdownNow()
        }
    }

    @Test
    fun `commitLocalChanges does not block on fetch or push and push locks target commit SHA`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "commit-concurrent-local")
        val service = JGitRepositoryService()
        val worker = Executors.newSingleThreadExecutor()
        var committedDuringFetch = false
        var committedDuringPush = false

        try {
            File(local, "first.txt").writeText("first")
            val firstCommit = service.commitLocalChanges(local, settings())
            assertTrue(firstCommit.committed)
            assertFalse(service.commitLocalChanges(local, settings()).committed)

            val firstSync = service.sync(local, settings(), token = null) { event ->
                if (event.stage == GitSyncStage.FETCH && event.outcome == GitSyncStageOutcome.STARTED) {
                    val result = worker.submit(Callable {
                        File(local, "during-fetch.txt").writeText("during-fetch")
                        service.commitLocalChanges(local, settings())
                    }).get(3, TimeUnit.SECONDS)
                    assertTrue("fetch 期间应允许立刻本地 commit", result.committed)
                    committedDuringFetch = true
                }
                if (event.stage == GitSyncStage.PUSH && event.outcome == GitSyncStageOutcome.STARTED) {
                    val result = worker.submit(Callable {
                        File(local, "during-push.txt").writeText("during-push")
                        service.commitLocalChanges(local, settings())
                    }).get(3, TimeUnit.SECONDS)
                    assertTrue("push 期间应允许立刻本地 commit", result.committed)
                    committedDuringPush = true
                }
            }

            assertTrue(committedDuringFetch)
            assertTrue(committedDuringPush)
            assertTrue(firstSync.pushed)
            assertTrue("push 期间产生新提交时应标记 hasMoreLocalCommits", firstSync.hasMoreLocalCommits)

            // 第一轮只推锁定 SHA：远端此时应包含 first 与 during-fetch，不含 during-push
            val midVerification = clone(remote, "commit-concurrent-mid")
            assertEquals("first", File(midVerification, "first.txt").readText())
            assertEquals("during-fetch", File(midVerification, "during-fetch.txt").readText())
            assertFalse(File(midVerification, "during-push.txt").exists())

            // 续推一轮后，during-push 也安全推送到远端且不再残留未推提交
            val secondSync = service.sync(local, settings(), token = null)
            assertTrue(secondSync.pushed)
            assertFalse(secondSync.hasMoreLocalCommits)
            val finalVerification = clone(remote, "commit-concurrent-final")
            assertEquals("during-push", File(finalVerification, "during-push.txt").readText())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `local commit stages changed files once and keeps previously staged entries`() {
        val remote = createRemoteWithInitialCommit { root ->
            File(root, ".gitignore").writeText("*.tmp\n")
            createEmptyPack(root, "source")
            createEmptyPack(root, "target")
            File(root, "source/moved.png").writeText("move")
            File(root, "target/deleted.png").writeText("delete")
            File(root, "target/edited.png").writeText("before")
            File(root, "target/unchanged.png").writeText("unchanged")
        }
        val local = clone(remote, "limited-stage-local")
        assertTrue(File(local, "source/moved.png").renameTo(File(local, "target/moved.png")))
        assertTrue(File(local, "target/deleted.png").delete())
        File(local, "target/edited.png").writeText("after")
        File(local, "target/added.png").writeText("added")
        File(local, "cache.tmp").writeText("ignored")
        File(local, "already-staged.txt").writeText("staged")
        val service = JGitRepositoryService()

        Git.open(local).use { git ->
            git.add().addFilepattern("already-staged.txt").call()
            val events = mutableListOf<GitSyncStageEvent>()
            assertTrue(service.commitLocalChanges(local, settings()) { events += it }.committed)

            val staging = events.filter { it.stage == GitSyncStage.STAGE }
            assertEquals(listOf(GitSyncStageOutcome.STARTED, GitSyncStageOutcome.SUCCEEDED), staging.map { it.outcome })
            assertEquals("5", staging.last().fields["pathCount"])
            assertTrue(git.status().call().isClean)
            val cache = git.repository.readDirCache()
            val committedPaths = (0 until cache.entryCount).map { cache.getEntry(it).pathString }.toSet()
            assertEquals(
                setOf(
                    ".gitignore", "source/index.jsonl", "target/index.jsonl", "target/moved.png",
                    "target/edited.png", "target/added.png", "target/unchanged.png", "already-staged.txt",
                ),
                committedPaths,
            )
            assertEquals(
                "after",
                git.repository.open(cache.getEntry("target/edited.png").objectId).bytes.toString(Charsets.UTF_8),
            )
            assertTrue(File(local, "cache.tmp").isFile)

            File(local, "staged-only.txt").writeText("another staged file")
            git.add().addFilepattern("staged-only.txt").call()
            events.clear()
            assertTrue(service.commitLocalChanges(local, settings()) { events += it }.committed)
            assertEquals(GitSyncStageOutcome.SKIPPED, events.single { it.stage == GitSyncStage.STAGE }.outcome)
            assertTrue(git.status().call().isClean)
        }
    }

    @Test
    fun `commitLocalChanges fails fast when author identity is missing`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "missing-author-local")
        File(local, "local-change.txt").writeText("local")

        val result = runCatching {
            JGitRepositoryService().commitLocalChanges(
                local,
                settings().copy(authorName = "", authorEmail = ""),
            )
        }
        assertTrue(result.isFailure)
    }

    @Test
    fun `commitLocalChanges aborts leftover interrupted rebase before committing`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "interrupted-rebase-local")
        val other = clone(remote, "interrupted-rebase-other")

        File(local, "initial.txt").writeText("local-conflict")
        Git.open(local).use { git ->
            git.add().addFilepattern(".").call()
            val identity = PersonIdent("Test", "test@example.com")
            git.commit().setMessage("local conflict").setAuthor(identity).setCommitter(identity).call()
        }
        File(other, "initial.txt").writeText("remote-conflict")
        commitAndPush(other, "remote conflict")

        // 模拟上次后台 rebase 冲突停在半途被强杀
        Git.open(local).use { git ->
            git.fetch().call()
            val rebaseResult = git.rebase().setUpstream("refs/remotes/origin/master").call()
            assertEquals(org.eclipse.jgit.api.RebaseResult.Status.STOPPED, rebaseResult.status)
            assertTrue(git.repository.repositoryState.isRebasing)
        }

        File(local, "new-after-crash.txt").writeText("ok")
        val commitResult = JGitRepositoryService().commitLocalChanges(local, settings())

        assertTrue(commitResult.committed)
        Git.open(local).use { git ->
            assertFalse(git.repository.repositoryState.isRebasing)
            assertTrue(git.status().call().isClean)
        }
    }

    @Test
    fun `local git stage does not block emoticon or recent reads`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "stage-non-blocking-read")
        val emoticons = EmoticonRepository(local)
        emoticons.createPack("cats")
        val recent = RecentUsageRepository(local, "phone")
        recent.recordUse("cats", "cat.png", 10)
        val readExecutor = Executors.newSingleThreadExecutor()
        var checkedDuringStage = false

        try {
            JGitRepositoryService().sync(local, settings(), token = null) { event ->
                if (event.stage == GitSyncStage.STAGE && event.outcome == GitSyncStageOutcome.STARTED) {
                    val readResult = readExecutor.submit(Callable {
                        emoticons.listPacks().map { it.name } to recent.readMerged()
                    }).get(1, TimeUnit.SECONDS)
                    assertEquals(listOf("cats"), readResult.first)
                    assertEquals(1, readResult.second.size)
                    checkedDuringStage = true
                }
            }
            assertTrue(checkedDuringStage)
        } finally {
            readExecutor.shutdownNow()
        }
    }

    @Test
    fun `sync resolves index conflict with local order and newest time`() {
        val initial = listOf(record("a", 10), record("b", 10))
        val remote = createRemoteWithInitialCommit { root ->
            File(root, "pack").mkdirs()
            File(root, "pack/index.jsonl").writeText(IndexJsonlCodec.encode(initial))
        }
        val local = clone(remote, "conflict-local")
        val other = clone(remote, "conflict-other")
        File(local, "pack/index.jsonl").writeText(
            IndexJsonlCodec.encode(listOf(record("b", 10), record("a", 10))),
        )
        File(other, "pack/index.jsonl").writeText(
            IndexJsonlCodec.encode(listOf(record("a", 40), record("b", 10))),
        )
        commitAndPush(other, "remote change")

        JGitRepositoryService().sync(local, settings(), token = null)

        val verification = clone(remote, "conflict-verification")
        val records = IndexJsonlCodec.decode(File(verification, "pack/index.jsonl").readText())
        assertEquals(listOf("b", "a"), records.map { it.md5.first().toString() })
        assertEquals(listOf(10L, 40L), records.map { it.time })
    }

    @Test
    fun `sync resolves root index conflict and validates pack directories`() {
        val initialOrder = listOf(PackIndexRecord("a"), PackIndexRecord("b"))
        val remote = createRemoteWithInitialCommit { root ->
            createEmptyPack(root, "a")
            createEmptyPack(root, "b")
            File(root, "index.jsonl").writeText(RootIndexJsonlCodec.encode(initialOrder))
        }
        val local = clone(remote, "root-index-local")
        val other = clone(remote, "root-index-other")
        File(local, "index.jsonl").writeText(
            RootIndexJsonlCodec.encode(
                listOf(PackIndexRecord("b"), PackIndexRecord("a")),
            ),
        )
        createEmptyPack(other, "c")
        File(other, "index.jsonl").writeText(
            RootIndexJsonlCodec.encode(initialOrder + PackIndexRecord("c")),
        )
        commitAndPush(other, "remote adds pack")

        JGitRepositoryService().sync(local, settings(), token = null)

        val verification = clone(remote, "root-index-verification")
        val records = RootIndexJsonlCodec.decode(File(verification, "index.jsonl").readText())
        assertEquals(listOf("b", "c", "a"), records.map { it.name })
        assertTrue(File(verification, "c/index.jsonl").isFile)
    }

    @Test
    fun `sync recovers stale index lock after validating existing index`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "stale-lock-local")
        File(local, "local-change.txt").writeText("local")
        val lock = File(local, ".git/index.lock").apply { writeText("") }
        val events = mutableListOf<GitSyncStageEvent>()

        JGitRepositoryService().sync(local, settings(), token = null) { event -> events += event }

        assertFalse(lock.exists())
        assertTrue(
            events.any { event ->
                event.stage == GitSyncStage.PRECHECK &&
                    event.outcome == GitSyncStageOutcome.WARNING &&
                    event.fields["recoveredStaleIndexLock"] == "true"
            },
        )
    }

    @Test
    fun `sync keeps index lock when existing index cannot be validated`() {
        val remote = createRemoteWithInitialCommit()
        val local = clone(remote, "broken-index-local")
        File(local, ".git/index").writeBytes(byteArrayOf(1, 2, 3, 4))
        val lock = File(local, ".git/index.lock").apply { writeText("") }

        val result = runCatching { JGitRepositoryService().sync(local, settings(), token = null) }

        assertTrue(result.isFailure)
        assertTrue(lock.exists())
    }

    @Test
    fun `clone keeps only five default branch commits without tags`() {
        val remote = createRemoteWithHistory(12)
        val target = File(temporaryFolder.root, "shallow-clone")
        val service = JGitRepositoryService(remoteValidator = {})

        service.cloneRepository(remote.toURI().toString(), token = null, target)

        Git.open(target).use { git ->
            assertEquals(LOCAL_HISTORY_DEPTH, git.log().call().count())
            assertTrue(File(target, ".git/shallow").isFile)
            assertTrue(git.tagList().call().isEmpty())
            val fetch = git.repository.config.getStringList("remote", "origin", "fetch")
            assertEquals(1, fetch.size)
            assertFalse(fetch.single().contains("*"))
        }
    }

    @Test
    fun `maintenance shrinks local history while remote stays complete and next sync works`() {
        val remote = createRemoteWithHistory(12)
        val local = clone(remote, "maintenance-local")
        val service = JGitRepositoryService(remoteValidator = {})
        val beforeRemoteCount = Git.open(remote).use { it.log().all().call().count() }
        val currentBytes = File(local, "history.bin").readBytes()

        val result = service.optimizeLocalHistory(local, token = null)

        assertTrue(result.optimized)
        assertTrue(result.after.shallow)
        assertTrue(
            "维护前 ${result.before.gitBytes}，维护后 ${result.after.gitBytes}",
            result.after.gitBytes < result.before.gitBytes,
        )
        assertEquals(currentBytes.toList(), File(local, "history.bin").readBytes().toList())
        Git.open(local).use { git ->
            assertEquals(LOCAL_HISTORY_DEPTH, git.log().call().count())
            assertTrue(git.tagList().call().isEmpty())
        }
        val afterRemoteCount = Git.open(remote).use { it.log().all().call().count() }
        assertEquals(beforeRemoteCount, afterRemoteCount)
        assertTrue(Git.open(remote).use { it.tagList().call().isNotEmpty() })
        assertFalse(service.optimizeLocalHistory(local, token = null).optimized)

        val other = clone(remote, "maintenance-other")
        File(other, "remote-after.txt").writeText("remote")
        commitAndPush(other, "remote after maintenance")
        File(local, "local-after.txt").writeText("local")

        service.sync(local, settings(), token = null)

        val verification = clone(remote, "maintenance-verification")
        assertEquals("remote", File(verification, "remote-after.txt").readText())
        assertEquals("local", File(verification, "local-after.txt").readText())
    }

    private fun createRemoteWithInitialCommit(
        prepare: (File) -> Unit = { root -> File(root, "initial.txt").writeText("initial") },
    ): File {
        val seed = temporaryFolder.newFolder("seed")
        Git.init().setDirectory(seed).call().use { git ->
            prepare(seed)
            git.add().addFilepattern(".").call()
            val identity = PersonIdent("Test", "test@example.com")
            git.commit().setMessage("initial").setAuthor(identity).setCommitter(identity).call()
        }
        val remote = File(temporaryFolder.root, "remote.git")
        Git.cloneRepository()
            .setURI(seed.toURI().toString())
            .setDirectory(remote)
            .setBare(true)
            .call()
            .close()
        return remote
    }

    private fun createRemoteWithHistory(commitCount: Int): File {
        val seed = temporaryFolder.newFolder("history-seed")
        Git.init().setDirectory(seed).call().use { git ->
            createEmptyPack(seed, "pack")
            File(seed, "index.jsonl").writeText(RootIndexJsonlCodec.encode(listOf(PackIndexRecord("pack"))))
            val identity = PersonIdent("Test", "test@example.com")
            repeat(commitCount) { commit ->
                val random = Random(commit.toLong())
                File(seed, "history.bin").writeBytes(ByteArray(128 * 1024).also(random::nextBytes))
                git.add().addFilepattern(".").call()
                val committed = git.commit()
                    .setMessage("history-$commit")
                    .setAuthor(identity)
                    .setCommitter(identity)
                    .call()
                if (commit == 3) git.tag().setName("old-history").setObjectId(committed).call()
            }
        }
        val remote = File(temporaryFolder.root, "history-remote.git")
        Git.cloneRepository()
            .setURI(seed.toURI().toString())
            .setDirectory(remote)
            .setBare(true)
            .setCloneAllBranches(true)
            .call()
            .close()
        return remote
    }

    private fun clone(remote: File, name: String): File = File(temporaryFolder.root, name).also { target ->
        Git.cloneRepository().setURI(remote.toURI().toString()).setDirectory(target).call().close()
    }

    private fun commitAndPush(root: File, message: String) {
        Git.open(root).use { git ->
            git.add().addFilepattern(".").call()
            val identity = PersonIdent("Test", "test@example.com")
            git.commit().setMessage(message).setAuthor(identity).setCommitter(identity).call()
            git.push().call()
        }
    }

    private fun createEmptyPack(root: File, name: String) {
        val directory = File(root, name)
        assertTrue(directory.mkdirs())
        File(directory, "index.jsonl").writeText("")
    }

    private fun record(id: String, time: Long) = EmoticonRecord(
        name = id.repeat(32) + ".png",
        md5 = id.repeat(32),
        ext = "png",
        time = time,
    )

    private fun settings() = AppSettings(
        setupComplete = true,
        remoteUrl = "https://example.com/repository.git",
        authorName = "Test",
        authorEmail = "test@example.com",
        deviceId = "android-test",
    )
}
