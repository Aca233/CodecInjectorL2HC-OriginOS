# CodecInjector 文档索引

本目录只保留当前有效的设计、对齐、测试与验收说明；过程性调查/一次性排障记录已归档到 `docs/archive/`，历史仍可在 git 中追溯。

## 当前文档

- `architecture.md`
- `hvs-headtracking-audit.md`
- `hvs-port.md`
- `hvs-quality-refactor-plan.md`
- `hvs-refactor-plan.md`
- `hvs-refactor-test-plan.md`
- `respect-peer-codec-decision.md`
- `smart-audio-port.md`
- `so-path-hardening-plan.md`
- `spatializer.md`
- `ssc-benchmark.md`
- `verification.md`

## 历史过程档案

`docs/archive/` 仅作历史参考，不作为当前实现或验收依据；其中结论可能已被后续提交与真机验证推翻。

## build-g.sh

根目录 `build-g.sh` 是本地 Git Bash 环境下的离线构建辅助脚本（固定 G 盘缓存/临时目录），不是 Gradle/CI 的必需入口；正式构建仍以 `gradle` 任务为准。合入 `main` 时保留该脚本作为可选本地工具。
