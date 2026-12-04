# 协作规范（AGENTS.md）

## 分支与合并流程

- **禁止直接向 `main` 推送**；所有变更必须走功能分支 + Pull Request。
- 分支命名：`feat/<topic>`、`fix/<topic>`、`docs/<topic>`、`chore/<topic>`。
- 标准流程：
  1. 从最新 `main` 切出分支
  2. 提交（Conventional Commits，中文描述，保持单一职责）
  3. `gh pr create`
  4. 等待 CI 检查 **`build`** 通过
  5. `gh pr merge --squash --delete-branch`
- PR 描述包含：变更内容、验证方式（命令/结果）。

## main 分支保护

- `main` 由 GitHub Ruleset **`protect-main`** 保护：
  - 必须通过 Pull Request 合入（单人多仓库场景审批数 0）
  - 禁止删除 `main`、禁止 force push
  - 要求状态检查 `build` 通过
  - 仅允许 **squash** 合并（与仓库 squash-only 设置一致）
  - `bypass_actors` 为空：包括仓库所有者在内均不可绕过
- 若 CI workflow 或 job 更名（当前检查名：`build`），必须同步更新 Ruleset 的 `required_status_checks`，否则 PR 将无法合并。
- 确需重写历史：先将 Ruleset 的 `enforcement` 置为 `disabled`，完成后恢复 `active`。

## 构建与发布

- 本项目**不在部署机本地编译**；构建与单元测试统一由 GitHub Actions（`./gradlew build`）完成，产物通过 CI Artifact 获取。
- 发布走 `cd.yaml`（Release published 触发），正式上架应用市场前保持 `skip-appstore-release: true`。
