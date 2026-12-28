# 官方 AI 受控网关与双端授权 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 未配置模型的用户可授权并共享每日免费额度，已有自配用户不依赖官网。

**Architecture:** 服务端接收结构化任务，控制模板、授权、费用和供应商；Chrome SW 和 IDEA 宿主保留校验、修复决策、缓存。先做独立可验收的授权服务，再用假模型贯通账本与网关；两个客户端分别交付，生产放量独立审批。

**Tech Stack:** Java 21、Spring Boot、Spring Security 授权服务器、JDBC/Flyway、PostgreSQL、Redis、JUnit/Testcontainers、TypeScript/Vitest/Playwright、Kotlin、Docker Compose。

**Spec:** [2026-12-28-official-ai-gateway-design.md](../specs/2026-12-28-official-ai-gateway-design.md)

## Global Constraints

- 从含本计划的提交另开实现 worktree，不动 QuickDoc。server 独立 Java 工程，不依赖 IDEA、Kotlin 运行时或根 Gradle 的 IntelliJ 插件。
- 开发、CI 仅本地假邮件、假身份方、假模型；生产无默认预算、密钥、地址或自动派发。官方接口不接收 prompt、模型名、任意 URL 或 headers。
- 只在可信宿主持令牌，官方和自配均不自动回退。Chrome 保留受限存储、入站门和分片守卫，IDEA 保留 PasswordSafe、桥白名单和双端 generation。
- 不另写 Java 语法校验。保留 6 句分块、core 最多两轮修复、纠正最多一轮，分片不入缓存。缓存分区内原键不变；不静默升级 prompt。
- 先读 AGENTS.md。每任务下列断言是测试体的关键行，夹具跟随所属测试实现，不是已有函数。提交前同步对应架构文档、运行相关全量门禁及 docs:drift；仅暂存任务文件，中文提交，不推送。

## Review Focus

- R1：授权完成时原窗口已退出账号，迟到回调不能重新登录（9、11）。
- R2：两个标签或窗口同时刷新，不能误判正常请求为盗用（3、9、11）。
- R3：预留后跨 UTC 午夜且新日已满，不得偷用昨日预算（5）。
- R4：上游已收到请求而服务崩溃，恢复不能重复派发（6）。
- R5：缓存命中后换账号，旧流、旧导出与追问均不可见（10、12）。

---

## 路径、契约与执行约定

- J = `server/src/main/java/dev/codetui/syntax/`，T = `server/src/test/java/dev/codetui/syntax/`，M = `server/src/main/resources/db/migration/`。同名 Java 测试放 T 下对应包。CI 从仓库根执行 `./gradlew -p server test`，不改根 settings。任务 1 先核对 Java 21、现有 Gradle 9.0.0 与 Spring 官方支持矩阵，锁定一组受支持的具体补丁版及依赖锁，若不兼容先评估独立 wrapper，不改 IDEA 工具链。
- C = `chrome-plugin/src/`；K = `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/`，KT = 对应 `src/test/kotlin/dev/codetui/englishsyntax/`。F = `shared-fixtures/`。下方路径均按这些前缀展开。
- `JTest X` 表示根目录 `./gradlew -p server test --tests '*X'`（代入测试类名）；`CTest X` 为 `cd chrome-plugin && npm test -- X`；`KTest X` 为根目录 `./gradlew :intellij-plugin:test --tests '*X'`。红灯须是预期缺失或断言失败，环境错误不算。每个阶段可独立停止，未完成的官方入口默认不可见。
- `S` = `./gradlew -p server clean test bootJar`，真实 PostgreSQL/Redis 容器，不以 H2 验并发。`C全` = chrome-plugin 内 npm test、npx playwright test、npm run lint（仅 options.test.ts 既有一错）、npm run format:check、npm run build 分别取退出码。`K全` = `(cd intellij-plugin && npm ci && npm test) && ./gradlew :intellij-plugin:test :intellij-plugin:buildPlugin :intellij-plugin:verifyPluginProjectConfiguration`。改 F 同跑双端，Gradle 测试加 `--rerun-tasks`。

### 跨阶段接口复核

- 任务 3 的 Principal 由服务端鉴权产生，禁止信任请求体账号；任务 5 在 `reserve` 内用同版本 TemplateCatalog 计算含模板的成本上界。相同键重复以专用 `AlreadySubmitted` 返回 `{requestId,status,usage}`，绝不能再次进入 claim。任务 6 新增 `Ledger.claimFallback(UUID requestId): UUID`，仅已记账的能力拒绝可认领一次，覆盖 `assertEquals(2, attemptsAfterConcurrentFallback())`。用户正常返回（含校验失败和修复）按公开费率结算；降级只收最终成功尝试，平台错误不扣，主动取消仅收已核实用量。
- 任务 7 的 Provider 仅测试实现；任务 8 的生产适配器在验收前禁用。任务 9–12 使用相同状态机：授权事务、请求、缓存和导出都捕获账号及模式代次，切换即取消并拒绝旧回调；双端退出提供清缓存选项，拒绝自动迁移。401 仅 `dispatched=false` 可单飞刷新重试原键一次，其余终止；已提交但丢流须告知可能扣费并等用户显式重试。
- 任务 13 补跨端联测 `T integration/SharedQuotaTest.java`：在测试栈由两种授权客户端读取同账号余额，`assertEquals(chromeRemaining, ideaRemaining); assertTrue(otherDeviceStillAuthorizedAfterRevoke());`。任务 14 用同一测试栈完成两个真实客户端授权冒烟；生产密钥和域名不进测试。

## A. 可独立运行的账号与授权服务

### Task 1: 服务启动和默认拒绝

**Files:** 新建 `server/{settings.gradle,build.gradle,gradle.lockfile}`、J `Server.java`、`security/SecurityConfig.java`、M `V1__identity.sql`、T `security/BootstrapTest.java`；修改 `.github/workflows/ci.yml`、`docs/architecture/{modules,build-test-release}.md`。

**Interfaces:** `GET /health/live` 仅返回 200；未认证 `/api/**` 返回 401 非登录重定向；独立 server CI job。

- [ ] 1. 建最小测试构建和 `anonymousCannotDispatch`：`assertEquals(401, post("/api/v1/ai/core").statusCode()); assertEquals(200, get("/health/live").statusCode());`。
- [ ] 2. `JTest BootstrapTest` → 缺应用入口或匿名门。
- [ ] 3. 添加应用、默认拒绝过滤链、账号和身份表（provider,subject 唯一）；迁移失败不就绪，禁止请求体调试日志。校验运行时依赖树不含 Kotlin/IDEA，CI 无生产秘密。
- [ ] 4. `JTest BootstrapTest`、S → 通过，空库和重复启动迁移成功。
- [ ] 5. 提交 `feat: 建立默认拒绝的独立 Java 服务`。

### Task 2: 网页身份与登录成本保护

**Files:** J `identity/{LoginController,IdentityService,MailSender,LoginLimits}.java`、`server/src/main/resources/templates/login.html`、M `V2__login.sql`、T `identity/LoginTest.java`，扩展 SecurityConfig。

**Interfaces:** `POST /login/email/start`、`POST /login/email/verify`，GitHub 浏览器登录回调；`IdentityService.resolve(String provider,String subject): UUID` 返回内部账号 ID。

- [ ] 1. `oneUseAndNoImplicitLink`：`assertTrue(verifyOnce()); assertFalse(replay()); assertNotEquals(emailId, githubIdWithSameEmail); assertEquals(0, sendsAfterCap());`；另测伪造 state、跨站绑定被拒。
- [ ] 2. `JTest LoginTest` → 验证或发送次数断言失败。
- [ ] 3. 可信邮件通道；建议 5 分钟有效、5 次错误作废、60 秒重发间隔，验证码仅带密钥摘要，原子消费。邮箱/IP/全站发送上限与邮件预算先检查，缺配置不发；统一响应。GitHub 最小权限，使用稳定 ID，丢弃上游令牌。绑定需重新验证双方，已归属其他账号拒绝。会话轮换、安全 Cookie、CSRF。
- [ ] 4. `JTest LoginTest` → 本地假邮件与身份方全部通过，无外网请求。
- [ ] 5. 提交 `feat: 实现邮箱与 GitHub 登录及发码保护`。

### Task 3: 公开客户端授权、轮换及撤销

**Files:** J `security/{OAuthConfig,DeviceSessionService,TokenStore}.java`、`identity/AccountController.java`、M `V3__devices.sql`、`server/src/main/resources/templates/{consent,account}.html`、T `security/DeviceGrantTest.java`。

**Interfaces:** `/oauth2/authorize`、`/oauth2/token`、`/oauth2/revoke`，scope `learning quota.read`；`GET /api/v1/me → {accountId,deviceId}`；`DeviceSessionService.require(String token,String scope): Principal`，Principal 为内部账号与设备 UUID 对。

- [ ] 1. `grantBoundToDevice`：`assertEquals(1, successfulCodeExchanges()); assertFalse(validAfterFamilyReplay()); assertTrue(otherDeviceValid());`；用假时钟断言 60 秒码、10 分钟访问、令牌族绝对 30 天；测错误 PKCE、回调变形、取消、禁用、注销。
- [ ] 2. `JTest DeviceGrantTest` → 公开客户端无法授权。
- [ ] 3. 用框架授权码 + S256，不自制协议；公开客户端刷新能力先做集成验证，若框架默认不签发不得塞共享 secret，阻断并评审扩展。Chrome 固定 ID 回调；IDEA 仅 `http://127.0.0.1:{port}/oauth/callback`，换码地址逐字匹配。令牌只存摘要，事务轮换，重复撤族；每请求核验账号和设备。网页列设备和时间，可撤权、注销；学习 token 不可访问管理端。
- [ ] 4. `JTest DeviceGrantTest`、S → 双客户端共账号、独立撤销、旧令牌拒绝。
- [ ] 5. 提交 `feat: 完成双端授权和设备撤销闭环`。

## B. 受控网关契约（仅假模型）

### Task 4: 共享任务向量和模板边界

**Files:** F `official-ai-v1.json`、`shared-prompts/v1/{core,detail,sentence-details,correction,repair,chat}.txt`、J `ai/{Job,TemplateCatalog}.java`、T `ai/TemplateTest.java`、C `background/prompts.test.ts`、KT `model/PromptsTest.kt`，更新 `server/build.gradle` 与 `docs/architecture/{protocol,model-pipeline}.md`。

**Interfaces:** `TemplateCatalog.render(Job job): String`；`POST /api/v1/ai/{task}`，头 `Authorization: Bearer …`、`Idempotency-Key: UUID`，体 `{contract:1,templateVersion,payload}`。Job = 路由枚举、版本及对应严格 DTO；F 固定请求、预期 prompt、SSE 和错误向量。

- [ ] 1. `goldenParity`：`assertEquals(vector.expected(), catalog.render(vector.job()));` 两端从实际构造器录入并人工核对，TS `expect(actual).toBe(expected)`、Kotlin `assertEquals(expected, actual)`，覆盖引号、Unicode、空邻段、缺句/重复句及纠正修复。
- [ ] 2. `JTest TemplateTest` → 缺目录或输出不符。先跑 `CTest prompts.test.ts`、`KTest PromptsTest` 固定直连基线。
- [ ] 3. 按 spec §5 表定义字段，版本从现有 contracts 读取；仅受支持端消费对应向量。静态规则和布局打入 jar，单次插值、紧凑序列化。直连首版保留原构造器由向量防漂移，后续替换公共片段须逐字等价。拒绝未知字段、递归模板、越界及不支持版本；不修改黄金答案。
- [ ] 4. `JTest TemplateTest`、C全、K全 → 各端支持集逐字通过，现有版本与首行不变。
- [ ] 5. 提交 `test: 冻结官方任务与直连提示词契约`。

## C. 先控制费用，再开放派发

### Task 5: 日预算与原子预留

**Files:** J `quota/{Ledger,PricePolicy,QuotaController}.java`、M `V4__ledger.sql`、T `quota/LedgerTest.java`。

**Interfaces:** `Ledger.reserve(Principal actor,UUID key,Job job): UUID` 返回逻辑请求 ID；`Ledger.claim(UUID requestId): UUID` 返回已标记派发的尝试 ID，仅首次认领者可用；`GET /api/v1/quota → {remaining,reserved,resetAt,policyVersion}`。

- [ ] 1. `raceAndMidnight`：`assertEquals(3, accepted(10,100,30)); assertEquals(90, reserved()); assertEquals(0, claimedAfterMidnightWithFullNewDay());`；双设备并发、相同键不同体 409、缺价格拒绝。
- [ ] 2. `JTest LedgerTest` → 缺事务预留。
- [ ] 3. PostgreSQL 建两种日桶、追问子桶、请求、尝试、不可变流水和策略版本。账号+键唯一，绑定设备、任务、版本及带密钥载荷摘要，重复仅返回状态。整型向上取整、溢出拒绝，包含输出和隐藏消耗上界。固定锁序全站日期升序→账号→子桶，预留和写请求同事务；claim 时跨日重占全站桶，失败释放，账号仍归原日。不持锁调网络。
- [ ] 4. `JTest LedgerTest` → 真 PostgreSQL 并发下已用+预留不越界，余额可核对。
- [ ] 5. 提交 `feat: 实现共享积分与全站预算预留`。

### Task 6: 结算、崩溃恢复与限流

**Files:** J `quota/{Settlement,Recovery,Admission}.java`、T `quota/RecoveryTest.java`，扩展 Ledger。

**Interfaces:** `Admission.check(Principal actor,Job job): Lease`（AutoCloseable）；`Settlement.finish(UUID attemptId,Outcome outcome): void`；`Recovery.reconcile(Instant now): void`。Outcome 区分未派发、已用、能力拒绝、取消、未知，含可核实用量。

- [ ] 1. `crashAfterClaim`：`assertEquals(1, dispatchCountAfterRestart()); assertEquals(0, frozenPointsAfter15Minutes()); assertEquals(maxCost, siteCharged());`；`assertEquals(1, userDebitsAfterDuplicateSettlement());`，覆盖 Redis 故障、停服、用户取消。
- [ ] 2. `JTest RecoveryTest` → 重启恢复缺失。
- [ ] 3. 按尝试唯一结算；未派发释放，未知不重派，15 分钟释放用户冻结且不事后追扣，平台保守计满并对账。仅输出前明确能力拒绝可在原用户预留内降级一次，另占全站预算。Redis 限账号/IP/全站速率与并发租约，失效拒绝；派发前复核暂停、权限、预算。预载标识不可信，不得提高额度。频繁断流暂停，幂等记录至少 48 小时且不删未决记录。
- [ ] 4. `JTest RecoveryTest`、S → 持久化重启、双结算及中断测试通过。
- [ ] 5. 提交 `feat: 关闭重派和重复扣费窗口`。

### Task 7: 核心流式请求与受限修复

**Files:** J `ai/{GatewayController,Gateway,Provider,RepairChain}.java`、M `V5__repair.sql`、T `ai/{FakeProvider,GatewayTest}.java`。

**Interfaces:** `Gateway.execute(Principal actor,UUID key,Job job,Consumer<Event> sink): void`；`Provider.invoke(String prompt,Consumer<String> delta): Outcome`，取消经请求作用域中断。Event = `{requestId,seq,type,data}`，type 为 delta/done/error，done 仅元数据；非流式返回 `{requestId,text}`。失败 `{code,retryAt,dispatched}`，不暴露供应商错误。

- [ ] 1. `repairBoundToPreviousOutput`：`assertEquals(3, callsAfterCoreAndThreeRepairs()); assertEquals(0, callsForTamperedOrExpiredChain()); assertTrue(cancelReachedProvider());`；覆盖同句二次、并行抢修、截断 JSON、缺句/重复句、跨设备、SSE 半途失败。
- [ ] 2. `JTest GatewayTest` → 无 core 路由。
- [ ] 3. 仅允许 core/repair；执行鉴权、大小与 DTO 门、Admission、render、reserve、claim、invoke、finish。对规范化输出原始 UTF-8 文本和输入逐句签摘要，15 分钟内凭 rootId、parentId、原句、原响应、失败 ID 和错误复核，原子占轮次；按原始下标取子集，非 JSON 只允许全集，严禁失败集扩大。拒绝数目超 6、任意模型参数和过期版本。序号单增，单终态，断开取消，未知失败不重试。
- [ ] 4. `JTest GatewayTest` → 同键重复不重放；客户端断开后仍结算；假服务计数符合上限。
- [ ] 5. 提交 `feat: 贯通核心流式任务与可核验修复链`。

### Task 8: 其他任务和供应商出口

**Files:** J `ai/{TaskRules,CompatibleProvider}.java`、T `ai/ProviderTest.java`，扩展 GatewayController、RepairChain；更新 `docs/architecture/{model-pipeline,invariants}.md`。

**Interfaces:** 实现 Provider；新增 `detail`、`sentence-details`、`correction`、`chat`，复用任务 4 向量和任务 7 事件。

- [ ] 1. `boundedOperations`：`assertEquals(2, callsAfterCorrectionAndTwoRepairs()); assertEquals(0, callsForForeignUrl()); assertEquals(429, exhaustedChatStatus());`；测 1200/4000/800、反馈 2000 及各上限+1、focus 越界、非法历史角色、超深 JSON。
- [ ] 2. `JTest ProviderTest` → 缺受控出口或路由。
- [ ] 3. 固定上游白名单和模型，不跟随重定向；只发模板与服务器参数，默认禁思考；超时、上下文、每任务输入字节/输出 token、单次成本和并发必须有界，缺项拒绝。SSE 静默计时、绝对截止、缓冲终态等价；拒绝后降级仅按任务 6。401 仅未派发可刷新，403 撤权、409 冲突、413 超限、429 配额、503 暂停。假 HTTP 上游验证请求、费用和日志脱敏。
- [ ] 4. `JTest ProviderTest`、S → 所有操作均经过账本，无真实外发。
- [ ] 5. 提交 `feat: 接入受控详解纠正与追问服务`。

## D. Chrome 接入

### Task 9: 浏览器授权与账号入口

**Files:** `chrome-plugin/manifest.json`、C `shared/{manifest.test,protocol}.ts`、`background/{official-auth,official-auth.test,service-worker,config-repository}.ts`、`options/{options.html,options.ts,options.test.ts}`。

**Interfaces:** `OfficialAuth.login(): Promise<string>` 返回 accountId；`access(): Promise<string>` 仅 SW；`logout(): Promise<void>`。设置页只获取脱敏状态与额度，账号命令仅扩展自身设置页可发。

- [ ] 1. `staleCallbackAndSingleFlight`：`expect(refreshCalls).toBe(1); expect(stateAfterLateCallback).toBe('signedOut'); expect(contentReceivedSecrets).toBe(false);`；拒绝源权限、SW 重启、伪造页面命令、错 state 均失败关闭。
- [ ] 2. `CTest official-auth.test.ts` → 缺授权服务。
- [ ] 3. 按任务 3 接 identity 浏览器流程与精确源授权，开发/正式 ID 分开。PKCE 事务一次消费，访问令牌仅内存，刷新令牌受限存储，单飞刷新；退出清本地、远端失败提示网页撤权。模式独立保存，默认保留老配置，说明外发与积分，不自动扫描；新消息同步协议、SW、页面拒绝门及守卫，不放宽 manifest 权限检查。
- [ ] 4. `CTest official-auth.test.ts`、C全 → 授权、拒绝、退出均不泄密，旧直连可用。
- [ ] 5. 提交 `feat: 增加 Chrome 官方服务授权入口`。

### Task 10: Chrome 分流与缓存隔离

**Files:** C `background/{official-client,official-client.test,analysis-service,analysis-cache,service-worker}.ts`、`options/cache-transfer.ts`、`content/session-controller.ts`、`chrome-plugin/tests/{support/fake-official-server,e2e/official.spec}.ts`。

**Interfaces:** `OfficialClient.execute(job: Job, signal: AbortSignal, onDelta: (text:string)=>void): Promise<{requestId:string;text:string}>`；Job 镜像 F。缓存空间为 custom 原库或独立官方账号库。

- [ ] 1. `switchDuringStream`：`expect(oldWrites).toBe(0); expect(exportedOtherAccount).toEqual([]); expect(customTrafficToOfficial).toBe(0);`；另测修复、401 单次、429 不重试、零额度缓存命中、退出清追问。
- [ ] 2. `CTest official-client.test.ts` → 缺官方分流。
- [ ] 3. prompt 构造前分支，官方不读取自配凭据；固定源禁重定向，保留完整返回文本供修复；沿用分片守卫、最终 validator、取消和调度。切换使旧任务代次失效，导出/导入绑定当前区。默认不预载，官方诊断解释和云语音提示不可用，显示余额和本地重置时间。用假官方服务验证 SSE、缓冲及恶意页面。
- [ ] 4. `CTest official-client.test.ts`、C全 → E2E 以请求记录证明无串号与无静默回退。
- [ ] 5. 提交 `feat: 接通 Chrome 官方任务并隔离账号缓存`。

## E. IDEA 接入

### Task 11: 系统浏览器授权和安全存储

**Files:** K `settings/{OfficialAuth,LoopbackCallback,CredentialStore,ProfileRepository,EnglishSyntaxConfigurable}.kt`、KT `settings/OfficialAuthTest.kt`、`integration/SecretIsolationTest.kt`。

**Interfaces:** `suspend fun login(): String` 返回账号 ID，`suspend fun access(): String` 仅宿主，`suspend fun logout(): Unit`；独立服务选择不覆盖现有 profile。

- [ ] 1. `oneCallbackPerGrant`：`assertEquals(1, refreshCalls); assertNull(accountAfterLateCallback); assertFalse(secretInBridge);`；测试错 Host/state、超时、占用端口、取消、退出后复活及设置导出。
- [ ] 2. `KTest OfficialAuthTest` → 缺回环监听。
- [ ] 3. 先独占 127.0.0.1 随机端口再打开系统浏览器，回调只认任务 3 路径和精确 Host，一次成功或超时后关闭；不在 EDT 做 IO。账号隔离 PasswordSafe 键、内存访问令牌和单飞刷新，退出失效事务并删除凭据。设置页明确授权范围、额度与撤权失败处理。
- [ ] 4. `KTest OfficialAuthTest`、K全 → 不泄密，超时无残留端口，已有自配连接绿。
- [ ] 5. 提交 `feat: 接入 IDEA 系统浏览器授权`。

### Task 12: IDEA 分流、换代与缓存

**Files:** K `model/OfficialClient.kt`、`analysis/AnalysisService.kt`、`session/{PreviewSessionManager,PreviewSessionConnector}.kt`、`cache/{AnalysisCache,CacheTransfer}.kt`、KT `integration/OfficialSessionTest.kt`。

**Interfaces:** `suspend fun execute(job: Job, onDelta: (String) -> Unit): OfficialResult`，结果含 requestId 与 text，对应任务 7。取消协程须取消 HTTP 请求。

- [ ] 1. `switchInvalidatesCallbacks`：`assertEquals(0, staleCallbacks); assertEquals(0, otherAccountRows); assertTrue(cancelledChat);`；测试切换时导出、迟到分片、旧追问、普通重复请求及离线缓存。
- [ ] 2. `KTest OfficialSessionTest` → 缺官方传输。
- [ ] 3. 结构化分流先于 prompt；不强制存在自配 profile。任务 10 同款错误与重试策略，官方禁用云朗读，不改本地朗读。切换时停止会话和 chat、换代、清空停靠、不重扫；保留原 SQLite 自配区，按账号分库，退出可选清缓存，导入导出仅当前区。回放 F 和真实假服务链。
- [ ] 4. `KTest OfficialSessionTest`、K全 → 现有 Markdown 路径无回归；沙箱手测登录、撤权及切换，核对当前启动日志，2025.1 基线与已安装 2026 分开记录，缺环境不记通过。
- [ ] 5. 提交 `feat: 接通 IDEA 官方任务和账号缓存隔离`。

## F. 管理与交付

### Task 13: 管理权限、暂停和留存

**Files:** J `admin/{AdminController,AdminSecurity,Retention}.java`、M `V6__audit.sql`、`server/src/main/resources/templates/admin.html`、T `admin/AdminTest.java`。

**Interfaces:** `POST /admin/pause`、`/admin/accounts/{id}/disable`、`/admin/devices/{id}/revoke`、`/admin/policies`；`GET /admin/usage` 只返回汇总。`Retention.purge(Instant now): void`。

- [ ] 1. `pauseBeforeClaim`：`assertEquals(403, learningTokenStatus()); assertEquals(0, claimsAfterPause()); assertFalse(auditContainsBody());`；测无 MFA、CSRF、旧策略覆盖、越权、删除后恢复备份。
- [ ] 2. `JTest AdminTest` → 缺管理端与审计。
- [ ] 3. 独立管理员会话和 MFA、受限入口、变更须审计，失败回滚；阈值告警、停预载、全停逐级执行。清理来源标识 24h、安全事件 30d、已决幂等 48h、去标识流水和审计 90d；注销立即撤销全部设备并删除身份映射，保留最小恢复删除标志直到备份过期。无查看正文和密钥能力。
- [ ] 4. `JTest AdminTest`、S → 暂停和并发派发可按事务先后核对，管理员动作可追溯。
- [ ] 5. 提交 `feat: 管理服务预算与账号安全生命周期`。

### Task 14: 隔离部署与上线审批

**Files:** `server/Dockerfile`、`deploy/{compose.yaml,check.sh,restore-check.sh,proxy.conf.example}`、`PRIVACY.md`、`CHANGELOG.md`、`docs/architecture/{overview,modules,protocol,model-pipeline,rendering,build-test-release,invariants}.md`。

**Interfaces:** `docker compose -f deploy/compose.yaml config --quiet`；`bash deploy/check.sh` 和 `bash deploy/restore-check.sh` 仅针对隔离测试栈，拒绝生产目标。

- [ ] 1. `closedByDefault`：`test "$unbudgeted_dispatches" -eq 0`、`test "$public_db_ports" -eq 0`、`test "$restored_deleted_accounts" -eq 0`；验证代理不缓存流、脱敏日志、限流和旧站点路由不变。
- [ ] 2. 运行两脚本 → 无部署配置时非零，不能缺环境跳过。
- [ ] 3. 先只读确认现有反代类型，再给出相应子域名片段；独立网络、卷、CPU/内存/日志限额、健康检查、只读挂载秘密、可信代理及加密备份滚动 30 天。演练恢复后重放删除，演练关闭官方路由而不影响直连。更新两种模式的披露、插件权限、邮件、供应商、跨境和留存说明；未确认运营事实不得发布。
- [ ] 4. Compose 校验、两脚本、S、C全、K全、docs:drift → 记录结果。另取授权后才可用隔离账号小额实测 DeepSeek 计费上界及账单，核定域名、地区、额度、邮件预算、模型和停服阈值。未确认、无法对账或缺供应商硬上限时保持关停，不视为已上线。
- [ ] 5. 提交 `ops: 增加官方服务隔离部署与恢复验收`。生产操作、推送和发版另行批准。
