# 协作规范（AGENTS.md）

## 分支与合并流程

- **禁止直接向 `main` 推送**；所有变更必须走功能分支 + Pull Request。
- 分支命名：`feat/<topic>`、`fix/<topic>`、`docs/<topic>`、`chore/<topic>`。
- 标准流程：
  1. 从最新 `main` 切出分支
  2. 提交（Conventional Commits，中文描述，保持单一职责）
  3. `gh pr create`
  4. 等待 CI 检查 **`build`** 通过
  5. 若 `main` 已有新提交，先更新分支：
     `git fetch origin && git rebase origin/main && git push --force-with-lease`
  6. `gh pr merge --squash --delete-branch -t "<type>: <中文描述>"`
- PR 描述包含：变更内容、验证方式（命令/结果）。
- 提交信息、PR 标题与正文使用自解释的技术描述；不出现内部临时编号（如任务代号、第 N 轮、内部层级缩写），如需关联上下文引用公开的 PR/Issue 编号。
- 必须显式传 `-t` 指定 squash 提交标题：仓库的 `squash_merge_commit_message` 为 `PR_BODY`，不传 `-t` 时提交标题会取自 PR 正文，破坏 Conventional Commits 规范。

## main 分支保护

- `main` 由 GitHub Ruleset **`main-protection`**（id `28729652`）保护：
  - 必须通过 Pull Request 合入（单人多仓库场景审批数 0）
  - 禁止删除 `main`、禁止 force push
  - 要求状态检查 `build` 与 `smoke` 通过，且 `strict_required_status_checks_policy: true`：合并前分支必须已更新到最新 `main`；仓库 `allow_update_branch: false`，没有 "Update branch" 按钮，需手动 `git fetch origin && git rebase origin/main && git push --force-with-lease`
  - 仓库当前同时允许 squash 与 rebase 两种合并方式（ruleset `allowed_merge_methods: ["squash","rebase"]`）；团队约定统一使用 **squash**（步骤 6 的 `-t` 规则仅对 squash 有意义）
  - `bypass_actors` 为空：包括仓库所有者在内均不可绕过
- 若 CI workflow 或 job 更名（当前检查名：`build`、`smoke`），必须同步更新 Ruleset 的 `required_status_checks`，否则 PR 将无法合并。
- 确需重写历史：先将 Ruleset 的 `enforcement` 置为 `disabled`，完成后恢复 `active`。

### 风险提示

- `require_extra_approval_for_unattributed_changes: true`：若提交作者邮箱未关联到 GitHub 账号，PR 会被要求额外批准；单人仓库无人可批 → 死锁。推送前确认 `git config user.email` 是账号已验证邮箱（当前 `scottsgevor@users.noreply.github.com` 符合）。

## 文档

- README 只描述当前功能与行为，不写更新日志、历史沿革或设计权衡。
- 变更记录分两层：`CHANGELOG.md` 面向用户，按功能模块归纳**正式版本**的核心特性与安全边界，不写 PR 修复流水账；逐条变更细节由 PR 与提交信息承担。

## 构建与发布

- 本项目**不在部署机本地编译**；构建与单元测试统一由 GitHub Actions（`./gradlew build` + UI vitest 步骤）完成，产物通过 CI Artifact 获取。
- UI 使用 pnpm：升级 pnpm 版本时，`ui/package.json` 的 `packageManager`、`ui/build.gradle` 的 `pnpmVersion` 与 `ui/pnpm-lock.yaml` 三者必须同步。
- 发布走 `cd.yaml`（Release published 触发），发布时自动提交到 Halo 应用市场（`app-id: app-qnvqayit`，通过仓库 Secret `HALO_PAT` 传入可复用工作流的 `halo-pat`）；如需临时跳过应用市场发布，可将 `skip-appstore-release` 设为 `true`。
