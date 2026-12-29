# 首段学习 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 本机正式服务可开通，用户授权后直接学习，未开通时清楚提示。

**Architecture:** 复用设备授权和按账号分区的缓存。服务端负责判定准备情况，两个客户端按同一状态表呈现。

**Tech Stack:** Java 21 / Spring Boot、PostgreSQL、Redis、Chrome MV3、IDEA Kotlin。

**Spec:** [设计](../specs/2026-12-29-first-learning-design.md)

## Global Constraints

- 保留自配路径与官方隔离，严禁自动切换。研发验收不读取或使用真实模型密钥。每个任务先看当前代码、写失败测试、验证红灯、实现后跑对应模块门禁、同步架构文档并单独提交。
- 不改现有演练数据，不修改生产部署、安全策略及既有迁移。日志不含正文、认证信息。使用当前目录分支。

## Review Focus

未配置不外发；换号无旧响应；真实模型 SSE；重复启动不覆盖预算；授权成功但额度不可用。分别由 1、3/4、1、2、5 负责。

### Task 1: 受控真实上游与服务状态
**Files:** server 下 ai/CompatibleProvider、quota/QuotaController、配置与集成测试。
**Interfaces:** GET /api/v1/quota 保持原字段，补可选 serviceStatus；AVAILABLE、NOT_CONFIGURED、PAUSED、EXHAUSTED。旧响应缺字段沿用旧逻辑。
- [ ] 假 HTTP 测 `assertEquals(0, callsWhenDisabled)`，真实格式 SSE 和非流式；验证无策略不会报登录失效。
- [ ] 固定白名单、费用上界、失败拒绝；`./gradlew -p server test bootJar` 全绿再提交。

### Task 2: 本机开通与网页入口
**Files:** server 身份、管理、templates，deploy/real-local.sh。
**Interfaces:** 复用 Task 1 配置契约，不要求手动 SQL。管理端受保护，主页有学习和账号路径。
- [ ] 覆盖未授权管理拒绝、重复初始化不重置、停服后仍能查看额度。
- [ ] 实现、跑 server test、验证页面，记录实际配置名再提交。

### Task 3: Chrome 首次学习
**Files:** chrome-plugin 的 popup/options/background/shared 及测试。
**Interfaces:** SW 只给可信入口脱敏状态，登录与模式切换沿用既有代次。
- [ ] 测 `expect(visiblePrimaryActions).toHaveLength(1)`，旧自配、退登、多窗口、授权后未开通分别断言。
- [ ] 实现并跑 npm test、Playwright、lint 基线、format:check、build，再提交。

### Task 4: IDEA 同状态入口
**Files:** intellij-plugin 的 settings、model、actions 和测试。
**Interfaces:** 同任务1状态，不在 EDT 读网络和 PasswordSafe，不把令牌送入预览。
- [ ] 验证未登录与可用状态主操作互斥、禁用时不误导重新登录、保留原配置。
- [ ] 实现并跑 IDEA Web 与 Kotlin 门禁再提交。

### Task 5: 交付验收
**Files:** docs/architecture、运行手册、本机客户端构建脚本。
- [ ] 对照设计检查服务端与客户端状态；验证开发构建和默认构建隔离，生成安装产物。
- [ ] 记录重启、排障、既有测试清单和未验真实场景。真实付费验收需独立授权，不代填成功。
