# 模块地图

`syntax-portal/src/ConfirmDialog.vue` 统一后台主动操作的页内确认（切换模型、保存分配、服务控制、离开和退出等）。普通保存不额外确认；付费和密钥操作用专项页内对话框。只有浏览器自身离开页面的 `beforeunload` 保护可使用系统提示。

`syntax-portal/src/model-prices.ts` 保存离线参考单价和官方出处，按供应商、API 地址和精确型号匹配。`ProfileEditor.vue` 只在新选型号和主动恢复时应用；`provider-presets.test.ts` 核验目录与自定义地址隔离。

`syntax-portal/src/display.ts` 统一后台的人民币精度、功能名称与受控诊断文案，`display.test.ts` 覆盖微元金额及未知文本隔离。仅用于展示，不修改账本或请求参数。

- 多模型后端 `syntax-api`：V14 在 `model_draft` 追加逻辑配置与不可变状态，`model_latest` 按配置取最新。`ai/ManagedProfiles` 负责管理、版本绑定和价格，`ModelDrafts` 保留旧版 AAD，`PublicHttps` 使用 Apache HttpClient 5 锁定公网 DNS 地址并复核 TLS 对端，`CompatibleProvider` 共用 SSE/缓冲解析。保存不写活动指针或验证结果。

V17 `syntax-portal/src/Requests.vue` 提供调用记录表格、组合筛选、分页和详情，`Requests.test.ts` 验证筛选与费用。旧 `LocalConsole.java` 仅保留管理员跳转和诊断映射，不再提供独立模板或写接口；`identity/ManagementApi` 复核权限，`LocalManagement.requests` 单次查询请求及尝试。`V13__recent_requests.sql` 添加游标索引与可空试解析校验位，旧记录不推断。`Ledger.summary` 区分个人和站点限制，供概览、账号页及 Chrome 共用。

W04 `syntax-portal/src/Trial.vue` 展示单次报价和拆解；`src/learning.ts` 与 `worker.mjs` 复用 Chrome 语言模块。`ai/AdminTrial.java` 在服务端构造、结算并验证受限任务；`V12__admin_trial.sql` 区分无设备 ADMIN 和普通请求，持久化全停及成功证据。

`syntax-api` 的 `ai/LearningQueue.java` 负责学习请求的有界等待、用户轮转和优先级；`Gateway.java` 复核路由、额度与准入，`GatewayController.java` 处理等待连接和心跳。管理员试调不进入学习队列。

V18 `syntax-portal/src/Dashboard.vue` 展示今日运营数据，`ServiceControls.vue` 管理启停与开放范围；`Models.vue` 管理默认及独立任务分配；`Quota.vue` 管理积分、预算、限流。`Dashboard.test.ts`、`Models.test.ts`、`Trial.test.ts` 覆盖页面职责；`V18__verification_source.sql` 关联原始付费验证证据。`ManagementApi` 调用 `OfficialService` 原子切换，`Admission` 动态读取策略。`V11__managed_quota.sql` 增加六窗、验证证据、活动模型引用及一次性标记；`V15__model_routes.sql` 增加四项覆盖、供应商授权范围及请求价格快照；`deploy/bootstrap-unused-v15.sql` 只供 `real-local.sh bootstrap-unused` 核验未使用旧卷，网页 `identity/LocalKeyBootstrap` 经 `real-local.sh web-proof` 校验原卷和集群身份，在 JDBC 独立事务中锁表并消耗同一许可；两条路径共用 `local-master.py` 独占发放两把独立密钥。

V15 `syntax-portal/src/Models.vue` 负责列表与安全初始化，`ProfileEditor.vue` 管理只写凭据、参数、探测与版本操作；`Trial.vue` 核对配置及价格版本，`Models.vue` 合并当前与候选版本、发布任务分配，`Requests.vue` 展示用量快照。复用 App 会话与 api.ts；`syntax-api` 的 `ai/ModelMaster.java` 仅读取外置或本机私有主密钥，`ai/ModelDrafts.java` 管理固定目录、加密、版本冲突和按版本构造受限供应商。`V10__model_drafts.sql` 只追加，独立于派发；`deploy/local-master.py` 由 real-local.sh 在检查本机卷后调用。

W01 独立工程 `syntax-portal/`：`src/main.ts` 挂载 `App.vue`（会话、授权轮询和失效清屏），`api.ts` 负责同源读写与响应校验，`Dashboard.vue` 与 `style.css` 呈现只读状态、下一步和人民币预算。`App.test.ts` 测状态分支；`browser.mjs` 由 Java 测试夹具 `PortalBrowser.java` 拉起，验证生产构建与真实 Spring 会话。

W01 `syntax-api` 的 `identity/LocalManagement.java` 统一旧 `LocalConsole` 与 `ManagementApi.java` 的信任边界、GitHub 白名单登录会话及账本快照；`ManagementApi` 只提供本机 JSON、登录跳转和 `PortalFiles.java` 受限读取的独立构建，不打包前端。`LoginController` 在 pending 中区分管理与读者回跳。

`syntax-api/Dockerfile` 仅打包 Java 21 bootJar。`deploy/compose.yaml` 编排一次性假数据环境；`proxy.conf.example` 是 Nginx 示例而非现网配置；`check.sh` 负责栈生命周期与入口探针，临时编译 `deploy/DispatchDrill.java`（不进 bootJar），在一次性容器内用真实 core HTTP 请求对比缺策略与有预算时回环假上游的收包数（0/1），另验账本结算与预留归零；`restore-check.sh` 复用该生命周期，在离线副本上验证删除重放。

每个源文件一行职责。**绝大多数 `*.ts` 旁边都有同名 `*.test.ts`**(下表不重复列出),想知道某模块的确切行为,读它的测试比读实现快。

以下各表的路径都相对于 `chrome-plugin/`(intellij-plugin 一节除外)。三个例外:`shared/errors.ts` 与 `shared/versions.ts` 是纯常量,没有测试;`content/content-script.ts` 的测试在 `content/session-controller.test.ts` 里(`ContentScriptRouter` 与 `isRuntimeResponse` 两组)。反过来,`shared/manifest.test.ts` 与 `language/teaching-sentences.test.ts` 没有对应的实现文件——它们钉的是仓库里的 JSON。

## syntax-api —— 独立 Java 21 服务

- `db/migration/V8__local_trial.sql`：活动范围、请求代次及 TRIAL 审计；`identity/IdentityService.java` 提供当前绑定锁，`ai/OfficialService.java` 切换范围，`quota/Ledger.java` 在预留与每次认领时复核。

- `admin/AdminSecurity.java`：独立管理链、直连客户端证书与密码、Redis 会话。`admin/AdminController.java`、`templates/admin.html`：汇总、策略切换、暂停和撤权，变更同事务审计。
- `admin/Retention.java`、`db/migration/V6__audit.sql`：启动重放注销、定时清理、去标识归档、预算分级与告警。

`syntax-api/settings.gradle` 和 `syntax-api/build.gradle` 自成工程，依赖版本锁在 `syntax-api/gradle.lockfile`，不加载根工程。Java 文件相对 `syntax-api/src/main/java/dev/codetui/syntax/`：

- `Server.java`：Spring Boot 入口、空响应存活检查，不启用默认用户，默认关闭请求详情和 Web 调试日志。
- `security/SecurityConfig.java`：网页白名单链启用会话、CSRF；无状态兜底链不接受网页 Cookie，放行 `GET /health/live` 和自行校验 Bearer 的 `GET /api/v1/me`、`GET /api/v1/quota`、`POST /api/v1/ai/{core,repair,detail,sentence-details,correction,chat}`，其余默认 401（含 `/login`、`/logout`）。
- `ai/GatewayController.java`：`requireLearningDevice` 校验 learning 并取设备端别，限长解码与 SSE/JSON 响应。`ai/Gateway.java`：准入、模板、预留、认领、中断和结算；`ai/Provider.java` 分离无 I/O 准备和按次传输。
- `ai/TaskRules.java`：任务与模型上界。`ai/CompatibleProvider.java`：固定 HTTPS Flash 出口和回环测试适配器，提取文本及用量。`ai/OfficialService.java`：开通配置、审计初始化、匹配不可变价格与汇总服务状态。
- `ai/RepairChain.java`、`db/migration/V5__repair.sql`：原子更新唯一可修复父请求，core 两轮、纠正一轮，短存输入摘要与输出摘要。
- `quota/QuotaController.java`：只认 `quota.read` 设备令牌，返回当前账号 `{remaining,reserved,resetAt,policyVersion,serviceStatus}`，重置时间为下一 UTC 午夜。
- `quota/Ledger.java`、`quota/PricePolicy.java`、`db/migration/V4__ledger.sql`：版本化上界定价、全站/账号/追问日桶、幂等预留、首次及降级认领与只追加流水；详见 model-pipeline。
- `quota/Admission.java`：Redis Lua 速率窗及限时并发租约。`quota/Settlement.java`、`quota/Recovery.java`、`db/migration/V4_1__settlement.sql`：按尝试结算、对账、断流暂停和定时释放。
- `security/OAuthConfig.java`：Spring Security 7.1.3 授权服务器，仅 `/oauth2/authorize`（GET 发起、POST 确认或取消，独立 CSRF）、POST `/oauth2/token`、POST `/oauth2/revoke`。公开客户端 `idea` 限 `http://127.0.0.1:{1..65535}/oauth/callback`，`chrome` 限 `https://{oauth.chrome-id}.chromiumapp.org/oauth/callback`（按环境配置单个扩展 ID，缺省不注册 Chrome）；授权码及 S256 由框架签发校验，换码回调逐字一致。NONE 客户端刷新和撤销按 client_id 与令牌摘要绑定，不使用共享秘密。
- `security/TokenStore.java`：单实例内存保存框架待确认请求（5 分钟）、一次性授权码摘要（60 秒）；合计上限 4096 条，按到期时间回收，满时拒绝新请求，已受理的确认不另占名额。重启中断的授权须重来，不影响已发设备。多实例上线前需共享短期授权状态或保证请求亲和。
- `security/DeviceSessionService.java`、`db/migration/V3__devices.sql`：PostgreSQL 保存不透明令牌 SHA-256 摘要。`require(token,scope)` 逐请求验证账号、设备、期限和权限，返回内部 `Principal(accountId,deviceId)`。访问 10 分钟，刷新族绝对 30 天，轮换同时替换访问令牌；按设备锁行，旧刷新摘要命中先提交撤族再返回 invalid_grant。客户端须单飞，丢响应重新授权，不重试旧令牌。
- `identity/AccountController.java`、`templates/{consent,account}.html`：`/consent` 从授权记录读取账号对应的客户端及权限（learning、quota.read），每次确认；`/account` 显示登录与设备时间，POST `/account/{revoke,logout,delete}` 分别撤本人设备、退出网页、注销并移除身份和撤销全设备。`/api/v1/me` 要求 learning。
- `identity/LoginController.java`、`templates/login.html`：GET `/login/page`；POST `/login/email/start` 统一跳转，POST `/login/email/verify` 验证。已登录 POST `/login/bind` 开始 5 分钟绑定流程，先重验原身份，再验另一方。开始绑定及每次成功验证均换会话 ID，验证码不能跨步骤复用。`application.properties` 限本站 Secure、HttpOnly、SameSite=Lax、仅 Cookie 跟踪。
- `identity/GithubLogin.java`：POST `/login/github`，GET `/login/github/callback`，Spring Security 授权码 + PKCE、会话单次 state，无额外 scope；取数字 ID 即丢弃令牌。`login.github.{id,secret,authorize,token,user,callback}` 缺一禁用，地址仅可信配置，HTTP 仅限 127.0.0.1 的本机回调和回环测试。
- `identity/LocalConsole.java`：单一 local profile 下复核白名单管理员，旧地址只跳转后台；`identity/AccountController.java` 同时提供首页与静态试读 `templates/{home,sample}.html`、本人账本状态和当前 GitHub 登录数字 ID，页面共享 `static/site.css`。试读仅引导实际插件操作，不签发设备。`deploy/real-local-test.py` 沙箱回归交互命令。
- 正式本机登录：`deploy/real-local.sh` + `deploy/real-local.yaml` 隔离持久数据；`application-local.properties` 只在 local profile 指定回环端口、独立非 Secure Cookie、固定 Chrome ID 与 GitHub 端点。登录页按渠道配置显示表单；GitHub 取消、过期、失败保留 403 并提供重试，管理登录成功回 `/manage`，读者登录优先恢复 `/oauth2/authorize`，否则进入 `/account`。生产默认 Cookie 不变。
- 仅本机联调：`syntax-api/src/test/java/local/Demo.java` 启动真实 Server、进程内邮件收件箱和本地预算；`DemoModel.java` 实现 Provider；`syntax-api/src/test/resources/local/demo.properties` 仅由测试入口显式载入。`deploy/local.sh` 管理 `local.yaml` 的独立栈，`local.conf` 按端口隔离应用与收件箱，`local-test.mjs` 验证双客户端 HTTP 链路。
- `identity/IdentityService.java`：按已验证的供应方和 subject 解析内部账号 UUID，不按 GitHub 邮箱合并，绑定冲突拒绝。
- `identity/MailSender.java`：仅配置 Spring Mail 通道、`login.from`、`login.key`（至少 32 字符随机秘密）、正数 `login.budget`（每日封数）才发；SMTP 要求 STARTTLS。
- `identity/LoginLimits.java`：PostgreSQL 事务先占额度，发送失败不退；UTC 日邮箱/IP/全站发送 10/30/min(预算,10000)，尝试 50/150/100000，IP 取直接来源。60 秒重发，六位码只存会话与邮箱绑定的 HMAC，5 分钟、5 错失效，行锁消费。
- `db/migration/V2__login.sql`：保留原 bigint 外键，增加唯一 UUID、验证码与每日计数表。
- `syntax-api/src/main/resources/db/migration/V1__identity.sql`：账号与身份绑定，`(provider, subject)` 联合主键，账号外键。

## chrome-plugin/src/shared —— 两侧共用的契约

| 文件               | 职责                                               | 关键导出                                                                                                                                                                                                                                |
| ------------------ | -------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `protocol.ts`      | 扩展内部消息的**唯一真相**:类型定义 + 运行时守卫   | `RequestMessage` / `ResponseMessage` / `SessionStatus` / `CoreStreamPush` / `DetailStreamPush` / `isRequestMessage` / `isCoreStreamPush` / `isDetailStreamPush` / `isSessionComplete` / `MAX_SENTENCES_PER_REQUEST`(=6) / `assertNever` |
| `grammar.ts`       | 语法角色枚举与分析结果的数据模型                   | `GrammarRole`(17 个语法角色) / `GRAMMAR_LABELS`(中文标签) / `Token` / `TokenRange` / `CoreComponent` / `CoreAnalysis` / `DetailStructure` / `DetailAnalysis`                                                                                    |
| `errors.ts`        | 全部错误码                                         | `ERROR_CODES`(13 个) / `ExtensionError`                                                                                                                                                                                                 |
| `versions.ts`      | 四个版本常量                                       | `MESSAGE_VERSION` / `CORE_SCHEMA_VERSION` / `CORE_PROMPT_VERSION` / `DETAIL_PROMPT_VERSION`                                                                                                                                             |
| `manifest.test.ts` | 钉住 manifest 的权限形态、快捷键、图标、版本一致性 | —                                                                                                                                                                                                                                       |

## chrome-plugin/src/language —— 纯函数,无 DOM、无 chrome API

| 文件                            | 职责                                                                                                                                                                                                                                            |
| ------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `segmenter.ts`                  | `segmentBlock()` 用跨 TS/Kotlin 一致的自定义候选边界分句，合并缩写/initials/列表标号，并把无实词前片向后、尾片向前合并；`tokenize()` 仅把白名单点号缩写、数字、URL、邮箱等语言整体切成单 Token，不合并通用 initials 链；另有无损还原与稳定句 ID |
| `indexed-components.ts`         | validator 内部的诊断坐标载体：`rawComponentEntries()` 先记录原始下标再排除纯标点成分（判据与旧过滤逐条等价），`toIndexed()` 只留成功解析项。**rawIndex 只进错误路径，不进返回给渲染与缓存的 components**——否则 repair prompt 的错误会指向模型所见 JSON 的隔壁成分 |
| `analysis-validator.ts`         | `validateCoreBatch()` / `validateDetail()`——模型输出的最终裁判：结构/覆盖率/安全校验，以及十六条本地语法粒度硬约束（连续相邻谓语、单词白名单介词、废弃的 `COORDINATE_CLAUSE`、至少含 FANBOYS 的连词、短语角色吞从属连词、谓语首词是限定词/主格代词、谓语内部含限定词、从属连词引导的并列分句、单成分包住整句并对片段角色设 10 实词上限、单词从句、主语从句引导词闭集、定语从句后紧跟其宾语/表语、名词性成分吞入后置 `of` 短语、成分以必带宾语介词收尾、`FRAGMENT_HEAD` 至多一个、`FRAGMENT_HEAD` 不与分句级角色混用）；错误文案直接供 repair prompt 使用                        |
| `core-gold-annotations.test.ts` | 校验黄金标注集使用生产 tokenizer、合法角色与区间，并让每个非标点 Token 恰好覆盖一次；只做离线 fixture 自洽检查，不调用模型                                                                                                                      |
| `teaching-sentences.test.ts`    | 校验 `tests/fixtures/teaching-sentences.json`(chrome-plugin 内)教学语料的结构不变量(12 类 × 3 句、分句、无损分词、词元数)。**刻意不断言任何模型答案**                                                                                           |

双端 AnalysisValidator 的 bare-preposition 检查只使用保守的高把握“必须带宾语”白名单并跳过 `CONJUNCTION`；grammar 只受 range/role/translation 可用、区间句内、有序不重叠、非纯标点这些结构条件把关，unknown field、translation too long、sentenceId 等非结构错误不阻断同轮诊断。Kotlin `language/AnalysisValidator.kt` 与本表 TS 模块保持判据和英文错误文案逐字一致。

## chrome-plugin/src/background —— Service Worker 世界

| 文件                           | 职责                                                                                                                                                                    |
| ------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `service-worker.ts`            | 消息路由、来源与权限门、脱敏、`activeTabs` 持久化、端口管理、右键菜单 / 快捷键 / 图标点击的监听器注册、依赖装配                                                         |
| `analysis-service.ts`          | **核心编排**:缓存查找 → 按端点分块 → 提示词 → 调度 → 校验 → core 至多两轮修复(每轮仅剩余失败句) → 写缓存。同时实现 `lookupCore` / `lookupDetail`(纯缓存)与 `analyzeSentenceDetails`(整句预载)。**译文质量门**(含 Han、拒回显)与 grammar 门同轮返回,进同一修复配额   |
| `repair-errors.ts`             | `groupRepairErrors()` 把逐句校验错误按 sentenceId 重新分组进 repair prompt(含 missing/duplicate 的四类路径与 rawOccurrence)——验证器按句单独调用,错误路径恒以 `sentences[0]` 起,不分组则多句 repair 的错误全部挤在第 0 句下,模型无从定位(真机 47/108 个 repair 如此) |
| `openai-compatible-adapter.ts` | HTTP 层:请求体构造、鉴权头、超时(流式为静默超时)、HTTP 错误映射、**三种能力降级**、流式读取                                                                             |
| `request-scheduler.ts`         | 通用优先级调度器:5 档优先级、`concurrency` / `backgroundConcurrency`、同 key 去重、可重试错误的指数退避、按 `documentId` 批量取消                                       |
| `analysis-cache.ts`            | IndexedDB(`english-syntax-learning-v1`,v2,三个 store:core/detail/correction)+ LRU 限额 + 导入导出;缓存键工厂 `createCoreCacheKey` / `createCorrectionCacheKey`          |
| `official-client.ts` | Chrome 六任务 DTO、幂等请求、SSE 与缓冲终态；`official-client.test.ts` 覆盖修复、分区和重试门 |
| `official-auth.ts` | SW 专用浏览器授权、账号和额度查询、刷新单飞、离线分区定位与撤权；`official-auth.test.ts` 用假服务验证 |
| `config-repository.ts`         | `chrome.storage.local` 里的 profile 与全局开关的读写与校验;`ModelProfile` 类型定义在这里                                                                                |
| `prompts.ts`                   | 全部提示词的构造与**序列化策略**(紧凑 JSON、精简 Token 载荷)                                                                                                            |
| `base-url.ts`                  | `normalizeBaseUrl`(强制 HTTPS,localhost 例外)/ `chatCompletionsUrl` / `hostPermissionPattern` / `isLoopbackBaseUrl`                                                     |
| `sse.ts`                       | 极简 SSE 解码器:只处理 `data:` 字段、空行边界、注释、CRLF,跨 chunk 缓冲半行                                                                                             |
| `core-stream-parser.ts`        | 从**还在流式中的** core 信封里逐个抠出闭合的 component,并归属到正确的 `sentenceId`                                                                                      |
| `detail-stream-parser.ts`      | 同上,但针对 detail 信封的 `structures[]`(信封是扁的,不需要归属;`focus` 对象在 `structures` 之前,所以必须按 key 判定而非数括号深度)                                      |
| `lenient-json.ts`              | 截断 JSON 抢救:按词法找到最后一个完整值、补齐未闭合括号。与 Kotlin `LenientJson.kt` 逐字对齐,向量在 `shared-fixtures/truncated-json-salvage.json`                       |

## chrome-plugin/src/content —— 页面世界

| 文件                       | 职责                                                                                                                                                         |
| -------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `content-script.ts`        | 三件事:①`ContentScriptRouter` 路由 SW 下发的页面命令;②`ChromeRuntimeTransport` 传输层(sendMessage + 端口 + 重连);③`isRuntimeResponse()` **响应守卫**         |
| `session-controller.ts`    | **最重的一个文件**:会话状态机、块与句的注册、相位流转、合批窗口、发请求与版本守卫、详解 / 纠正交互、追问对话接线(`syntax-chat-request` → `openChat`/`askChat`,`CHAT_STREAM` 分发;`askChat` 经 `chat-surroundings` 按文档序取本段±1 的段落上下文,轻量会话合并一次性只读扫描缓存,`stop()` 作废;按句停靠的重开恢复存储(LRU 8)+「新对话」重置)、MutationObserver、断线重连、状态上报                     |
| `page-inventory.ts`        | **页面语义清单**:枚举安全可读的英文语义单元(标题/正文/列表/定义/表格/图注/脚注/文献题名),分类型门槛 + principal root + 父子去重,给每个单元「自动分析或稳定排除原因」的结局;`scanDocument` 只取其 `automatic` 投影。fixtures: `tests/fixtures/page-inventory/*.json` 全等钉住 |
| `readable-dom-text.ts`     | 科学 DOM 文本归一化:普通文本按序、`<math>` 一律读**可见 MathML 文本**(alttext 是 TeX 源码,已弃用)、annotation/annotation-xml/mphantom/assistive 不重复、math 内隐藏子树阻断、Unicode 空白折叠;不解析 TeX、不翻译公式。输出是表示树的文本线性化,只保证线性化文本可逆,不保证源公式可逆            |
| `document-scanner.ts`      | `scanDocument()` = `page-inventory` 的 **automatic 投影**;`nearestSafeBlock()` 走显式手势路径(不设长度/正文容器门槛,英文占比仍适用)。**两者的取舍刻意不同**                  |
| `hover-target.ts`          | 「鼠标指着谁」:查 `:is(:hover)` 取链尾(裸 `:hover` 在 quirks 页面恒为空集),链空才用记着的最后指针位置 `elementFromPoint` 兜底。装载即挂,冷启动快捷键才有坐标 |
| `viewport-observer.ts`     | `IntersectionObserver`(`rootMargin: 100%`)包一层,不支持时退回 scroll/resize + rAF 轮询;`isVisible()` 供优先级判定                                            |
| `learning-block.ts`        | Shadow DOM 卡片:三行成分、角色配色、并列分句编号、标点归属、详解面板的插入位置与内容、失败 / 跳过 / 重试的渲染                                               |
| `speech.ts`                | 朗读门面:`speechSynthesis` 窄封装(依赖注入、en-US 保底 + 本地语音优先挑选、打断 / 停止语义、晚到 onend 守卫);环境无语音返回 null,UI 隐藏朗读按钮;`createCloudSpeaker` 云端单例(TTS_SYNTHESIZE→Audio、代际作废、回落本地)                 |
| `block-replacement.ts`     | **可逆替换**:给原元素加一个唯一 hide class + 注入对应 `display:none` 样式,卡片插在其后;`restore()` 精确还原(包括原本没有 `class` 属性时删掉空 `class`)       |
| `block-activity-marker.ts` | 段落"正在解析"的蓝色竖条。**用 data 属性 + inset box-shadow**,不用 class、不用 border                                                                        |
| `block-diagnosis.ts`       | 段落诊断**证据采集**:`resolveDiagnosisTarget()` 按 spec D1 三优先级定落点(选区锚点 → 右键落点 → `body`,扩展自身元素上溯并排除 `<html>` 上的 ready 标记),`diagnoseElement()` 汇集 inventory/explicit/逐门判定/文本度量/分句分词/请求可行性/会话快照成 `BlockDiagnosis`(URL 去 query/fragment、outerHTML 截断 200 + 脱敏表单值属性);判定全部调生产函数,不复制判据 |
| `detail-prefetcher.ts`     | 详解预载队列:按句去重、并发 2、暂停 / 恢复、块失效时丢弃、成分级计数(total / ready / failed)                                                                 |
| `progress-pill.ts`         | 页面右下角进度胶囊。纯展示,从不发命令                                                                                                                        |
| `diagnosis-panel.ts`       | 段落诊断面板(host + open shadow root,结构照 progress-pill,但面板本身可交互):本地证据(逐门表格)立即渲染,模型解释段按 requestId 防过期(`updateModel` 对不匹配的 requestId 直接忽略),隐私两句常驻;`report()` 点击复制时才经 `formatDiagnosisReport` 组装 markdown,剪贴板被拒时降级为已全选的只读 textarea |
| `chat-panel.ts`            | 追问对话浮层(host + open shadow root,工艺照 diagnosis-panel:固定右下 `bottom:84px`、与 diagnosis-panel 的 64px 错开、惰性挂载):顶部锚定句摘要行、气泡流(assistant 走受限 markdown 渲染、user/error 纯文本 `pre-wrap`)、Enter 发送 / Shift+Enter 换行 / 发送中禁用;`renderStreamedText` 按 conversationId **全量替换**当前回答气泡(与 SW 推送的「累积全量」形状配套,静默重试无害),无进行中轮次时忽略迟到分片(不建新泡);`currentConversation()` 按与 SW 兜底同单位裁剪历史(ChatTurn 项 ≤ 6、总字符 ≤ 8000,从最旧丢起)且不含已提交未回答的悬空用户轮;重开恢复三件(`activeConversation()` 未裁剪快照 / `restoreHistory()` 重画 / `dispose` 前触发的 `onClose` 钩子)+ 头部「新对话」按钮(只派发 `onNewConversation`,清态归 controller) |
| `chat-markdown.ts`         | 追问气泡的受限 markdown 渲染器(2026-11-27 spec):子集 = 分段 / 六级内标题(统一 h4)/ 无序+有序列表 / 围栏代码块 / 引用 / 粗体 / 斜体 / 行内代码 / 段内换行;链接、嵌套列表、表格、`_` 强调一律原样显示。**只经 `createElement`/`textContent`,绝无 innerHTML**(模型输出的原始 HTML 天然变字面文本,XSS 面与纯文本持平);只渲染 assistant 气泡;流式中途的未闭合 `**` 字面显示、未闭合 ``` 围栏按代码块渲染到结尾。产出只用语义标签不发 class,样式活在 chat-panel 的 STYLES(`.message.assistant` 后代选择器) |
| `chat-surroundings.ts`     | 追问对话段落级上下文的**纯函数**(2026-11-28 spec):`documentOrderedNeighbors()` 把 candidates ∪ current 按 `compareDocumentPosition` 排文档序取 ±1(current 脱 DOM 则两项不置;不用 Map 插入序——升级/重插会错位)、`capSurroundingBefore/After/Current()`(1200 保尾 / 800 保头 / 4000 句锚窗口,`…` U+2026 仅标真截断且**计入封顶**——截断产出恒 ≤ cap,与 SW 守卫「length ≤ cap」一致)、`buildChatSurroundings()`(邻段缺省不置键)。封顶常量 import 自 `shared/protocol.ts`;IntelliJ web 侧 `resources/web/chat-surroundings.ts` 逐函数镜像,改这里须同步 |

## chrome-plugin/src/popup / src/options —— 扩展 UI

`shared/learning-status.ts` 供两页共用：将授权与服务快照映射为可读文案、登录或缓存引导。popup 手势请求单源权限；options 按模式显示表单并承接授权结果。

| 文件                          | 职责                                                                                                                                        |
| ----------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| `popup/popup.ts`              | 登录前原页操作引导、授权后弹窗内状态刷新、主按钮文案与命令映射、次按钮「恢复网页原文」、会话活跃时 1 秒轮询状态、纯缓存模式的引导文案                                           |
| `popup/popup.html` `.css`     | 挂载点与样式                                                                                                                                |
| `options/options.ts`          | profile 增改 / 切换启用 / 测试连接、缓存统计 / 上限 / 清空 / 导入导出、两个开关(预载详解、流式渲染)、把 provider 错误翻译成可操作的中文提示 |
| `options/cache-transfer.ts`   | 缓存导出文件的格式定义与导入校验(格式 / schema 版本 / 键形状)                                                                               |
| `options/options.html` `.css` | 挂载点与样式                                                                                                                                |

## intellij-plugin —— IntelliJ IDEA Markdown 预览插件(第二运行时)

本节路径相对于 `intellij-plugin/`。除 Kotlin/Gradle 工程外,该子目录还有**自己的 npm 工程**(`package.json` / `vitest.config.ts` / `tsconfig.json`):`resources/web/` 的 TS 测试在 `intellij-plugin/` 里 `npm ci && npm test` 独立跑,不依赖 chrome-plugin 的依赖。

| 路径                                                  | 职责                                                                                                                                                                                                                             |
| ----------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `domain/Domain.kt`                                    | Kotlin 领域模型:Token/SentenceInput/CoreAnalysis/DetailAnalysis/错误码,与 TS 契约同构                                                                                                                                            |
| `language/Segmenter.kt`                               | 分句分词(与 TS `segmenter.ts` 同规则,共享向量钉住)                                                                                                                                                                               |
| `language/IndexedComponents.kt`                      | 诊断坐标载体(与 TS `indexed-components.ts` 同构)                                                                                                                                                                                 |
| `language/AnalysisValidator.kt`                       | 模型输出校验(与 TS `analysis-validator.ts` 同规则)                                                                                                                                                                               |
| `analysis/RepairErrors.kt`                             | repair 错误按句分组(与 TS `repair-errors.ts` 同构)                                                                                                                                                                               |                                                                                                                                                                               |
| `model/Prompts.kt`                                    | core/detail/修复/chat/correction prompt 构造(chat 与 correction 首行均为函数内字面量,不进 first-lines 契约;correction 修复轮收平铺 errors),serialize 不缩进                                                                                                                              |
| `model/BaseUrl.kt`                                    | URL 规范化与 loopback 判定(决定每请求句数上限)                                                                                                                                                                                   |
| `model/OpenAiCompatibleClient.kt`                     | OpenAI 兼容客户端:缓冲/流式/JSON Schema 降级/reasoning 降级;chat 用的文本双路径 `completeText`/`completeTextStreaming`(不做 response_format 嗅探,reasoning 降级两条路径都接线)                                               |
| `model/SseDecoder.kt`                                 | SSE 逐块解码(静默超时重置)                                                                                                                                                                                                       |
| `model/CoreStreamParser.kt`                           | core 流式增量解析(暂定成分)                                                                                                                                                                                                      |
| `model/DetailStreamParser.kt`                         | detail 流式增量解析(暂定结构)                                                                                                                                                                                                    |
| `model/StreamJsonSupport.kt`                          | 流式能力降级位持久化                                                                                                                                                                                                             |
| `model/LenientJson.kt`                                | 截断 JSON 抢救,与 TS `lenient-json.ts` 逐字对齐(共用同一批向量)                                                                                                                                                                  |
| `settings/ProfileState.kt`                            | Profile 持久化状态(JsonSchemaSupport 等降级位)                                                                                                                                                                                   |
| `settings/TtsSourceRepository.kt`                            | 云端朗读语音源持久化:非密钥进 ProfileState(`tts*` 字段),apiKey 只进 PasswordSafe(固定条目 `tts-source`);load 组装 TtsSourceConfig,save 三态密钥(null 保留/blank 删/覆写) |
| `model/OfficialClient.kt` | IDEA 结构化任务、幂等键、SSE/缓冲回执、静默超时与拒绝重放；`integration/OfficialSessionTest.kt` 使用回环假服务 |
| `PluginServices.kt` 内的 `ServiceRoutes` | 绑定服务、账号代次、SQLite 分区和会话分析端口，设置页复用分区快照 |
| `settings/OfficialAuth.kt` | 宿主 OAuth、PasswordSafe 轮换、代次、服务选择、额度与只读门；ServiceView 给设置页唯一主操作；生产无默认源 |
| `settings/LoopbackCallback.kt` | 单次 IPv4 回环授权码监听与校验 |
| `settings/ProfileRepository.kt`                       | Profile 仓库:敏感字段走 CredentialStore(PasswordSafe)                                                                                                                                                                            |
| `settings/CredentialStore.kt`                         | 凭据存储抽象:密钥只进 PasswordSafe,永不入 state                                                                                                                                                                                  |
| `settings/EnglishSyntaxConfigurable.kt`               | 设置页 UI:Profile/行为配置、缓存统计与二次确认清空、缓存导入导出入口(FileChooser 对话框在 EDT,序列化与文件读写经 BackgroundDispatcher 后台执行,结果 balloon)、profile 启用/保存后经 ProfileRefresh 刷新已开会话快照;F6 AUTH_FAILED 暂停的解除入口(保存后凭据指纹比较经 BackgroundDispatcher 后台执行、测试连接成功无条件解除、profile 删除清理,经 PauseControl seam)                                                |
| `scheduler/RequestScheduler.kt`                       | 优先级调度器:一请求一槽位、jumpQueue、backgroundConcurrency、按 document 取消(与 Chrome 端同名对应)                                                                                                                              |
| `tts/CloudSpeechSpeaker.kt`                             | 云端朗读 Speaker:speak 即返(后台协程)、配置懒读+5s 缓存、失败回落 fallback、双失败 onSpeakError;`HttpTtsFetcher`(java.net.http /audio/speech wav)、`JavaClipFactory`(内存 AudioInputStream 直开 Clip) |
| `tts/SpeechSpeaker.kt`                                  | 朗读执行器 seam(`SpeechSpeaker` interface + `ProcessSpeechSpeaker`):分平台系统 TTS(macOS `say` 带白名单挑语音/Windows PowerShell System.Speech/Linux spd-say→espeak)、进程生命周期(新朗读先销毁旧进程、stop/shutdown);`CommandExecutor` seam 供测试注入                                                                 |
| `cache/CacheKeys.kt`                                  | 跨端一致的缓存键(SHA-256,共享向量钉住)                                                                                                                                                                                           |
| `cache/AnalysisCache.kt`                              | SQLite 缓存:跨 store LRU、单调时间戳、导入合并                                                                                                                                                                                   |
| `cache/CacheTransfer.kt`                              | 与 Chrome 扩展互通的导出/导入(格式头/schema 校验)                                                                                                                                                                                |
| `analysis/AnalysisTasks.kt` | 模型任务适配：自配提示词与平台受控请求、流式回调、修复回执；对应 Chrome `analysis-service.ts` 内的 `ModelTasks`。 |
| `analysis/AnalysisService.kt`                         | 编排:查缓存→分块→调度→校验→core 至多两轮修复(每轮仅剩余失败句)→写缓存;译文质量门(含 Han、拒回显)与 Chrome 端同款;`chat` 为骨架外旁路(无缓存无修复,`${documentId}:chat` 命名空间 + 按轮 cacheKey);`analyzeWithFeedback` 为纠正旁路(无缓存、至多一轮修复、`USER_RETRY` 档、cacheKey 掺 feedback 哈希);AnalysisServicePort 供测试替换                                    |
| `bridge/BridgeProtocol.kt`                            | JCEF 桥协议:键白名单严格校验,apiKey/headers/baseUrl 一律拒绝;`CHAT_ASK` 防伪造门(形状 + history/question 上限 + JS 空白类 trim)、`FEEDBACK_REQUEST` 防伪造门(同款 trim,feedback 1..2000)与 `CHAT_*`/`FEEDBACK_ERROR` host 守卫                                                                          |
| `bridge/HotkeyDescriptor.kt`                          | 兼底 keydown 的键位判据:IDEA keymap 的 KeyStroke → 浏览器 event.code + 四个修饰键;没有可下发的绑定(未绑定 / 只有两段式 chord / 非字母数字键)时返回 null,页面兼底监听整条关掉,不回退 Alt+T 幻影键位                               |
| `markdown/EnglishSyntaxPreviewPanel.kt`               | 官方 MarkdownJCEFHtmlPanel 的能力层包装:复用官方 JCEF 预览(不注册自建 provider),注入 web 资源、previewId/generation、PREVIEW_RENDERED 换代、桥接入口、dispose 语义                                                               |
| `session/PreviewSession.kt`                           | 单预览会话状态机:start/pause/resume/stop、可见块合批、优先级映射、generation 守卫;追问对话派发(`launchChatAsk` 刻意无 STOPPED 静默门,记录/core 缺失或无 profile 走 `CHAT_ERROR` 明示),stop/换代都追加 `cancelDocument("${documentId}:chat")`;F6 AUTH_FAILED 暂停门在 dispatch/dispatchRetry 前置查表(命中→回落 lookupCore 纯缓存,未命中句 AUTH_FAILED 失败,不发模型请求),detail 暂停先查缓存未命中报 AUTH_FAILED,chat/feedback 暂停直接 CHAT_ERROR/FEEDBACK_ERROR,五条路径的 AUTH_FAILED 结果都上报暂停表(经 `recordAuthFailedSafely` 失败隔离,读 PasswordSafe 崩溃只 log 不逸散);dispatch/dispatchRetry 的 `analyzeCore` 都有同款异常兜底(取消重抛,AUTH_FAILED 缓存兜底,其余折 NETWORK_ERROR 终态)——会话 Job 是普通 child Job,非取消异常逸散会把会话 brick 成静默 no-op(见 invariants) |
| `session/PreviewSessionManager.kt`                    | 项目级会话管理:每 preview 一个 child Job、多 preview 可并行(各文件独立会话,互不阻塞)、Profile 快照刷新;`disposePreview` 经 manager 长命 scope 先取消 chat 命名空间再 cancel job(避免竞速成 no-op)                             |
| `session/ProfilePauseRegistry.kt`                     | F6 AUTH_FAILED 暂停表(profileId → 凭据指纹 `[baseUrl, apiKey, model, 排序后的 headers]`,对齐 Chrome pauseProfile;apiKey 经 ProfileRepository 从 PasswordSafe suspend 组装):isPaused/recordAuthFailed/releaseIfFingerprintChanged/release/releaseAll;实例是应用级单例(PreviewSessionManagerService,与 manager 同生命周期) |
| `session/PreviewSessionConnector.kt`                  | JS→Kotlin 消息接线:把 Panel 的页面消息(VISIBLE_BLOCKS/DETAIL_REQUEST/RETRY_SENTENCE/PARSE_BLOCK/CHAT_ASK)派发进会话,并收口 start 顺序(先接线后启动,STOPPED 会丢块);另有 `parseHovered`(先接线再 `requestParseHoveredBlock`,不碰 autoScan)与面板关闭 Disposer 钩子(→ `disposePreview`) |
| `actions/PreviewActionSupport.kt`                     | Action 启用条件与进度文案(纯函数)                                                                                                                                                                                                |
| `actions/ActionNotifier.kt`                           | Action 的用户可见反馈:BALLOON 通知(未找到面板/服务不可用/无会话),避免静默失败                                                                                                                                                    |
| `actions/StartSyntaxLearningAction.kt`                | 开始句法学习(经 FileEditorManager 定位面板,不扫 Swing)                                                                                                                                                                           |
| `actions/TogglePauseSyntaxLearningAction.kt`          | 暂停/继续切换                                                                                                                                                                                                                    |
| `actions/StopSyntaxLearningAction.kt`                 | 停止并恢复原文                                                                                                                                                                                                                   |
| `actions/ReanalyzeAllAction.kt`                      | 重新解析全部段落(绕过缓存):仅会话 RUNNING 可用,调 `reanalyzeAll` 作废全部已解析句子并同 generation 重扫(指纹重置重驱 VISIBLE_BLOCKS,会话级 bypass 标志消费后复位)                                                            |
| `actions/ParseHoveredBlockAction.kt`                  | 解析鼠标悬停的段落(默认 Alt+T):冷启动轻量启动会话,只翻这一段,不触发全文扫描;`update()` 只看文件类型与 JCEF 可用性,刻意不查面板(findPanel 会注入)                                                                                 |
| `EnglishSyntaxBundle.kt`                              | 消息 bundle 接线                                                                                                                                                                                                                 |
| `PluginIdentity.kt`                                   | 插件身份常量                                                                                                                                                                                                                     |
| `PluginServices.kt`                                   | 生产装配:应用级服务注册(ModelClientService/AnalysisServiceService/PreviewSessionManagerService),把模型客户端、SQLite 缓存、调度器与会话管理器接进 IntelliJ 服务容器;PreviewSessionManagerService 同时持有 F6 应用级 ProfilePauseRegistry(经 ProfileRepository 组装凭据指纹)并注入 manager                                                              |
| `resources/web/bridge.ts`                             | JS 侧桥协议镜像:hasOnlyKeys + generation 复检(含 `CHAT_ASK` 白名单/上限与 `CHAT_*` 全量 text 语义),旧代次丢弃                                                                                                                 |
| `resources/web/bootstrap-entry.ts`                    | JCEF 页面入口:接 bridge/preview/render 到 window 全局(`__englishSyntaxInitialize` 等),由 rolldown 打包成 bundle.js 注入;追问对话接线(`installChatPanel` 面板单例 + `sendChatAsk` 构造 `CHAT_ASK`——发送侧计算段落上下文:renderer `sentenceBlockElement` 定位本句块、`collectContextBlocks` 只读走查候选集、`documentOrderedNeighbors` 按文档序取 ±1、封顶截断交给 `chat-surroundings` 纯函数,本句元素查不到时**省略 surroundings 键**(空对象过不了桥门「至少一键」,宁可无上下文也不发错的段);图标点击只开面板不发消息——先停靠当前会话再恢复/新开;按句停靠的会话存储(LRU 8)+「新对话」接线;换代 dispose 面板并清空停靠);纠正接线(document 级接 `CORRECTION_OPEN_EVENT` 开输入行,提交构造 `FEEDBACK_REQUEST`,上限守卫与 Kotlin 门同口径);SESSION_STATE 浮层含 `cacheOnly` 专属「✓ 缓存命中 x/y 句」分支                                                                                                          |
| `resources/web/chat-panel.ts`                         | 追问对话浮层面板(Chrome 端 `content/chat-panel.ts` 结构平移,预览页适配:无 Shadow DOM,`english-syntax-chat-*` 类名 + preview.css,host 挂 documentElement):锚点弹出 +14px/标题栏拖动/多轮流式(`CHAT_STREAM` 按 conversationId 全量替换,迟到旧会话静默丢弃)/`REQUEST_CANCELLED` 前缀中性 notice 气泡/Enter 发送、Shift+Enter 换行、发送中禁用;assistant 气泡走受限 markdown 渲染(见 chat-markdown.ts,样式活在 preview.css 亮/暗两套);`currentConversation()` 按与桥上限同单位裁剪历史(≤6 项 / ≤8000 字符,不含已提交未回答的悬空用户轮);重开恢复三件(`activeConversation()` 未裁剪快照 / `restoreHistory()` 重画 / `dispose` 前触发的 `onClose` 钩子)+ 头部「新对话」按钮(只派发 `onNewConversation`,清态归 bootstrap)                                                                   |
| `resources/web/chat-markdown.ts`                      | 追问气泡的受限 markdown 渲染器,与 Chrome 端 `content/chat-markdown.ts` **平行实现**(双端代码体系独立,子集与安全约束逐字同款:只经 `createElement`/`textContent` 绝无 innerHTML、只渲染 assistant 气泡、未闭合标记字面显示);经 bootstrap-entry 的 import 链自动进 rolldown bundle。产出只用语义标签不发 class,样式活在 preview.css 的 `.english-syntax-chat-message--assistant` 后代选择器(亮/暗两套)                                                                   |
| `resources/web/chat-surroundings.ts`                  | 追问对话段落级上下文**纯函数,逐函数镜像** Chrome 端 `content/chat-surroundings.ts`(同名导出 SurroundingCandidate / documentOrderedNeighbors / capSurroundingBefore/After/Current / buildChatSurroundings,同行为同语义,镜像测试 `chat-surroundings.test.ts` 逐用例同值——改任一侧须同步另一侧);封顶常量 import 自 `bridge.ts`(五处同值的消费点之一,本模块不出现第二处数字),`…` U+2026 截断标记计入封顶——截断产出恒 ≤ cap,与 Kotlin 桥门「length ≤ cap」一致                                                                                                                 |
| `resources/web/preview.ts`                            | 预览 DOM 扫描:候选/排除选择器、英文占比、可见性观察;另有显式手势的块定位 `nearestPreviewBlock` 与 `ensureBlockId`(与自动扫描共用 blockId 计数器,判据刻意更松)。Markdown 语义块:`h1-h6/p/li/blockquote/dt/dd/caption/th/td/figcaption`、`.footnotes` 内 p 与连字符自定义元素,短语义标签有英文实词即可、其余候选最短 20 字符;表格与脚注不再整体排除,由语义子单元 + 父子去重决定;另导出追问段落上下文的**只读走查** `collectContextBlocks`(2026-11-28 spec:与 `scanMarkdownBlocks` 共用同一候选走查与资格门——门的单一来源,但刻意忽略 `registeredElements` 与 `HIDDEN_ATTRIBUTE` 过滤,否则 auto 模式整页挂卡后走查拿不到任何候选;零副作用:不 `ensureBlockId`、不登记注册表,文本取 `textContent.trim()`,`querySelectorAll` 先序即文档序)                                                                   |
| `resources/web/render.ts`                             | 句法卡片渲染:可逆替换、流式暂定卡、详解面板,XSS 安全 textContent;结构与视觉对齐 Chrome 端 learning-block.ts;句头追问图标按钮(core 成功句,派发 `CHAT_ASK_REQUEST_EVENT`,点击不发桥消息)与 `sentenceText()` 句原文访问器;`sentenceBlockElement(sentenceId)` 句所在块元素访问器(经注册表 `#sentences`→`#blocks` 查,刻意不做 sentenceId 字符串反解——格式契约归 Kotlin 侧;卡片渲染后仍返回原 `<p>` 供 `collectContextBlocks` 候选集身份命中,未注册句返回 null,调用方据此省略 `CHAT_ASK` 的 surroundings 键);内联纠正输入行(had-core 失败行的「纠正」按钮 → textarea 行,`FEEDBACK_ERROR` 就地显示不动卡片,成功随 `CORE_RESULT` 重画移除)                                                                                                                      |
| `resources/web/roles.ts`                              | 语法角色颜色与中文标签映射(与 Chrome 端 grammar.ts/ROLE_COLORS 逐值同源,两端视觉必须一致)                                                                                                                                        |
| `package.json` / `vitest.config.ts` / `tsconfig.json` | 子工程 npm 工程:web TS 测试(`npm ci && npm test`)独立运行,不挂在 chrome-plugin 依赖下                                                                                                                                            |

## chrome-plugin/tests / chrome-plugin/scripts

| 路径                                        | 职责                                                                                                                                                    |
| ------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `tests/e2e/fixtures.ts`                     | Playwright harness:构建扩展 → 复制一份 patch 掉 `host_permissions` → 起假模型服务器与固定页服务器 → 提供 `seedProfiles` / `tabIdFor` / `dispatchFromUi` |
| `tests/e2e/extension.spec.ts`               | 主 E2E 套件(30 余例):从选项页配置到流式降级的全链路                                                                                                     |
| `tests/e2e/layout.spec.ts`                  | 布局回归:短句共行、译文不撑卡、详解面板锚定与不挤邻句                                                                                                   |
| `tests/e2e/page-coverage.spec.ts`           | 页面级覆盖 E2E:两份 coverage fixture(HTML + 冻结 inventory,位于 `tests/fixtures/pages/` 与 `tests/fixtures/page-inventory/`)经生产 segmenter 得期望句集合,走「扫描发现 → 逐块滚动解析 → 请求集合全等且唯一 → 每卡译文含 Han → STOP 无损还原 → 重开缓存零请求」全链路;另有一例三轮非法脚本(排满三份非法响应)钉住失败可见、不写缓存与重新解析强制重发 |
| `tests/e2e/screenshots.spec.ts`             | 商店截图生成(`STORE_SHOTS=1 npm run screenshots`)                                                                                                       |
| `tests/support/fake-openai-server.ts`       | 假 OpenAI 端点:按 prompt 首行识别请求类型、自动编造合法应答、可脚本化注入错误 / 分片 / 非法输出,并记录每次请求                                          |
| `tests/fixtures/pages/*.html`               | E2E 用的各类固定页面(普通文章、动态内容、并列句、错误对照、悬停、折行探针…,含 `arxiv-paper-coverage.html` / `spring-ai-coverage.html` 两份页面覆盖 fixture)                                                             |
| `tests/fixtures/page-inventory/*.json`      | 页面语义清单契约:上述两份 coverage 页面的冻结 inventory(每单元 `id/kind/text/automatic/reason`),单测全等断言,自动分析单元即 `scanDocument` 的期望分母                                   |
| `tests/fixtures/teaching-sentences.json`    | 12 类 × 3 句英语教学语料                                                                                                                                |
| `shared-fixtures/core-gold-annotations.json` | 核心句法黄金标注集：显式标注约定、句文本及基于生产 tokenizer 的期望 span/role，供 TS/Kotlin 双端生产 validator replay 与可重复准确性比较                                                     |
| `scripts/silent-mislabel-audit.mjs`        | 静默错标审计器:固定审计集(token 区间约束 oracle + 可选完整 `acceptedAnalyses`)对「通过校验但标错」做两轴(运行×裁决)判定。局部约束通过只报 `meets-constraints`;只有完整答案逐组整体命中才报 `meets-gold` 并进正确分子;缺逐句终态证据报 `not-terminal`;oracle 用生产 tokenizer 校验坐标。CLI 消费真机报告 |
| `scripts/core-evaluation.mjs`               | 纯评分器：整句 exact、span exact 与 labeled span 的 P/R/F1、exact span role accuracy，以及逐句 missing/extra/role 错误；评分前对**预测**做尾标点归一化（纯标点成分丢弃 + 句尾终止标点尾巴裁剪，与生产 validator `semanticComponents` 同口径；gold 不动）                                  |
| `scripts/core-evaluation-runner.mjs`        | 手动真模型 runner 的可测试公共件：base URL 规范化/安全校验、预测归一、provider 错误脱敏、两项能力降级请求                                               |
| `scripts/release.mjs`                       | 一条命令走完发版:改版本 → 全套门禁 → 打包 → 提交 → 打 tag → 推送                                                                                        |
| `scripts/release-notes.mjs`                 | 从 CHANGELOG 切出指定版本那一节 + 补安装说明,作为 Release 正文                                                                                          |
| `scripts/package-extension.mjs`             | 把 `dist/` 打成带版本号的 zip 到 `release/`                                                                                                             |
| `scripts/check-lint-baseline.mjs`           | 与 CI 同法校验 lint 基线(恰好 1 error / 0 warning)                                                                                                      |
| `scripts/check-docs-drift.mjs`              | 按本次 git 改动反查该核对哪几份架构文档(`npm run docs:drift`,提醒而非门禁)                                                                              |
| `scripts/generate-icons.mjs`                | 从源图生成四种尺寸的透明圆角图标(产物已提交,构建不依赖它)                                                                                               |
| `scripts/generate-promo.mjs`                | 生成商店宣传图块,并自查官方图片规范                                                                                                                     |

## "我要改 X" 索引

| 想改的东西                     | 去哪                                                                                                                                           |
| ------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| 语法角色的种类 / 中文名 / 配色 | `shared/grammar.ts` + `content/learning-block.ts` 的 `ROLE_COLORS`;**同时**要改 `prompts.ts` 的规则句与 `analysis-service.ts` 的 `CORE_SCHEMA` |
| 提示词措辞                     | `background/prompts.ts` —— **改首行前缀会破坏 E2E**(假服务器按首行识别请求类型)                                                                |
| 并发 / 优先级 / 重试           | `background/request-scheduler.ts` + `service-worker.ts` 的 `MODEL_REQUEST_CONCURRENCY`                                                         |
| 一次请求塞几句                 | `shared/protocol.ts` 的 `MAX_SENTENCES_PER_REQUEST` + `analysis-service.ts` 的 `CLOUD_SENTENCES_PER_REQUEST`                                   |
| 超时 / 降级 / HTTP 错误映射    | `background/openai-compatible-adapter.ts`                                                                                                      |
| 缓存键 / 淘汰 / 存储结构       | `background/analysis-cache.ts`(键的构造调用点在 `analysis-service.ts` 末尾三个私有方法)                                                        |
| 校验严格程度                   | `language/analysis-validator.ts`                                                                                                               |
| 哪些页面元素算"段落"           | `content/document-scanner.ts` —— 自动扫描与显式手势是两条路径,别互相套用                                                                       |
| 卡片长相 / 详解面板位置        | `content/learning-block.ts`(样式是文件顶部的 `STYLES` 常量,Shadow DOM 内联)                                                                    |
| 进度文案                       | `content/progress-pill.ts`(页面内)+ `popup/popup.ts`(弹窗)                                                                                     |
| 新增一条内部消息               | 见 [`protocol.md` §6](./protocol.md#6-新增一条消息的三层同步清单)                                                                              |
| 新增一个选项开关               | `background/config-repository.ts` 加读写 → `options/options.ts` 加控件 → 若 content 侧要用,还得由 SW 在 `START_SESSION` 上快照下发             |
