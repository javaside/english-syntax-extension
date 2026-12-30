# 管理模型 MVP Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 管理员可以在网页添加第二个兼容模型并验证真实业务路由。

**Architecture:** 复用 syntax-api 的身份、受限任务和账本，syntax-portal 只消费管理契约。新增迁移，不改历史库。

**Tech Stack:** Java 21、Spring、PostgreSQL、Redis、Vue、Vitest、Chromium。

**Spec:** [多模型修订](../specs/2026-12-30-managed-profiles-design.md)

## Global Constraints

当前分支不换目录。不触真实凭据、运行中数据库、日常浏览器或生产，不放宽原有安全门。不修改用户的 application-local.properties。每项先写测试观察预期失败再实现，隔离运行 `./gradlew --offline -p syntax-api -PisolatedTests test bootJar`；前端 `cd syntax-portal && npm test && npm run build`，提交前同步文档。

## Review Focus

旧库误重发(1)、换域密钥串用和 DNS 变更(2)、调价在途结算(3)、非管理员可见性(4)。

### Task 1: 首次使用
**Files:** ModelMaster、Ledger、LocalManagement、ManagementApi、Models.vue、LocalLoginTest、App.test.ts。
- [ ] 从缺密钥且空库开始；测试已有密文时 `assertFalse(canInitialize)`，列表可见，确认成功后可输入，不让旧安装盲目重置。
- [ ] 验证匿名、普通用户无操作说明，网页始终保留表单与恢复路径。双端门禁及中文提交。

### Task 2: 配置与出口
**Files:** ModelDrafts、CompatibleProvider、ManagementApi、新迁移及测试。
- [ ] 先测两配置保存/轮换、旧版升级、只写、拒绝内部地址 `assertEquals(0, upstreamCalls)`。
- [ ] 版本化保存和受控 HTTP 传输，校验每个请求目标、列表和超时；验证并提交。

### Task 3: 计量及生效
**Files:** AdminTrial、OfficialService、Gateway、Ledger、Settlement 和对应测试。
- [ ] 试解析指定版本，验证 `assertEquals(originalCost, settledCost)`；未验证或禁用不能切换。
- [ ] 实现动态路由及账本快照，验证重启、并发、追问和修复；提交。

### Task 4: 可视化操作与复验
**Files:** syntax-portal/src、browser.mjs、deploy/m0.mjs、docs/product。
- [ ] 浏览器覆盖新增、测试、默认、编辑、任务覆盖、停用及删除，`expect(savedSecretVisible).toBe(false)`。
- [ ] 跑 `portalBrowser` 和 `bash deploy/local-clients.sh --m0`，记录隔离及未实测边界。独立复审。
