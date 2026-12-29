import { execFile } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { promisify } from "node:util";
import { renderTemplate, sanitizeText } from "./config.js";
import { ProtocolError, resolveProtocolConflict } from "./protocol.js";
import { EmoticonRepository, atomicWriteFile } from "./repository.js";

const execFileAsync = promisify(execFile);

export class GitSyncError extends Error {
  constructor(message) {
    super(message);
    this.name = "GitSyncError";
  }
}

/**
 * 负责 EmoRepo 本地工作副本的初始化、串行锁、无感尾沿防抖、commit/fetch/rebase/三方协议解冲突与 push。
 */
export class GitSyncManager {
  constructor(config, { logger = console, onPushSuccess = null, onPushError = null } = {}) {
    this.config = config;
    this.logger = logger;
    this.onPushSuccess = onPushSuccess;
    this.onPushError = onPushError;
    this.repository = new EmoticonRepository(config.git.localDir);
    this.branch = config.git.branch;
    this.lockChain = Promise.resolve();
    this.pendingBatch = null;
    this.debounceTimer = null;
    this.syncRunning = false;
    this.resyncRequested = false;
    this.closed = false;
  }

  /**
   * 启动初始化：克隆或核对既有本地仓库、拉取远端并严格校验协议与 DEFAULT_PACKAGE。
   * 任意异常均直接抛出，满足缺失信息/默认包不存在时启动失败的 fast-fail 约定。
   */
  async initialize() {
    await this.runExclusive(async () => {
      const localDir = this.config.git.localDir;
      const gitDir = path.join(localDir, ".git");

      if (!fs.existsSync(localDir) || fs.readdirSync(localDir).length === 0) {
        fs.mkdirSync(path.dirname(localDir), { recursive: true });
        const cloneArgs = ["clone"];
        if (this.config.git.branch) {
          cloneArgs.push("--branch", this.config.git.branch, "--single-branch");
        }
        cloneArgs.push(this.config.git.repoUrl, localDir);
        await this.#git(cloneArgs, { cwd: path.dirname(localDir), withAuth: true });
      } else if (!fs.existsSync(gitDir)) {
        throw new GitSyncError(`GIT_LOCAL_DIR 已存在且不是有效的 Git 仓库: ${localDir}`);
      } else {
        const currentRemote = (await this.#git(["remote", "get-url", "origin"])).trim();
        if (currentRemote !== this.config.git.repoUrl) {
          throw new GitSyncError(
            `本地仓库 origin 地址与配置不一致（本地: ${sanitizeText(currentRemote, this.config.secrets)}）`,
          );
        }
      }

      await this.#configureLocalIdentity();
      this.branch = await this.#resolveBranch();
      await this.#syncFromRemoteBeforeWork();
      this.repository.validateRepository(this.config.defaultPackage);
    });
  }

  /**
   * 串行互斥锁：确保本地文件入库与 Git rebase/push 不会并发修改工作树。
   */
  runExclusive(task) {
    const next = this.lockChain.then(task, task);
    this.lockChain = next.then(
      () => undefined,
      () => undefined,
    );
    return next;
  }

  /**
   * 登记一批已写入本地的新增表情并重置无感尾沿防抖计时器。
   */
  schedulePush({ packageName, filenames, replyTarget }) {
    if (this.closed) return;
    if (!this.pendingBatch) {
      this.pendingBatch = {
        packageName,
        filenames: [],
        count: 0,
        replyTarget: null,
      };
    }
    this.pendingBatch.packageName = packageName;
    this.pendingBatch.filenames.push(...filenames);
    this.pendingBatch.count += filenames.length;
    if (replyTarget) {
      this.pendingBatch.replyTarget = replyTarget;
    }

    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
    }

    const delayMs = this.config.git.debounceSeconds * 1000;
    if (delayMs === 0) {
      void this.#triggerFlush();
      return;
    }

    this.debounceTimer = setTimeout(() => {
      this.debounceTimer = null;
      void this.#triggerFlush();
    }, delayMs);
    if (typeof this.debounceTimer.unref === "function") {
      this.debounceTimer.unref();
    }
  }

  /**
   * 立即冲刷当前防抖批次并等待同步完成（主要用于测试与优雅退出）。
   */
  async flushNow() {
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
    }
    await this.#triggerFlush();
  }

  async close() {
    this.closed = true;
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
    }
    if (this.pendingBatch || this.syncRunning) {
      await this.#triggerFlush();
    }
  }

  async #triggerFlush() {
    if (this.syncRunning) {
      this.resyncRequested = true;
      return;
    }
    if (!this.pendingBatch) return;

    this.syncRunning = true;
    try {
      while (this.pendingBatch) {
        this.resyncRequested = false;
        const batch = this.pendingBatch;
        this.pendingBatch = null;
        try {
          const result = await this.runExclusive(() => this.#commitRebaseAndPush(batch));
          if (result.pushed && this.onPushSuccess) {
            await this.onPushSuccess({
              ...batch,
              commit: result.commit,
            });
          }
        } catch (error) {
          const safeMessage = sanitizeText(error.message || String(error), this.config.secrets);
          this.logger.error(`[git-sync] 同步失败: ${safeMessage}`);
          if (this.onPushError) {
            await this.onPushError({
              ...batch,
              error: safeMessage,
            });
          }
        }
        if (!this.pendingBatch && !this.resyncRequested) {
          break;
        }
      }
    } finally {
      this.syncRunning = false;
    }
  }

  async #commitRebaseAndPush(batch) {
    this.repository.validateRepository(this.config.defaultPackage);

    const status = (await this.#git(["status", "--porcelain"])).trim();
    if (status.length > 0) {
      await this.#git(["add", "-A"]);
      const commitMsg = renderTemplate(this.config.git.commitMessage, {
        package: batch.packageName,
        count: batch.count,
        filename: batch.filenames.join(","),
      }).trim() || "更新表情";
      await this.#git(["commit", "-m", commitMsg]);
    }

    const maxAttempts = 3;
    for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
      await this.#git(["fetch", "origin", this.branch], { withAuth: true });
      const remoteRef = `refs/remotes/origin/${this.branch}`;
      const counts = await this.#aheadBehind(remoteRef);

      if (counts.behind > 0) {
        await this.#rebaseWithProtocolResolution(remoteRef);
      }

      // rebase 后绕过缓存严格校验真实工作树
      this.repository.validateRepository(this.config.defaultPackage);

      const postCounts = await this.#aheadBehind(remoteRef);
      if (postCounts.ahead === 0) {
        const head = (await this.#git(["rev-parse", "--short=7", "HEAD"])).trim();
        return { pushed: false, commit: head };
      }

      try {
        await this.#git(["push", "origin", `HEAD:${this.branch}`], { withAuth: true });
        const head = (await this.#git(["rev-parse", "--short=7", "HEAD"])).trim();
        return { pushed: true, commit: head };
      } catch (error) {
        const message = String(error.message || "");
        const isNonFastForward =
          /non-fast-forward|fetch first|rejected|failed to push some refs/i.test(message);
        if (isNonFastForward && attempt < maxAttempts) {
          this.logger.warn(`[git-sync] 远端有并发新提交，准备重试同步 (${attempt}/${maxAttempts})`);
          continue;
        }
        throw error;
      }
    }

    throw new GitSyncError("多次重试后仍无法推送到远端仓库");
  }

  async #syncFromRemoteBeforeWork() {
    await this.#git(["fetch", "origin", this.branch], { withAuth: true });
    const remoteRef = `refs/remotes/origin/${this.branch}`;
    const counts = await this.#aheadBehind(remoteRef);
    if (counts.behind > 0 && counts.ahead === 0) {
      await this.#git(["merge", "--ff-only", remoteRef]);
    } else if (counts.behind > 0 && counts.ahead > 0) {
      await this.#rebaseWithProtocolResolution(remoteRef);
    }
  }

  /**
   * 执行 git rebase，并在仅涉及 EmoRepo 协议文件（根/包 index.jsonl 或相同图片）冲突时按三方规则自动解决。
   * 重要：git rebase 中 stage 2 为远端上游（origin/<branch>），stage 3 为本地待重放提交。
   */
  async #rebaseWithProtocolResolution(remoteRef) {
    try {
      await this.#git(["rebase", remoteRef]);
      return;
    } catch (initialError) {
      if (!this.#isRebaseInProgress()) {
        throw initialError;
      }
    }

    try {
      while (this.#isRebaseInProgress()) {
        // 使用 -z 输出 NUL 分隔的原始 UTF-8 路径，避免中文表情包名被 core.quotepath 转义
        const unmergedRaw = await this.#git(["diff", "--name-only", "--diff-filter=U", "-z"]);
        const unmergedFiles = unmergedRaw
          .split("\0")
          .filter((entry) => entry.length > 0);

        if (unmergedFiles.length === 0) {
          throw new GitSyncError("rebase 暂停但未发现可自动合并的冲突文件");
        }

        for (const relPath of unmergedFiles) {
          const baseBytes = await this.#gitShowStage(1, relPath);
          const remoteBytes = await this.#gitShowStage(2, relPath);
          const localBytes = await this.#gitShowStage(3, relPath);
          const resolution = resolveProtocolConflict(relPath, baseBytes, localBytes, remoteBytes);

          for (const warning of resolution.warnings) {
            this.logger.warn(`[git-sync] 协议冲突合并警告: ${warning}`);
          }

          const absPath = path.join(this.config.git.localDir, relPath);
          if (resolution.content === null) {
            await this.#git(["rm", "-f", "--", relPath]);
          } else {
            fs.mkdirSync(path.dirname(absPath), { recursive: true });
            atomicWriteFile(absPath, resolution.content);
            await this.#git(["add", "--", relPath]);
          }
        }

        try {
          await this.#git(["rebase", "--continue"], { extraEnv: { GIT_EDITOR: "true" } });
        } catch (continueError) {
          if (!this.#isRebaseInProgress()) {
            throw continueError;
          }
          // 还有后续提交继续产生冲突，进入下一轮循环处理
        }
      }
    } catch (error) {
      if (this.#isRebaseInProgress()) {
        try {
          await this.#git(["rebase", "--abort"]);
        } catch {
          // 尽力回滚 rebase 现场
        }
      }
      if (error instanceof ProtocolError || error instanceof GitSyncError) {
        throw error;
      }
      throw new GitSyncError(`自动解决 rebase 冲突失败: ${error.message}`);
    }
  }

  #isRebaseInProgress() {
    const gitDir = path.join(this.config.git.localDir, ".git");
    return fs.existsSync(path.join(gitDir, "rebase-merge")) || fs.existsSync(path.join(gitDir, "rebase-apply"));
  }

  async #gitShowStage(stage, relPath) {
    try {
      const { stdout } = await this.#execGitRaw(["show", `:${stage}:${relPath}`], { encoding: "buffer" });
      return stdout;
    } catch {
      return null;
    }
  }

  async #configureLocalIdentity() {
    await this.#git(["config", "user.name", this.config.git.authorName]);
    await this.#git(["config", "user.email", this.config.git.authorEmail]);
  }

  async #resolveBranch() {
    if (this.config.git.branch) {
      return this.config.git.branch;
    }
    const current = (await this.#git(["symbolic-ref", "--short", "HEAD"])).trim();
    if (!current) {
      throw new GitSyncError("无法识别仓库当前分支，请在 .env 中显式配置 GIT_BRANCH");
    }
    return current;
  }

  async #aheadBehind(remoteRef) {
    const output = (await this.#git(["rev-list", "--left-right", "--count", `HEAD...${remoteRef}`])).trim();
    const [aheadRaw, behindRaw] = output.split(/\s+/);
    return {
      ahead: Number.parseInt(aheadRaw || "0", 10),
      behind: Number.parseInt(behindRaw || "0", 10),
    };
  }

  async #git(args, options = {}) {
    const { stdout } = await this.#execGitRaw(args, { ...options, encoding: "utf8" });
    return stdout;
  }

  async #execGitRaw(args, { cwd = this.config.git.localDir, withAuth = false, extraEnv = {}, encoding = "utf8" } = {}) {
    const finalArgs = ["-c", "core.quotepath=false"];
    const env = {
      ...process.env,
      GIT_TERMINAL_PROMPT: "0",
      ...extraEnv,
    };

    const isHttpRemote = /^https?:\/\//i.test(this.config.git.repoUrl);
    if (withAuth && isHttpRemote && this.config.git.token) {
      // 通过临时 credential.helper + 环境变量注入 HTTPS Token，绝不写入 .git/config 或命令行明文
      finalArgs.push(
        "-c",
        "credential.helper=",
        "-c",
        'credential.helper=!f() { printf "username=%s\\npassword=%s\\n" "$EMOREPO_GIT_USERNAME" "$EMOREPO_GIT_TOKEN"; }; f',
      );
      env.EMOREPO_GIT_USERNAME = this.config.git.username;
      env.EMOREPO_GIT_TOKEN = this.config.git.token;
    }
    finalArgs.push(...args);

    try {
      return await execFileAsync("git", finalArgs, {
        cwd,
        env,
        encoding,
        maxBuffer: 64 * 1024 * 1024,
      });
    } catch (error) {
      const detail = sanitizeText(error.stderr?.toString?.("utf8") || error.message || String(error), this.config.secrets);
      throw new GitSyncError(`git ${args[0]} 失败: ${detail.trim()}`);
    }
  }
}
