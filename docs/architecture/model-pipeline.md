# 后台模型链路

Chrome 平台与自配都使用原有 4 个本地调度槽，平台限流不由插件自动重试。Java 网关在有等待者或 Redis 准入暂满时排队：单进程共 128 个等待位、每账号 16 个、最长 75 秒。按账号轮转，详解、追问、纠正及纠正修复优先，连续 3 个交互后优先普通任务。不同模型可并行准备，Redis 原子控制全局速率和并发；多实例不保证跨进程公平。排队不写入学习内容、不占积分或预算，心跳探测断连，每次重查路由与限制，获准再预留全站成本和复核派发。已派发的供应商限流不自动重发。

**V16 个人积分（取代旧个人预留规则）**：登记和每次实际派发前，检查派发日个人已用小于日额度；追问还检查独立追问额度。新请求个人预留为零，仅全站按最高成本预留。已派发的并发请求按实际用量分别结算，不截断扣分，失败按原规则处理。跨日完成计入派发日，UTC 零点（北京 08:00）独立重置，负数不结转。缓存命中不派发。升级前遗留的个人占用仍按原预留日释放。

## 双端共用的模型来源边界

登录只解决模型从哪里来。登录成功后不再选择服务；已有自配可以继续直连，即使平台离线。用户主动切换才换源，不自动重放、降级到另一来源或迁移凭据。

- 学习引擎负责原有分句、分词、校验、修复决策和渲染。用同一学习任务表达意图，不复制第二套引擎。
- 模型调用层按会话固定来源：自配适配器用原有提示词与用户模型；平台适配器提交受控任务及必要回执，由 Java 绑定模板、校验权限、限流、结算。不是任意提示词代理。
- 会话层保护取消、账号分区和只读浏览。取消登录不等于切换模型；确认换源后旧回调不得污染新会话。
- 回归检查：未登录自配、仅登录、两者并存、平台断网、退出及换源。断言真实请求去向、次数和缓存归属，不以复杂句评分替代接入验证。

W05 官方模式不改变重试和缓存：`official-auth.ts` 只接收白名单 limitReason，区分账号范围、旧设备待确认、保护暂停、全站与个人预算。管理员发布模型不改变设备登录。双端不再因旧 supplierChanged 标记锁死刷新；旧设备需要额外同意时引导至账号页，不自动重放请求。`official-client.ts` 把限流与积分不足分开，已派发的 SSE 错误仅展示校验过的请求号前八位供管理员查账，不把不确定结果当成免扣。网页试解析在结算后单独登记服务端校验布尔值，失败不会反转已发生的模型用量。

W04 只在普通暂停且未紧急全停时接受管理员单次试调。服务端用独立 Node 进程从 stdin 读英文，执行同构分句分词；Job 与 TemplateCatalog 固定 core，禁止修复。报价绑定模型、价格、策略、范围代次；两次尝试合计最高估算 0.655360 元。共享 Redis 六窗、账号积分与站点桶，进程单槽和数据库在途唯一索引；预留、首派、流式能力拒绝后的唯一降级重查授权。全停不追撤已派发调用。仅 USED 且服务端 TS 对原请求验证通过后追加两版本、请求 ID 和成分数，不保存原文。网页再次验证才展示试用入口。切换活动版本仍走 W03，草稿轮换不影响旧活动密钥。

隔离栈不装配官方 Provider、不注入预算策略。合法设备提交合法 core 时应在派发前收到 503 `AI_PAUSED`、`dispatched=false`，`quota_attempt` 为零。反代不得重试上游，停服不转发至自配；此探针不验证真实模型费用。

IDEA 整篇启动和悬停解析在 IO 协程读取 PasswordSafe、绑定 `ServiceRoutes`，回到 EDT 核对代次与面板存活后才接线，不同步等待。官方 SSE 只暂存可能匹配当前或刚被拒令牌前缀的最长后缀，正常终态校验后补发，命中回显或中断则丢弃暂存。

IDEA 按预览绑定 `ServiceRoutes`，官方在创建 prompt 前走结构化任务，不用自配凭据、能力降级或模型重试。core 每批至多 6 句，原文回执驱动最多两轮修复；纠正最多一轮；详解只作本地结构修正，追问无修复。SSE 静默 60 秒中止；仅 401 且 dispatched=false 同键刷新一次。自配保留 analysis-cache.sqlite，官方按账号 UUID 分库，分区内键不变，命中重绑临时句 ID 后重验。导出带 officialAccount（自配省略），导入拒绝跨区；缓存发布与模式切换在同一把锁下核对代次，退出保留缓存，清库需另行确认。

IDEA 设置打开、登录及复查自动取官方额度。401/403 拒绝后至多轮换一次；授权失效、离线、未开通、暂停、额度不足均不回退自配。刷新请求发出后若结果不明，保留进程内分区定位，不重放，联网后重新授权。已知不可用时 `learningAccess` 在缓存未命中后、发送模型请求前拒绝；读写权限改变即换代，复查不会自动重扫。额度是快照，重启后以网关裁决为准；503 AI_PAUSED 且明确未派发时提示查看设置。

IDEA 宿主授权层（默认关闭）独立于自配连接。`ProfileRepository.officialSelected()` 独立于授权实例与源读取选择，供分流使用；官方实例缺失不能视为选择自配。`OfficialAuth.access(rejected)` 仅在被拒值仍为当前值时舍弃内存令牌，串行轮换前先消费旧凭据；退出清除失败时当前实例封锁刷新并提示网页撤权，封锁不跨 IDE 重启。自配头名重新派生 PasswordSafe 字段，不能通过导入配置指向官方凭据。

Chrome 授权独立于模型适配器。构建固定 `VITE_OFFICIAL_ORIGIN`（规范 HTTPS 源，不带路径）和 `VITE_OFFICIAL_ID`；开发用 `VITE_DEV_OFFICIAL_ORIGIN`、`VITE_DEV_OFFICIAL_ID`。ID 不匹配、重复或配置缺失关闭入口。登录手势请求单源权限，SW 复核后经 identity 发起 chrome 客户端 S256 授权，回调只在当次调用消费，切换代次作废。`/oauth2/token` 后用 `/api/v1/me` 取账号，`/api/v1/quota` 读额度。访问凭据只在内存，刷新单飞、发送前原子将 refresh 置 null，仅保留源和账号定位。额度 401 只刷新重查一次，invalid_grant 或再次 401 提示失效；额度连接失败且凭据仍在为 offline；刷新明确被拒则在空凭据上标 expired，未标记的空凭据（含旧版）表示轮换结果未知，首次及重启后均须重新授权恢复在线，绝不重放。只读文档按原账号查核心及详解缓存，不预载、不发模型请求。serviceStatus 缺省按原余额判断，NOT_CONFIGURED、PAUSED、EXHAUSTED 优先于正余额；AVAILABLE 只是快照。退出删除定位，若无凭据可撤销则提示网页撤权。退出先清本机后 `/oauth2/revoke`，本地或远端失败均提示网页撤权。本机清除失败返回 `AUTH_FAILED`，不查状态；当前 SW 禁止刷新直到重新登录成功，内存锁不跨 SW 重启。官方模式在构造 prompt 前提交结构化 Job，core 每批至多六句；调度器不重试，只有明确未派发的 401 可同键刷新一次；分片复用原解析守卫，60 秒静默超时，断流提示可能扣费。repair 携带上轮完整输入、原文及本轮错误组，纠正携带完整 correction 和平铺错误。官方修复按 Job 契约分别限制错误组数、组内错误数和纠正错误数（各最多 64），每个失败句预留首组，避免大量重复实例挤掉后句；自配不截断。账号独立 IndexedDB，键不变；自配沿用原库。SW 独立读取服务模式，即使构建配置失效、授权实例缺席，官方模式也不回退直连。

## 官方日预算

Flash 按 [DeepSeek 流式样本](https://api-docs.deepseek.com/api/create-chat-completion/) 接受中间 usage 为 null、末帧空内容与 stop 同携用量；兼容空 delta 对象后单独 choices=[] 用量帧。成功必须有正文、stop、合法用量和流终止 [DONE]。reasoning_tokens 缺省或 null 不扣减输出，非空需在 0..completion_tokens，按完整 completion_tokens 计一次；输入、输出上界及可选总数一致性校验不变。

V8 在 `quota_active` 同时保存试用账号 UUID 与 GitHub 数字 ID，不用级联外键（注销不能解限）。两者为空才不限制账号。试用时，摘要、预留及两次认领在持有活动行共享锁的事务内核对请求账号、单一 local 配置和原绑定；按账号、身份行顺序 `FOR SHARE`，等待并重检并发禁用、删除或改绑。范围不符返回 PAUSED，不给新预留；认领拒绝仍提交退款。启停或写范围递增 `scope_epoch`，预留记录当时值，首派和降级均拒绝旧代；改预算只换版本，保留范围。切换运营者不转移试用权，须暂停再明确开启。禁止旧版服务与 V8 共用试用库（旧代码不检查范围）。

V6 按 UTC 全站已用加预留分级，达到 80% WARN、90% PRELOAD（两类详解）、100% ALL；SITE 桶更新或策略切换下调限额（V7 按 UTC 当日同一笔已用加预留比较新旧限额）向上跨级时，同事务写入目标级别的安全事件并在提交后发 PostgreSQL `budget_alert` 通知，释放后按实时压力重算。人工暂停独立，OPEN 不解除预算门。预留和两次认领都持 quota_active 共享锁，暂停或版本切换更新同一行；暂停先提交则后续认领拒绝并退款，不撤销已提交的派发。

`quota_active` 指向不可变 `quota_policy`，迁移不填任何价格和预算。输入按完整模板 UTF-8 字节、输出和隐藏按各自上限分别乘每百万单位微货币价格并向上取整，合计再按每积分微货币数向上取整。费率必须能覆盖供应商封装等额外开销，未经核实不得启用。缺策略、缺 `quota.digest-key`（Base64 编码至少 32 随机字节）或运算溢出拒绝预留。

`reserve` 以账号与幂等键去重，核对设备、任务、版本及含客户端和结构化载荷的 HMAC。冲突 409；重复以 `Ledger.AlreadySubmitted` 只交回 requestId、status、usage，不再认领。按 UTC 全站日期升序 → 原日账号 → 原日追问锁桶，已用和在途都占额度。请求、预留、流水同事务提交。账号或追问不足 429，全站暂停 503。

`claim` 仅允许 RESERVED 首次转 DISPATCHED 并写入尝试；跨日仅迁移全站预留，等待锁时切日则回滚重试。新日已满或策略撤下、换版时，提交 RELEASED 和全部退款后才报 503。调用方必须在认领成功返回后才发网络请求。`LedgerTest` 在 PostgreSQL 并发核对余额与流水。

网关须先在请求线程 `Admission.check(actor,job)`，持 Lease 至结算并关闭。本机每次从 `quota_active` 所指的 `quota_limits.windows` 读取，不换 Redis 键；依次为账号/IP/全站每分钟次数和相同顺序并发上限，六个正整数逗号分隔。仅取 remoteAddr，不读转发头；Redis Lua 原子取六窗，限流 429，配置缺失或 Redis 失败 503。关闭仅删除本次并发成员，崩溃租约 15 分钟过期，供应商调用须在租约内结束。预载不提额，`quota_active.preload_paused` 保守阻断两种详解，`paused` 阻断全部；两次认领均复核版本、预算、暂停及设备归属、客户端、learning、有效期、撤权。

`Settlement.finish` 只接服务端 Outcome，按预留版本计算输入/输出/隐藏单位，usage 为实扣积分。NOT_SENT 全退，USED（含校验不合格）及主动 CANCELLED 仅收核实量；平台错误只记全站。仅首次输出前明确 CAPABILITY_REJECTED 转 FALLBACK，`claimFallback` 保留原积分，另占当日同上界全站预算。未知费用记满并告警，UNVERIFIED 可由后续核实回调追加差额；1 小时内三次取消或未知中断暂停账号 1 小时。Recovery 每秒扫描，按预留时刻起 900 秒到期，未认领释放，已派发不重派；到期后只对账全站，不追扣。已决且所有尝试均已对账的请求幂等记录自 settled_at 起保留 48 小时后清理；未决或费用未核实的记录继续保留。

## 官方六任务网关（默认关闭）

**本机调用核对（V17）**：`/manage/requests` 在[本机 GitHub 白名单管理员会话](protocol.md)有效时查询近 48 小时请求，按北京时间展示，按 ordinal 区分首次调用和兼容性重试。缓存、重复查询、认领前拒绝不新增尝试；降级拒绝在首派标记授权或策略阻断。只落枚举原因和已核实的三项 token 数，不采集供应商 ID、原始错误、正文或凭据。补账只补用量，不覆盖原始原因；历史无明细不反推 token。`reconciled_at` 为空时 `charged` 可能是上界占用，绝不能当作已核实估算；核实后仍按原策略估算，非实付。沿用未核实保护和结算满 48 小时后符合清理条件的请求级联删除，明细不进入归档。

本机 `OfficialService.save` 在有草稿后即可设置三个 UTC 日上限及六窗，不依赖 Redis 或派发凭据。事务锁定活动表，首次建策略 20261229、暂停并审计；后续按期望版本插入 20261229000001 至 20261229999999 的不可变快照，不改范围或已用/预留。全站用量含预留，80% 告警、90% 停详解、100% 停派；降额复用 V7 告警。V18 启用或切换范围要求策略及代次一致、模型可解密、有验证证据、账本和 Redis 就绪及至少一次基础预留空间。运行中可直接切换范围，无需暂停或先试用。独立模型测试不改变默认路由，紧急停止时禁止。V15 允许在不扩大范围的前提下原子切换默认与四个覆盖，更新 scope_epoch。只有新选槽位要求最新启用版本，草稿不改原指针。整句详解继承 DETAIL，修复按 CORE 或 CORRECTION，若与根请求模型版本不同则拒绝，不跨模型重发原输出。Redis 六窗与逻辑配置并发一并获取。Ledger 在预留和认领复核代次，模型和价格版本共同外键冻结，旧派发及补账按原价结算。输入按未命中预留，核实时对命中和未命中加权后向上取整，输出独立上取整，按原预算策略换算积分。迁移前记录仍用旧策略，不反推版本。

`Provider.prepare` 不外发。受管配置按版本使用经公网检查的 HTTPS 基址与固定 `/chat/completions`，价格、思考、超时及输出按配置。以下固定值仅描述旧版 DeepSeek 兼容路径：`https://api.deepseek.com/chat/completions`，禁代理与重定向；测试才注入回环端口。单条模板 user 消息、thinking.type=disabled，非追问指定 json_object。[峰时价格](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)按每百万输入未命中 2 元、输出 8 元，所有输入按未命中估算，1000 微元/积分。保守预留取流式与缓冲完整 JSON 的较大 UTF-8 字节数（含转义）再加 1024 个供应商封装单位，输入上限 131072，输出含思考最多 8192，单次至多 327680 微元，越界 413；静默 45 秒。**估算不是实际账单或分词保证**，变价须停服重审。按[官方协议](https://api-docs.deepseek.com/api/create-chat-completion/)仅交付字符串 content，忽略 reasoning_content，须 finish_reason=stop；可选 reasoning_tokens 已含于 completion_tokens，不重复收费；未知用量仍按上界占全站预算。

HTTP 上游响应限 2 MiB；仅规范化非空 content 重置静默截止，注释不续期。JSON 取 message，SSE 取 delta 且须 [DONE]。成功须有界整数 usage：prompt_tokens、completion_tokens（含 completion_tokens_details.reasoning_tokens，仅旧测试夹具计价时拆出隐藏部分）。只有输出前 400 JSON 独立 error 明确 unsupported_parameter/stream 时，先结算再 claimFallback，在同一租约内改缓冲一次，保留思考配置；不重放断流或其他错误。

从 Redis 准入前起算 840 秒绝对截止，`Lease.guard` 在启动独立传输线程之前绑定中断，分片与探活不延期。按单调时钟每 250ms 探活，缓冲模式持续收片也写 JSON 前导空格。断连中断传输，最多等 250ms 收取用量，按 CANCELLED 结算；绝对截止唤醒读循环，不等上游退出，按平台错误结算并释放租约。仅请求线程结算，迟到分片与结果丢弃，未知失败不重派。响应只转规范化文本，累计最多 131072 UTF-16 单元。确认结算后才开放下一轮，未完成的父请求无输出凭证。

`repair_chain` 从 core 预留时起 15 分钟失效，分钟级清理。以 quota.digest-key 分域 HMAC-SHA256 绑定父 ID、有序逐句完整 DTO 和输出 UTF-8 字节（不 trim、不重排 JSON）。`Job.subset` 复核 missing/duplicate/invalid 和 rawOccurrence，保留原数组内成分下标，非 JSON 必须全集。失败 ID 并集决定新轮的输入，下轮重送这批原句；可相等不可扩大。不判断语法。每轮新键独立预留，最多两轮。纠正同样从首次预留起限 15 分钟，改绑完整 correction（含既有 core、反馈），只准原请求作父一次；详解与追问不建链。

## 官方 v1 模板边界（Chrome 构建开关控制）

服务端 `processResources` 将 `shared-prompts/v1` 与 `shared-fixtures/contracts.json` 打入 jar。`Job` 从 contracts 取版本、角色与批量上限：detail、sentence-details 用 detailPromptVersion，其余用 corePromptVersion。`TemplateCatalog.render(Job)` 只扫描受信布局一次，用户文本中的 `{{core}}` 等按字面保留。句子仅投影 ID、原文和紧凑 token；邻段直排，缺省 `none`，空字符串不替换。直连构造器不改，`goldenParity` 用同一输入逐字比对，Chrome 纠正经真实分析服务的假 adapter 捕获。Chrome 有整句多焦点详解，IDEA 仅单焦点；直连 detail 的修复不代表官方开放通用修复。

core 修复依上轮顺序过滤句子和模型原数组，保留重复实例及原 components 下标。`missingArrayRepair` 命名变体：合法 JSON 缺 sentences 数组时，Chrome `invalidRawSubset` 返回 `{"sentences":[]}`，IDEA 返回 `{}`；非 JSON 则官方只允许上轮全集失败并传原文。纠正修复内嵌完整首轮上下文。结构校验不代替授权：派发前还须由账本验证同账号/设备/任务/版本、原输入及上轮原文摘要、15 分钟有效期和原子轮次限制（core 两轮、纠正一轮），不可仅凭 Job 放行。

## 客户端直连

从"content 发来一条 `ANALYZE_CORE`"到"结果进缓存"之间发生的一切。涉及 `analysis-service.ts`、`prompts.ts`、`request-scheduler.ts`、`openai-compatible-adapter.ts`、`sse.ts`、两个 stream parser、`analysis-cache.ts`——都在 `chrome-plugin/src/background/`(文件名就不再逐个带前缀)。

## 1. 全景

```
CachedAnalysisService.analyzeCore(input, signal)
  │
  ├─ 1. 逐句算缓存键 → getCore()
  │     └─ 命中的还要过一遍 validateCoreBatch(缓存里可能是旧结构)
  │
  ├─ 2. 未命中的按端点切块           云 2 句 / 本地(loopback) 6 句
  │
  ├─ 3. 每块并行走 analyzeCoreChunk()   ← Promise.allSettled,一块失败不连坐
  │     ├─ buildCorePrompt(chunk)
  │     ├─ scheduler.schedule({priority, cacheKey, documentId, sentenceCount})
  │     │     └─ adapter.completeJson() 或 completeJsonStreaming()
  │     ├─ validateCoreBatch() 逐句判定（解析前预丢弃纯标点成分）
  │     ├─ 不合格句 → buildRepairPrompt → 至多两轮修复(jumpQueue)
  │     │                                      每轮只带仍失败句
  │     └─ 合格句 → putCore()
  │
  └─ 4. 汇总 { result[], failures[], cacheHit }
        failures 里的 AUTH_FAILED 会让 SW 暂停该 profile
```

`analyzeDetail` / `analyzeSentenceDetails` / `reanalyzeWithFeedback` 是同一套骨架的变体:**查缓存 → 请求 → 校验 → 至多一次修复 → 写缓存**。`explainDiagnosis`(段落诊断的模型解释)与 `chat`(追问对话)是骨架外的**只读旁路**:单轮、无修复、不读写任何缓存;abort 分别走 `${documentId}:diagnosis` / `${documentId}:chat` 隔离后缀(见 §2)。

## 2. 提示词(`prompts.ts`)

五类主提示词 + 四类修复提示词(诊断与追问对话提示词没有修复轮):

| 构造函数                                       | 首行前缀(**E2E 假服务器靠它识别请求类型,改了会炸**)              |
| ---------------------------------------------- | ---------------------------------------------------------------- |
| `buildCorePrompt`                              | `Analyze the numbered English sentences`                         |
| `buildRepairPrompt`                            | `Repair only the structure of the invalid core-analysis JSON`    |
| `buildDetailPrompt`                            | `Explain only the selected grammatical component`                |
| `detailRepairPrompt`(在 `analysis-service.ts`) | `Repair only the structure of the invalid detail-analysis JSON`  |
| `buildSentenceDetailsPrompt`                   | `Explain each requested grammatical component`                   |
| `sentenceDetailsRepairPrompt`                  | `Repair only the structure of the invalid sentence-details JSON` |
| `correctionPrompt`                             | `Reanalyze the supplied sentence`                                |
| `correctionRepairPrompt`                       | `Repair only the structure of the invalid correction analysis`   |
| `buildDiagnosisPrompt`                         | `Diagnose why the extension did not translate the page block`    |
| `buildChatPrompt`                              | `Discuss the verified translation analysis with the reader`     |

### 2.1 诊断提示词(`buildDiagnosisPrompt`)的三条特殊约定

1. **首行刻意是函数内字面量,不进 `PROMPT_FIRST_LINES`**——那张表被 `cross-platform-contract` 的 contracts.json 与 Kotlin 侧双侧钉死,扩它就破坏 Chrome-only 改动范围;假服务器对 diagnosis 首行的识别独立写在 `detectKind` 里。
2. **证据走隐私白名单**:只发门结果(`gates`)、目标标签与选择器路径、`inventory`(含 `exclusionReason`)、文本度量、分句/分词、请求可行性、失败句的 phase 与 `failureMessage`(含 code)、会话状态与(可选)选中文本;**URL 与 `outerHTML` 原文绝不进 prompt**——它们只留在页面本地报告里供用户自查。
3. **单轮、无修复、不缓存、不升版本**:形状校验(`validateDiagnosisExplanation`,配 `DIAGNOSIS_SCHEMA`)不符直接 `INVALID_MODEL_OUTPUT`,诊断报告是一次性证据,没有任何版本常量参与缓存键。调度走 `detail-click` 档(用户显式手势),去重键 `diagnosis:<selectorPath>:<capturedAt>`;`requestModel` 的 abort 监听会 `cancelDocument(documentId)`,所以诊断请求的 documentId 带 **`${documentId}:diagnosis` 隔离后缀**——不加后缀,诊断的中止会连坐取消该页正在跑的 core 请求。

### 2.2 追问对话(`buildChatPrompt` + `chat()`)的约定

1. **首行同样是函数内字面量,不进 `PROMPT_FIRST_LINES`**(`buildDiagnosisPrompt` 同款先例);假服务器 `detectKind` 按前缀 `Discuss the verified translation analysis` 识别 `chat`。prompt **五段**拼在**单条 user 消息**里(2026-11-28 补段落级上下文段,首行不动):中文回答的系统指令(不重新划分成分,分析冲突以分析为准;追加一句「邻段仅供参考、答案只谈本句」)→ `serializeSentence` 句载荷 + `serialize(core)` 紧凑已核实结果 → **`Surrounding context` 段** → 历史轮次(user/assistant 交替,原样 `serialize`)→ 本轮问题。自由文本,**无 JSON schema、无 `MINIFIED_OUTPUT`**。
2. **`Surrounding context` 段骨架逐字固定**(位置在 `Verified core result` 之后、`Conversation history` 之前,Kotlin 侧镜像同一骨架):`Surrounding context (reference only; not the topic):` 头行 + `Paragraph before:` / `Paragraph containing the selected sentence:` / `Paragraph after:` 三行,字段缺省占位 `none`——骨架(含占位)固定才能被双端逐字节比对。上下文原文**直排**,不走 `serialize` / `serializeSentence`——那两条服务需要 Token ID 定位的句载荷,上下文无需定位(口径豁免记在 2026-11-28 spec)。邻段由 content 侧按文档序取本段 ±1 并**在发送前封顶**(before 1200 保尾 / current 4000 句锚窗口 / after 800 保头;`…` U+2026 只标真截断且**计入封顶**,截断产出恒 ≤ cap,与 SW 守卫「length ≤ cap」一致,见 protocol.md §2);服务侧不截断不拼段,只把守卫放行的值直排进骨架。
3. **单轮、无修复、不缓存、无版本常量**:回答是探索性内容而非分析结果,任何路径都不读写 analysis-cache;形状上没有可校验的 schema,模型错误原样上抛(`AUTH_FAILED` 照既有 pauseProfile 语义由 SW 处理)。调度走 `detail-click` 档(用户显式手势),去重键 = `conversationId + ":" + 本轮问题的 SHA-256 前 16 个十六进制字符`——**必须按轮次唯一**,调度器按 `documentId\0cacheKey` 合并在飞请求,同会话第二问共用 key 会直接拿到第一问的在飞 promise(串答案 + fetch 计数错乱)。SW 侧另有入站兜底(question trim 后 1..2000、history ≤ 6 项且总字符 ≤ 8000,违者 `MALFORMED_MESSAGE`;无 profile 回 `CONFIG_MISSING`——chat 没有缓存兜底语义)。
4. **`${documentId}:chat` 调度命名空间**(`:diagnosis` 先例):chat 的 abort 绝不连坐该页在跑的 core/detail,反之亦然。它同时带来一个必补的回收点:`cancelDocument` 是精确匹配,SW 的端口 `onDisconnect` 与 `cancelTab` 处都**追加** `cancelDocument(\`${documentId}:chat\`)`——流式是静默超时(总时长不设限),不追加,页面关走后的回答会无限期占住全局并发槽(仅 4 个)。

### 两条省 token 的硬规则

1. **句子一律走 `serializeSentences` / `serializeSentence`。** 模型只按 Token ID 定位,`start` / `end` / `leadingWhitespace` 是死重量——美化输出完整 Token 记录曾把 prompt 撑到原文的 **35 倍**(一个三字母单词占 145 字符)。现在只发 `{id, text}`,`punctuation` 仅在为真时出现。
2. **其余内嵌 JSON 一律走 `serialize`(不缩进)。** 一个 6 成分长句的核心结果:美化 827 字符 / 紧凑 555;整句详解 prompt 从 4074 降到 3693(**-9%**)。`prompts.test.ts` 与 `analysis-service.test.ts` 各有一组 `/\n {2}"/` 断言钉住这点。

### 输出侧:`MINIFIED_OUTPUT`

每份输出规格都以这条结尾:要求单行紧凑 JSON、无缩进、无 Markdown 围栏。

> 云端 API 的耗时几乎只由**输出** token 决定:实测 TTFT 恒定 ~0.65s 且与输入大小无关,总时 ≈ `0.65s + 输出token/190`。默认缩进 JSON 里,前导空格、换行、重复键名全要逐 token 生成——加这一条实测**省 40% 输出 token、快 36%**。流式解析器是字符级帧解析、不依赖换行,所以不受影响(`core-stream-parser.test.ts` 钉住)。

### 语法规则句

`buildCorePrompt` 里逐条声明:17 值封闭枚举(含 `FRAGMENT_HEAD`)、闭区间 Token 语义、覆盖率规则、**completeness-first 规则**(先判是否成句,祈使句按分句、非分句片段用唯一 `FRAGMENT_HEAD`)、**同层成分规则**(`PREDICATE` 不得吞并可单独标注的 `OBJECT` / `PREDICATIVE` / `COMPLEMENT` / `ADVERBIAL`,祈使句也只标谓语中心)、并列句规则(各分句按同层成分平铺,FANBOYS 单独标 `CONJUNCTION`,**永不输出 `COORDINATE_CLAUSE`**)、复合句规则(从句整体标五类从句之一,不拆内部)、简单句规则、译文要求(每个成分给自身覆盖文本的局部中文译文,不新增句级 translation)。完整的判定优先级、正反例、validator 能力边界与准确率优化步骤见 [`sentence-component-analysis.md`](./sentence-component-analysis.md)。

详解 `structures` 只拆当前 focus 内部,必须按 Token ID 有序且互不重叠;完整响应由 `validateDetail` 拒绝越界/重叠,流式 `ProvisionalStructures` 同步过滤,防止先画整段、再重复画内部词组。

## 3. JSON Schema(`analysis-service.ts`)

四份 `JsonSchemaSpec`:`CORE_SCHEMA`、`DETAIL_SCHEMA`、`SENTENCE_DETAILS_SCHEMA`(= `{details: [DETAIL_SCHEMA]}`)、`DIAGNOSIS_SCHEMA`(`likelyCause` / `explanation` / `suggestions` 三字段全必填,`additionalProperties: false`)。

支持 `response_format: json_schema` 的端点走 schema 约束;不支持的走**兼容模式**——此时输出形状只能靠提示词里的 `*_OUTPUT_SHAPE` 说清楚,所以那几段文字不是冗余。Kotlin 端也必须生成标准 JSON Schema:`required` 是字符串数组,字段定义放在 `properties`;连续 `put("required", "...")` 会相互覆盖,顶层直放字段也不是 Schema 属性。

`DETAIL_SCHEMA` 里 `translation` **刻意不列入 `required`**:兼容模式下模型偶发缺失时降级为两行标注,而不是整次 `INVALID_MODEL_OUTPUT`。

## 4. 调度器(`request-scheduler.ts`)

### 优先级

```
user-retry(0) > detail-click(1) > visible-core(2) > prefetch-core(3) > prefetch-detail(4)
```

排序键:`优先级 → jumpQueue → 入队序号`。

- **`jumpQueue` 专供修复 pass**(读者已经在等这一句),它**只在同优先级内插队,绝不跨优先级抬高**——否则 prefetch 的修复会插到可见段落前面。
- **1 请求 = 1 槽位**(`RunTask` 接单个 `ScheduledRequest`,没有批处理、没有 `batchKey`),所以 `concurrency` 就是真实在飞的模型请求数。
- `MODEL_REQUEST_CONCURRENCY = 4`。早先的 2 把整个扩展卡住:视口 `rootMargin` 100% 一次放出上下各一屏的段落,队尾要干等好几轮完整往返。
- `backgroundConcurrency`(默认 `concurrency - 1` = 3)给交互请求留活口。**正在跑的请求不会被抢占**,所以光有优先级不够:两个整句详解预载(系统里最长的生成)可能占满全部槽位,而读者刚滚到新段落。

### 其它行为

| 机制 | 说明                                                                                                    |
| ---- | ------------------------------------------------------------------------------------------------------- |
| 去重 | key = `documentId + cacheKey`;同 key 在飞时直接返回同一个 Promise                                       |
| 上限 | `sentenceCount > maxSentencesPerRequest`(6)或估算 token 超 `tokenBudget` → 立刻拒成 `SENTENCE_TOO_LONG` |
| 重试 | 仅 `retryable` 错误,最多 2 次;延迟 = `Retry-After` 或 `500 × 2^attempt + jitter(0~100)`                 |
| 取消 | `cancelDocument(documentId)`:队列里的直接 reject,在飞的 abort                                           |

`MAX_SENTENCES_PER_REQUEST = 6` 这个数字在**三处共用**(content 攒批、service 切块、scheduler 上限),任一侧自写常量都会漂移。

## 5. 分块策略

```ts
const CLOUD_SENTENCES_PER_REQUEST = 2;
sentencesPerRequest(baseUrl) = isLoopbackBaseUrl(baseUrl) ? 6 : 2;
```

两类端点的取舍**相反**:

- **云端**:耗时几乎只由输出 token 决定,多句塞一条请求就是让输出串行排队。实测同样 6 句——1 条 6 句 **8.0s**,3 条 2 句并发 **3.1s**。
- **本地(loopback)**:模型串行处理请求,请求数才是杠杆,合并成大块才快(CHANGELOG 1.0.4 记录的收益)。

判定失败时 `isLoopbackBaseUrl` 返回 `false`,退回云端策略——远端才是默认场景。

## 6. 适配器与三种能力降级(`openai-compatible-adapter.ts`)

### 请求体

```json
{
  "model": "...",
  "messages": [...],
  "temperature": 0,
  "stream": true | false,
  "reasoning_effort": "none",          // 默认下发,除非已探到不支持
  "response_format": { "type": "json_schema", ... }   // 除非已探到不支持
}
```

头:`Content-Type` + `Authorization: Bearer <apiKey>` + profile 的自定义头。

### 降级矩阵

| 能力位                             | 触发条件                                                                           | 记录         | 之后的行为                                |
| ---------------------------------- | ---------------------------------------------------------------------------------- | ------------ | ----------------------------------------- |
| `jsonSchemaSupport: "unsupported"` | 400/422 且响应体提到 `response_format` / `json_schema`                             | 写回 profile | 不再发 `response_format`,靠提示词约束形状 |
| `streamSupport: "unsupported"`     | 400/422 且响应体提到 `stream`;或 `response.body === null`;或整流一个内容分片都没有 | 写回 profile | 直接走缓冲路径                            |
| `reasoningControl: "unsupported"`  | 400/422 且响应体提到 `reasoning_effort`                                            | 写回 profile | 去掉该字段重发                            |

三者都**只持久化否定态**,`undefined` 表示值得一试。写回由 `createProfileCapabilityWriters()` 装配——**三个写入器都必须接线**,漏掉任一个就会在每次请求上重复交同一笔学费(一趟白费的 4xx)。

### 纯文本两路径(chat 专用)

`completeText`(缓冲)与 `completeTextStreaming`(流式)是追问对话的自由文本路径:`readStream`/`request` 的 schema 参数传 `null` 即文本模式——**不带 `response_format`、也不做 response_format 嗅探**,返回原文且**绝不过 `parseModelContent`**(自由文本过 JSON 解析会整块判成 `INVALID_MODEL_OUTPUT`)。降级链两条路径都接齐:

- **`completeText`**:缓冲 `request()` 自带的 `reasoning_effort` 400/422 嗅探照常生效,被拒即 `persistReasoningControl("unsupported")` 去字段重发一次。
- **`completeTextStreaming`**:`reasoning` 降级探针**必须自带**——现有嗅探只在缓冲路径的 `request()` 里,照抄会把 reasoning 拒绝映射成不可重试的 `NETWORK_ERROR`,流式默认开启的 chat 在 OpenAI 官方类端点上永久失败;`stream` 被拒照旧记 `unsupported` 并**回落 `completeText`**(不是 `request()`,那要 JSON)。

`requestModel` 里 `schema === undefined` 即走文本路径:有 `onText` sink 且适配器带流式端口时走 `completeTextStreaming`(内部累积增量后回调**全量**),否则整段缓冲。

### 为什么默认关模型思考

思考模型会为一句话生成上万 token 推理:**Qwen3 实测单句 246 秒**;**DeepSeek `v4-flash` 实测 153 秒 / 14789 token**——远超 `timeoutMs` 的 120 秒上限,表现为**整页无译文而非变慢**。带 `reasoning_effort: "none"` 后同一句降到 **1.41 秒 / 135 token**。

DeepSeek 现存的两个模型全是思考模型,靠用户自己发现并勾选并不可靠,而降级路径已经让默认下发变得安全。**这条曾经的约定("绝不能默认下发,靠用户在选项页勾选")已废弃**;`disableReasoning` 字段仅为兼容旧 profile 保留,不再影响请求。

> Ollama 只认 `reasoning_effort`;`think: false` 与 `chat_template_kwargs.enable_thinking` 都被其 OpenAI 兼容层忽略。

### 超时策略

| 路径                  | 策略                                                   |
| --------------------- | ------------------------------------------------------ |
| 缓冲(`request`)       | 单次 `setTimeout(profile.timeoutMs)` 覆盖整个请求      |
| 流式(Chrome `readStream` / Kotlin `streamRawContent`) | **静默超时**:每收到一片就重置 `timeoutMs`,总时长不设限 |

流式下总时长没有意义——一段长响应本来就会超过单次超时值。另外**读循环自己 `Promise.race` 盯着 abort 信号**,不依赖 fetch 把中止传播进 body 流,卡死的流才会真的被掐断。

### HTTP 错误映射

| 状态                                                | 映射                                                           |
| --------------------------------------------------- | -------------------------------------------------------------- |
| 401 / 403                                           | `AUTH_FAILED`(不可重试)                                        |
| 404,或 400 且响应体匹配 `model…not exist/not found` | `MODEL_NOT_FOUND`                                              |
| 429                                                 | `RATE_LIMITED`(可重试;解析 `Retry-After`,支持秒数与 HTTP 日期) |
| 其它                                                | `NETWORK_ERROR`,`retryable = status >= 500`                    |

响应内容还会经 `stripSingleJsonFence()` 剥掉整块 ` ```json ` 围栏再 `JSON.parse`。

### 能力探测

`probeJsonCapability()` 发一条极小请求(要求返回 `{"ok":true}`),用于选项页的「测试连接」。保存 profile 后也会**静默跑一次**:不探的话,第一次真实解析要拿用户等待的那次请求去试错。

## 7. 流式:SSE → 分片 → 暂定成分

```
fetch(stream:true) → ReadableStream
  → TextDecoder(stream:true)
  → SseDecoder.push()            按空行切事件,只取 data: 字段,跨 chunk 缓冲半行
  → deltaContent()               取 choices[0].delta.content;畸形保活帧静默跳过
  → CoreStreamParser.push()      字符级扫描,抠出闭合的 component 并归属 sentenceId
  → ProvisionalComponents.accept()   过滤:角色在枚举内 / 区间在界内 / 与已发成分有序不重叠
  → SW streamSink → redactProfileSecrets → port.postMessage(CORE_STREAM)
```

- `SSE_DONE`(`[DONE]`)为结束哨兵。
- **两个 parser 刻意不合并**:core 信封把 component 嵌在 `sentences[]` 里、需要归属到句;detail 信封是扁的。合并就得把归属逻辑穿进两边。
- 两者都是 **key-aware 而非数括号深度**:detail 信封在 `structures` 之前还有一个 `focus` 对象,structure 内部也可能嵌对象,数深度会两头认错。
- 都容忍模型先吐 Markdown 围栏或散文(遇到第一个 `{` 才开始)。
- **分片是未校验输出**,所以 SW 侧的 `ProvisionalComponents` / `ProvisionalStructures` 只放行"能安全画出来"的那些,**并且必须经与完整结果同款的 `sanitizeCore` 脱敏**——不能因为"只是预览"就跳过。

## 8. 校验与修复

本节说明生产实现的校验/修复机制；十六类硬门逐项解释、不能硬判的语言学边界和新增规则的决策方法见 [`sentence-component-analysis.md` §7–9](./sentence-component-analysis.md#7-本地-validator-的能力边界)。

```
raw → validateCoreBatch（解析前预丢弃纯标点成分）
        ok  → putCore
        !ok → buildRepairPrompt(原句 + 校验错误 + 非法 JSON 子集) → 修复 1(jumpQueue)
                ok  → putCore
                !ok → 只保留仍失败句与本轮非法 JSON → 修复 2(jumpQueue)
                        ok  → putCore
                        !ok → INVALID_MODEL_OUTPUT(带错误摘要)
```

- **core 至多修复两轮。** 第二轮之后仍不合格才作为失败上报；detail / sentence-details / correction 仍各至多一轮。
- 每一轮修复请求都只带**当时仍失败的那几句**(`invalidRawSubset`),不重发整块，也不把上一轮已经修好的兄弟句带回模型。首轮或任一 repair 的响应若连 JSON 都无法解析，只把 `INVALID_MODEL_OUTPUT` 转成“该批全无效”的空 envelope 继续下一轮；网络、鉴权、超时与取消仍立即上抛。
- **修复轮与首轮共享同一份规则清单**(`CORE_ANALYSIS_RULES`)。修复 prompt 曾只带 peer + supplement 两条,覆盖率、角色枚举、并列/复合/简单句和译文要求全丢——一句进了修复轮,剩下的唯一语法指导就是"把成分拆开",实测越修越碎。它还明确要求：若 `PREDICATE` 内出现限定词，就在限定词前立即切开，把后续名词短语输出为 `OBJECT` / `PREDICATIVE` / `COMPLEMENT`；若 `FRAGMENT_HEAD` 多于一个，就按并列项各留一个 head、把并列连词单列成紧邻在前的 `CONJUNCTION`——**不得把并列项改标 `APPOSITIVE` / `ATTRIBUTE`，也不得把连词留在 head 里**（真机实测：同结构的逗号版本就是这样被"修"成错标的）；返回前逐条对照本轮 validation errors 自检，所有列出的错误都处理完才能返回。
- 纯标点成分走本地归一化:覆盖率规则本就允许标点不被覆盖,丢掉它即合法,渲染层会按源 Token 画回原位。Chrome / IntelliJ 的 `validateCoreBatch` 都必须在角色枚举校验前处理，因此即使模型给逗号虚构 `PUNCTUATION` / `CONJUNCTION` 等角色也不会让整句失败；流式暂定成分同样读取原 Token 的 `punctuation` 标记并拒绝纯标点，避免最终校验前短暂显示成“并列连词”。
- core / repair prompt 的 `Colon-title rule`(版本 13 前为 `SUPPLEMENT_RULE`)区分破折号、冒号后的补充说明或列举与真正并列句：补充跨度使用 `APPOSITIVE` / `INDEPENDENT_ELEMENT`，内部可分离谓语、宾语、状语仍按同层成分输出；名词短语不能连同其关系从句整体标成 `ATTRIBUTIVE_CLAUSE`（`the ones that matter` 中只有 `that matter` 是从句）。版本 13 另补 arXiv 冒号长标题的四段拆分口径与「冒号后完整独立分句按同层角色」反例。
- detail / sentence-details 的修复轮 prompt 同样携带 `DETAIL_OUTPUT_SHAPE` / `SENTENCE_DETAILS_OUTPUT_SHAPE`（含紧凑输出指令）与完整中文角色词表（主语/谓语/宾语/定语/状语/表语/补语/同位语/独立成分/片段主体/系动词/引导词/连词）——兼容模式下 response_format 缺失，修复请求若不带 shape，模型只能盲猜信封；`Focus:` / `Requested focus ranges:` 标签原样保留（假服务器按它们解析 focus）。
- **detail 响应的本地结构修复先于模型修复轮**(`sanitizeDetailResponse`):`validateDetail` 失败时先尝试排序(按 startToken)、裁到 focus 界内(不相交的条目丢弃)、贪心去重叠、替换 sentenceId/focus 回显键、截超量 grammarPoints,产物再过一遍 `validateDetail`,通过即采用——只有 structures 非数组或全部条目不可救时才进模型修复轮。排序/界内/不重叠是本地可判的结构错误,模型修复轮对它们无能为力:2026-11-16 真机实测 deepseek-v4-pro 流式对详解稳定输出多形态病态(乱序+越界、逐 token 滑动重叠、` ```json ` 栅栏),修复轮输出甚至更糟,表现为「重试永远 INVALID_MODEL_OUTPUT」。SW 侧 `ANALYZE_DETAIL` 的 INVALID_MODEL_OUTPUT 错误同时透传上游真实 message(脱敏后拼在通用文案后),不再让通用文案盖掉真凶。
- `validateCoreBatch` 还把十六条**代码实际可判的语法粒度约束**变成硬门：组件序列相邻且 Token 区间连续的两个 `PREDICATE` 必须合并；成分去掉标点后恰好一个 lexical word、role 不是 `CONJUNCTION` 且命中保守的高把握“必须带宾语”介词白名单时，必须并入其管辖短语（`after/before/down/off/over/since/until/throughout/around/inside/outside` 等常见副词、表语或连词兼类词不收）；`COORDINATE_CLAUSE` 出现即非法（≥1 个，该角色已废弃）；`CONJUNCTION` 至少含一个 FANBOYS；`ADVERBIAL` / `ATTRIBUTE` 以保守从属连词门开头时非法（5 词无条件表 `although/whereas/unless/lest/whilst`，另对 `because` 排除 `because of`、对 `though` 放行句尾单词）；`PREDICATE` 首个 lexical word 是限定词、主格人称代词或 `that` 时非法；`PREDICATE` 非首位 lexical words 含限定词时非法（`that` 刻意不算，它更常是宾语从句引导词）；单个成分覆盖全部非标点 token 且句子实词数 ≥ 4 时通常非法；片段语义角色 `{FRAGMENT_HEAD, INDEPENDENT_ELEMENT, APPOSITIVE}` 在 `MAX_WHOLE_SENTENCE_FRAGMENT_LEXICAL_TOKENS = 10` 以内豁免，超过 10 仍要求拆成片段主体与修饰语（10 是挑战集审阅后的启发式上限，不是语法定律）；`COORDINATE_CLAUSE` 首词是从属连词且整句无 `CONJUNCTION` 成分时另有补充错误（旧的「≥2 个并列分句须有连词或分号」判据已被废弃门整体覆盖）；五类从句角色的成分只有 1 个 lexical word 时非法（从句至少是引导词 + 谓语，或主语 + 谓语）；`SUBJECT_CLAUSE_INTRODUCERS = 15` 的闭集额外约束主语从句首词（刻意不收 `if/however`）；`ATTRIBUTIVE_CLAUSE` 的下一个成分是 `OBJECT` / `PREDICATIVE` 时非法（紧跟的宾语/表语一定是从句自己的）；`COMPLEMENT` 刻意豁免，宾补结构 `consider the movie that she directed a masterpiece` 合法；名词性角色 `{SUBJECT, OBJECT, PREDICATIVE, COMPLEMENT, ATTRIBUTE, APPOSITIVE}` 的 component 在非首位实词出现 `of` 时非法，必须在 `of` 前截止并把后置 `of` 短语单列为 `ATTRIBUTE`（从句、`ADVERBIAL` 与以 `of` 开头的合法定语豁免）；非从句角色成分的最后一个 lexical word 命中「几乎不可能在短语内悬垂」的介词表（`of/into/onto/upon/within/among/between/despite/during/toward/towards`）时非法；五类从句角色豁免（`what dreams are made of` 中介词可在从句内部合法悬垂），短语角色 `near the frontier of` 仍非法。**最后两条是第 17 个角色 `FRAGMENT_HEAD` 的边界**：至多一个，除非是**并列项**——每个额外 head 的紧邻前一个语义成分必须是 `CONJUNCTION`（并列名词片段被同位语 / 定语从句隔开时各项各一个 head，连词单列；把修饰语标成第二个 head 的错标照旧被拒）；存在时整句不得混入 `FRAGMENT_FORBIDDEN_ROLES` 里列举的分句级角色（`SUBJECT` / `PREDICATE` / `OBJECT` / `PREDICATIVE` / `COMPLEMENT`、四类从句角色 `SUBJECT_CLAUSE` / `OBJECT_CLAUSE` / `PREDICATIVE_CLAUSE` / `ADVERBIAL_CLAUSE`、已废弃的 `COORDINATE_CLAUSE`）——唯一例外是完整定语从句 `ATTRIBUTIVE_CLAUSE` 可以紧跟片段主体（fragment-relative：`An API` + `that returns JSON responses`），放行集合用显式集合枚举、不再展开 `CLAUSE_ROLES`；十六条硬门由双端 validator 与共享 fixture 同步守护，其余从句门（最小长度、follower 门、尾介词豁免、主语从句首词闭集）照旧约束放行的从句。其余混标等于给不成句的输入虚构主谓宾，错误文案分别为 `"a non-clausal fragment must contain at most one FRAGMENT_HEAD; a coordinated conjunct may carry its own FRAGMENT_HEAD only when the coordinating conjunction is a separate CONJUNCTION component directly in front of it (\"A\" + CONJUNCTION \"and\" + \"B\") — otherwise merge the extra span into the fragment head or retag it as ATTRIBUTE or APPOSITIVE"` 与 `"FRAGMENT_HEAD marks a non-clausal fragment and must not be mixed with clause-level SUBJECT, PREDICATE, OBJECT, PREDICATIVE, COMPLEMENT, SUBJECT_CLAUSE, OBJECT_CLAUSE, PREDICATIVE_CLAUSE, ADVERBIAL_CLAUSE, or the deprecated COORDINATE_CLAUSE; a whole ATTRIBUTIVE_CLAUSE is the only clause role allowed beside a FRAGMENT_HEAD"`（文案显式列出仍禁止的角色，不再说 all clause roles）。**validator 刻意不用词表判定「缺限定谓语」**：词形兼类（祈使句、动名词短语）会大面积误拒，模型该用而没用 `FRAGMENT_HEAD` 由提示词、黄金集与真模型评测约束。谓语边界相关硬门补的正是「模型给出的坏划分照样显示给用户」的那一段：实测 deepseek-chat 把 `She kept practicing until…` 整句只标成 `PREDICATE` + `ADVERBIAL_CLAUSE`（一个主语都没有），前四条一条都拦不住。从句边界硬门补的是另一段：实测把 `that` 单独标成 `ATTRIBUTIVE_CLAUSE`、从句的谓语与宾语平铺到主句层，页面上出现两个同级"谓语"，而这个划分**完全通过**当时的全部硬门。**缺主语本身刻意不判**——祈使句没有主语，`First, install the CLI.` 这类副词开头的祈使句在文档里很常见，按缺主语判会大面积误拒；改判「谓语开头不可能是动词」既严密又覆盖这个失败。**介词悬垂表刻意不收 `for`/`with`/`at`/`from`/`to`**——关系从句里 `the tool I work with`、`the place I came from` 让它们合法地出现在成分末尾。grammar 只在结构可信时执行：所有 component 都有可用 range/role/translation、区间句内、有序不重叠、非纯标点；unknown field、translation too long、sentenceId 等非结构错误不阻止同轮 grammar 诊断，两类错误同次报告。TS/Kotlin 逐条、逐文案一致，错误会原样进入 repair prompt。黄金集整份必须通过这套校验（`core-gold-annotations.test.ts`）。
- **译文质量硬门（非语法字段校验，双端逐字一致）**：每个最终 component 的 `translation` 必须至少含一个 Unicode Han 字符（TS `\p{Script=Han}` / JVM `\p{IsHan}`，两套写法在 15 个共享边界 case 上逐点一致——假名 `かなカナ`、谚文 `한국어`、CJK 标点 `。！`、纯 ASCII 判 false，扩展 A 区 `㐀`(U+3400)、CJK 兼容表意文字补充区 `丽`(U+2F800, astral 代理对)、`〇`(U+3007) 判 true；case 存于 `shared-fixtures/translation-quality.json` 的 `hanScriptBoundary` 组，由 TS `analysis-validator.test.ts` 与 Kotlin `AnalysisValidatorTest` 双端全量 replay——有人把 Script=Han 简化成 `[\u4e00-\u9fff]` 时三个跨区块 case 双端同时变红），且不得在 NFKC + 大小写折叠 + Unicode 空白折叠（与 segmenter 共享的显式空白类）后仍等于按 `leadingWhitespace + text` 重建的英文 span——原样回显与只有大小写/空白差异的回显都拒绝。错误文案固定为 `"translation must include a meaningful Chinese gloss for the complete covered English span instead of echoing or only copying it"。它与 grammar 错误同轮返回但不阻断 grammar 诊断、不丢 component、不降 `structureTrusted`；无 Han 与回显同时命中只报这一条。这条门解决的是「validator 通过、renderer 的 `isEchoTranslation()`把行藏掉、英文回显照样写进缓存」的静默失败：回显进现有至多两轮 repair 配额（不加第三轮），修好只缓存中文结果，最终失败不写缓存；缓存读取路径本就重跑`validateCoreBatch`，旧缓存里的回显值在读取时视为 miss 并重新请求。专名不是省略中文的理由——`JSON 数据格式`、`Spring AI 框架`、`GWTC-5.0 引力波事件目录`、`哈勃常数 H0`这类「保留专名 + 中文类型」的释义合法，纯`JSON`/`Spring AI`/`GWTC-5.0`/`H0`回显拒绝。共享 case 由`shared-fixtures/translation-quality.json`双端 replay。detail 的 translation 不强制（渐进增强字段），renderer 的`isEchoTranslation()` 保留为流式预览与旧缓存的显示兑底。

### 8.1 成分粒度的边界与并列句平铺(`CORE_PROMPT_VERSION` 8 起禁用 `COORDINATE_CLAUSE`；当前契约为 20)

只有"别让谓语吞掉宾语"这类**下界**规则时,指令型文本会被切成词级碎片。同一模型(deepseek-v4-flash,temperature 0,兼容模式)实测:

| 输入                                                                                          | 只有 peer 规则                                                                           | 补齐三条边界后                                                                 |
| --------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------ |
| `Help turn ideas into fully formed designs and specs through natural collaborative dialogue.` | 8–9 成分:`Help` / `turn` 两个 `PREDICATE`、`into` 与其宾语拆开、宾语短语误标 `ATTRIBUTE` | 4 成分:`PREDICATE(Help turn)` + `OBJECT(ideas)` + 两个整体介词短语 `ADVERBIAL` |
| 6 个祈使动词逗号串成的一句                                                                    | 16 成分 / 6 个 `PREDICATE`                                                               | 按单分句内的同层成分平铺，由本地硬门拦截相邻谓语与整句包裹                     |

四条边界:

1. `COMPLETENESS_FIRST_RULE`——**先判是否成句**:有显式限定谓语或省略主语的祈使句使用既有分句角色；不成句的标题、列表项、名词/形容词/非限定动词短语没有并列时必须恰有一个 `FRAGMENT_HEAD`，有并列时每个并列项各一个 head、连接它们的 and / or 单列 `CONJUNCTION`（被同位语 / 破折号插入语 / 定语从句隔开的并列项无法并进同一成分），可分离的后置介词、分词或不定式短语标 `ATTRIBUTE`，不得虚构主谓宾强套句型。规则里的并列正例 `"A DESIGN.md — a note — and a FRAME.md"` = `FRAGMENT_HEAD("A DESIGN.md")` + `APPOSITIVE("a note")` + `CONJUNCTION("and")` + `FRAGMENT_HEAD("a FRAME.md")`，未被隔断的并列短语仍保持一个成分；规则里内嵌了一对钉死口径的例子:**正例** `"Portable API support across AI providers for Chat, text-to-image, and Embedding models"` = `FRAGMENT_HEAD("Portable API support")` + `ATTRIBUTE("across AI providers")` + `ATTRIBUTE("for Chat, text-to-image, and Embedding models")`;**反例**祈使句 `"Install the CLI"` 是分句不是片段 = `PREDICATE("Install")` + `OBJECT("the CLI")`——祈使句没有主语但有限定谓语,错标成 `FRAGMENT_HEAD` 会把它逐出分句角色体系。component 的 `translation` 仍只翻译自身覆盖的局部短语（`FRAGMENT_HEAD` 也不例外），不新增句级 translation。这条是 `CORE_PROMPT_VERSION` 11 引入的,core 缓存键随之整体作废——旧缓存里被虚构主谓宾的片段句不会与新粒度混屏。
2. `CLAUSE_FIRST_RULE`——**再定分句层级**:只有各自带主语、由 FANBOYS 或分号连接的才是并列句；但并列句也必须继续拆成顶层的 subject/predicate/object 等同层成分，只把 FANBOYS 标成 `CONJUNCTION`。`COORDINATE_CLAUSE` 已废弃，prompt 与 validator 都禁止输出。
3. `PREDICATE_SCOPE_RULE`——`PREDICATE` 只覆盖动词组本身(含 `help/let` 后的原形动词链,`Help turn` 是**一个**谓语);两个 `PREDICATE` 不得相邻。
4. `PREPOSITIONAL_PHRASE_RULE`——介词与它管辖的一切(含并列宾语)是**一个**成分,成分也不得以介词收尾;动词或介词管辖的名词短语永远不是 `ATTRIBUTE`。**紧跟名词短语的介词短语标 `ATTRIBUTE`,修饰动词或整句的标 `ADVERBIAL`**(`the development` + `of applications` = `OBJECT` + `ATTRIBUTE`),量词与部分结构没有例外;已经嵌在另一个介词短语里的不再拆(`without looking at any of the code` 是**一个** `ADVERBIAL`)。旧文案把 `ATTRIBUTE` 限死成「名词短语内部的修饰语」并只给前置修饰的例子,后置介词短语于是无处可归,模型一律退回 `ADVERBIAL`——这与黄金集 conventions 及手工标注(`an open standard` + `for connecting AI tools…`)矛盾,而 `the development of applications` 正是技术文档最高频的结构。

**顺序是规则的一部分**:分句规则必须排在 `PEER_COMPONENT_RULE` 之前,`PEER_COMPONENT_RULE` 本身也收窄为"在单个分句之内"。两条平列摆着时实测同一句会在两种切法之间跳(同一 prompt 连发两次得到 7 成分 / 0 谓语与 17 成分 / 2 谓语两种结果)。`prompts.test.ts` / `PromptsTest.kt` 用 `indexOf` 钉住这个顺序。

两端提示词逐字一致由 `shared-fixtures/core-prompt-parity.json` 钉住(整段 prompt 存进 fixture,规则文本、章节顺序、分词结果任一处分叉都会红)。改提示词的姿势:两端一起改 → 更新 fixture → 升 `CORE_PROMPT_VERSION`(键会自动作废旧粒度结果)。

### 8.2 Token 坐标变化与版本

`tokenize()` 现在把白名单点号缩写（如 `U.S.` / `Ph.D.`）、小数/千分位/语义版本号、带 scheme 的 URL 与邮箱各作为**一个 Token**。通用姓名 initials 链（如 `J. R. R.`）不会合成一个 Token；它只在 `segmentBlock()` 的分句边界阶段持续向后合并，避免姓名中间误断。这不是显示层细节：core component span 与 detail focus 都以 Token ID 闭区间定位，任何拆分变化都会让旧缓存区间指向错误文本。此前 `CORE_PROMPT_VERSION = 6` 同时覆盖 core prompt 粒度规则与 tokenization 的变化；版本 8 让并列句 prompt 与已废弃 `COORDINATE_CLAUSE` 的 validator 契约一致；版本 9 强化 repair prompt 的限定词切分与逐条自检，并配套 core 至多两轮修复；版本 10 补齐从句右边界、后置介词短语与系表结构口径，并要求译文覆盖整段成分；版本 11 增加 completeness-first 判定，让无谓语片段使用唯一 `FRAGMENT_HEAD`，同时明确祈使句不是片段；版本 12 把 `etc.` 合并为单个非标点 Token，并按可收句缩写处理；版本 13 面向页面级英文覆盖重写双端规则：删除与黄金集 conventions 重复的旧条目（独立的 `SUPPLEMENT_RULE`、`Compound-sentence`、`Simple-sentence` 并入分句层级叙述），页面语料新句型（片段内嵌定语从句、arXiv 冒号长标题、VP/NP 并列、finite/non-finite when、allow/force/let、零关系词从句、非限定补足成分、PP 依附四类、专名中文类型）全部以「正例 + 最接近反例」对偶给出，单句规则段预算实测 8207 → 10903 字符（+33%，预算测试钉住 ≤1.35x）。同版本 detail 修复轮补上输出模板与完整中文角色词表（低频角色 表语/同位语/补语/独立成分/片段主体 不得在修复后丢失），`DETAIL_PROMPT_VERSION = 7` 同步提升；版本 14 让 repair 错误按 sentenceId 分组序列化(含 missing/duplicate 四类路径与 rawOccurrence,错误路径改用模型所见 JSON 的原始 components 下标)；版本 15 新增 Trailing-citation 与 Heading-number 两条教学规则(句末书目引用并入前一成分、章节编号不单独成片段主体),规则段预算系数 1.35→1.42;同批 `<math>` 文本改读可见 MathML(alttext 是 TeX 源码,弃用),token 文本变化使 `DETAIL_PROMPT_VERSION = 8` 同步提升；版本 16 把散落的 Field-label/Heading-number/Colon-title 规则收口成按优先级执行的 `COLON_STRUCTURE_RULE`(先判冒号后是不是完整分句,再判 section/caption label,再判长标题重命名),并把 `GWTC-5.0`/`II.2.1`/`spring.ai.tool` 等点分标识符整体化为一个 Token；token 坐标再次变化,`DETAIL_PROMPT_VERSION = 9` 同步提升；版本 17 为 `the development` + `of applications` 这类新硬门修复结果钉住「开发过程」+「应用程序的」的自然局部译文，detail 同步加入可组合译文教学并升到 10。版本 18 让并列片段（两个并列项被同位语 / 插入语 / 定语从句隔开）合法化：每个并列项各一个 `FRAGMENT_HEAD`、连词单列 `CONJUNCTION`（validator 只对「额外 head 紧邻前一个语义成分是 `CONJUNCTION`」放行，把修饰语标成第二个 head 的错标照旧被拒），同时补上 repair 指令「不得把并列项改标 `APPOSITIVE` / `ATTRIBUTE`、不得把连词留在 head 里」；版本 19 修正该指令在非 FANBOYS 并列（逗号 / 分号 / `vs` 连接,2026-11-02 HyperFrames vs Remotion 页 7/49 句两轮修复确定性失败的真机死锁）里的自相矛盾——无连词可单列时旧指令把 validator 的两条合法出路全封死,模型只能把 `,`/`；`/`vs` 虚构成 `CONJUNCTION`:现在按连接方式分流,core 规则教「短并列整体一个 head(连接标点随之覆盖)、长并列首项 head + 后续项 APPOSITIVE,标点与 vs 永不标 CONJUNCTION」,规则段预算系数 1.42→1.48;版本 20 把该判定改为**逐项**——混合列表(`A; B; and C`)里分号隔开的中间项一律 `APPOSITIVE`,即使末项前还有 and(该 and 仍单列 `CONJUNCTION`),修复轮指令同步改为逐项判定(每个额外 head 只看紧邻前一个语义成分是不是 FANBOYS 连词,与 validator 硬门逐字同口径;2026-11-03 真机:该形态 6/6 试验全败,三轮输出逐字相同);版本 21 补词条式「名词短语 - 定式谓语」输入的完整分句口径(词条就是定式谓语所缺的主语,如 `Tool Calling - Permits the model to request the execution of tools`,后置 of 短语照常单列 `ATTRIBUTE`),并给此前**没有针对性出路指引**的「FRAGMENT_HEAD 与分句级角色混用」错误补修复轮指令——先重判输入是否成句,成句则去掉 FRAGMENT_HEAD 按分句重析,确非分句则保留唯一 head 并降级混入的分句级角色(2026-11-24 真机:该形态两轮修复输出逐字相同),规则段预算系数 1.48→1.53;detail 未动，保持 10。输出 JSON 形状未变化，`CORE_SCHEMA_VERSION` 保持 `3`。

### 8.3 黄金集 runner 的 provider 端点

手动真模型 runner 在加载 Vite、输出日志和发送请求前解析 `CORE_EVAL_BASE_URL`：只接受 HTTP(S)，拒绝 URL credentials、query 与 fragment，并把尾斜杠规范化掉。completion URL 从这份已验证 URL 构造，控制台与 candidate artifact 也只记录同一份 safe URL，避免凭据泄露或请求语义与评测记录不一致。该约束不改变 API key/provider error 脱敏，也不改变 `reasoning_effort` 与 `response_format` 的 400/422 降级。

### 8.4 页面级覆盖版本的三次配对评测结论(deepseek-v4-flash,temperature 0,pipeline 模式)

页面级 prompt/validator 收口当时为 `CORE_PROMPT_VERSION` 13 / `DETAIL_PROMPT_VERSION` 7 / `CORE_SCHEMA_VERSION` 3,以**两套 corpus、各三次 baseline/candidate 配对**验收,`--compare-manifest` 机器校验 corpus/sentenceOrder/endpoint/model/batch/temperature/reasoning/response-format/timeout 逐项一致。**下表数字归属 13/7 与 corpus v1,记的是那次收口的历史结论**:

- **固定 40 句**:最终整句 exact mean 0.875 → **0.84167**(35/33/33 of 40),labeled span F1 0.92496,role accuracy 三对均 100%。
- **页面目标 corpus(20 句,Spring AI + arXiv 句型)**:finalFailures **3 → 0**(旧稳定失败 `spring-fragment-relative`/`arxiv-dark-siren-title`/`spring-verb-nested-pp` 全部消灭),exact mean 0.46667(10/9/9 of 20),labeled span F1 0.74663,role accuracy ~98.5%。口径注:baseline 按**冻结 partition** 记账(这是 baseline 不可变约定的直接后果),而这 3 个失败里有约 1.5–2 个(视 run,`spring-fragment-relative` 在 candidate 侧三份输出均结构合法、只差 span 粒度)在新 validator 的 fragment-relative 放行下**本来就不会发生**——「3 → 0」混合了 prompt 教学的真改善与 validator 放行的重算效应,不能全部归功于教学。
- **两套口径下 `correctToWrongOrFailure` 均为 0**;visible 的 exact 缺口收敛为三句真退化 + `nonfinite-when-phrase` 教学空隙,记为 v14 回归靶:系表合并成单个 `PREDICATE`(`ho-clause-1/2`)、OBJECT 吞分词后置 ATTRIBUTE(`spring-vp-coordination`)、图注 FRAGMENT_HEAD+ATTRIBUTE 双重合并(`arxiv-figure-caption`)、非限定 when 短语的后置修饰归口无钉死正例。
- 评测数字须按**评分器预测尾标点归一化**口径读取(见 [`build-test-release.md` §3](./build-test-release.md));页面 corpus 与 40 句 corpus 的总分**不可直接比较**——句型分布不同,页面 corpus 的 exact 显著更低是挑战集使然,不是回归。
- **v14 重评前必须先落页面 corpus v2/v3**:`spring-np-coordination`(末成分 `79..116`)与 `spring-zero-relative`(末成分 `152..214`)在 v1 中覆盖了句尾标点,与黄金集「标点总体不覆盖」约定不一致(v1 冻结后复核发现;`spring-portable-api-fragment` 与黄金例外句同文镜像,不算第二例外)。v1 这 2 句对「守约定不覆盖标点」的模型存在约 2/20 的 exact 惩罚偏置——评分归一化只裁预测多盖的尾标点,不补预测少盖的;黄金例外句自身对守约定模型也有同款约 1/95 偏置。重钉为 `79..115` / `152..213` 并升 corpus version 后再解读 v14 数字,否则偏置会混进对比。**v3(2026-09-12 补)**:spec D7 还要求 arXiv 三句按真页面原文重核——`arxiv-figure-caption` 与 `arxiv-table-definition` 在 v1/v2 里是省略了 `Figure 2:` / `Table 1:` 标签与绘图风格括注的改写文本,现按真页面 verbatim 文本重钉,边界由生产 tokenizer 在该文本上重新导出(v3 冻结;v3 的 baseline 与 candidate 都还没有跑)。

**15/8 的验收状态(2026-09-12 批次)**:P0 修复通道改用原始诊断坐标后,离线差分对两份旧真机 artifact 断言接受集合、成功 components 与错误文案均无差异(仅错误路径下标变化),并有新增单测覆盖;页面 corpus 升 v2、baseline 三份已冻结,但 candidate 三次配对与固定 40 句评测**尚未完成**——run2 因模型返回的 sentenceId 集合与 strict artifact 记账不符被拒,随后调用遇到 HTTP 402 `Insufficient Balance`,已停止付费请求。因此 15/8 **不得引用上表的 0.84167 / 0.46667 / `correctToWrongOrFailure` 为 0 等数字**,它们不属于本版本。

**16/9 的验收状态(2026-09-15)**:按「复杂句划分正确」目标对真机失败逐句重放,定位到脚注 DOM 污染、冒号结构无优先级、caption label 独立成主体、点分标识符拆碎、纯符号译文误进 Han 修复轮五类根因。脚注只在 Chrome DOM 提取层排除(文本分句层曾误杀 `IV.2`,审核后删除);冒号规则合并为三步决策;点分标识符双端整体化。真机同一版三次失败率 6.2%/5.5%/4.2%(模型方差 2.0pp,均低于旧版 9.0%);脚注粘句与 GWTC 标题修复在三次中均稳定 3/3。固定 40 句一次评测 exact 35/40、span F1 94.0%、role accuracy 100%、0 failures。审核修正版全页复测因 DeepSeek 402 全部网络失败,不能用于划分结论。

## 9. 缓存(`analysis-cache.ts`)

- 库 `english-syntax-learning-v1`,version 2,三 store。**v1→v2 升级直接清空**:键构成变过(去掉了 profile / 模型 / 提示词维度),旧键永远查不到。
- 每条记录带 `estimatedBytes`(JSON 字节 + 256);每次 `put` 后跨三个 store 按 `lastAccessedAt` 升序淘汰到 `limitBytes` 以内。
- `nextTimestamp()` 保证单调递增,同毫秒内多次写入也不会撞 LRU 顺序。
- 导入导出只涉及 `core` / `detail`;`correction` 绑页面实例,跨人不可命中。导入是**本地优先合并**:已有键跳过,整批一个事务,最后统一执行一次 LRU。
- 选项页与 SW **直连同一个库**(同 `DATABASE_VERSION`),大文件不过消息通道;IndexedDB 事务自身保证并发安全。

## 10. 鉴权暂停机制(`service-worker.ts`)

一旦某 profile 返回 `AUTH_FAILED`,SW 用 `pausedProfiles`(id → 凭据指纹)把它挂起:

- 指纹 = `[baseUrl, apiKey, model, 排序后的 headers]` 的 JSON。**用户改了凭据,指纹变化即自动解除暂停。**
- 暂停期间:`ANALYZE_CORE` 仍返回缓存命中 + 批级 `AUTH_FAILED`;`ANALYZE_DETAIL` 先查缓存,未命中才报错;预载与纠正直接报错;chat 直接 `AUTH_FAILED`。
- 「测试连接」**不受暂停门拦截**(这是用户显式自检),成功即解除——修好服务端后无需重载扩展。

**IntelliJ 对应物**(`intellij-plugin` 的 `session/ProfilePauseRegistry.kt`,实例是 `PreviewSessionManagerService` 里的应用级单例):指纹组成同款,但 apiKey/自定义头在 PasswordSafe,经 `ProfileRepository` suspend 组装。暂停门在 `PreviewSession` 会话层(Chrome 在 SW 路由层——IntelliJ 的 `AnalysisService` 无 dispatch 概念):dispatch/用户重试前置查表,命中即回落 `lookupCore` 纯缓存(未命中句 AUTH_FAILED 失败,暂停优先于绕缓存);detail 先查缓存未命中报 AUTH_FAILED;chat/feedback 直接 `CHAT_ERROR`/`FEEDBACK_ERROR`(无缓存兜底语义)。core 的 outcome failures 与五条路径抛出的 `AUTH_FAILED` 都上报暂停表。解除路径三条:设置页保存后指纹比较(**经 BackgroundDispatcher 后台执行**,不占 EDT;`activateForm` 的 setActive 也先经 saveForm 覆盖)、测试连接成功无条件解除、profile 删除清理死 key。

## 11. 脱敏

`redactProfileSecrets(text, profile)` 把 `apiKey` 与所有自定义头的值在文本里替换成 `[redacted]`。覆盖:

- `sanitizeCore()` —— 所有 `CORE_RESULT`;
- `sanitizeDetail()` —— 所有 `DETAIL_RESULT`;
- `CORE_STREAM` / `DETAIL_STREAM` 的每一片;
- `CHAT_STREAM` 的每一片与 `CHAT_RESULT` 的 `answer`(chat 全程纯文本,同样不能因"只是对话"跳过);
- `PROFILE_TEST_RESULT` 里回带的 provider 错误详情截断到 300 字符。

纯缓存模式没有 profile,也就没有可脱敏的密钥,直接返回。

## 12. 云端朗读合成(语音源,双端)

朗读的云端语音(OpenAI 兼容 `/v1/audio/speech`,如硅基流动)是**模型调度器之外的旁路**:合成快、无 schema、无修复轮,双端各自内联处理。默认关、失败回落本地系统语音、双双失败才报错——未配置时行为与 1.7.0 逐字节一致。

- **配置独立于模型 profile**(LLM 与 TTS 常不同家):Chrome 存 `chrome.storage.local` 键 `tts-source.v1`(config-repository 的 `loadTtsSource`/`saveTtsSource`),**apiKey 只存 SW 侧,永不下发 content**——会话快照只带 `tts: { enabled }`,content 只需知道选哪个 Speaker 实现。IDEA 存 `ProfileState` 的 `tts*` 字段(非密钥)+ PasswordSafe(`TtsSourceRepository`,固定条目 `tts-source`),密钥不进明文 XML。
- **Chrome**:content 每 documentId 一个 `CloudSpeaker` 单例(裁决:Audio 元素没有 speechSynthesis 的全局 cancel 副作用,跨块接管靠单例),`speak` 发 `TTS_SYNTHESIZE` → SW 内联 fetch(`response_format: "mp3"`,10s 超时,voice 拼模型前缀 `Model:anna`)→ `TTS_AUDIO`(base64)→ `Audio(dataUri)` 播放;**代际作废**:新 speak/stop 使在途请求作废,晚到音频丢弃。快照 `tts.enabled` 置位才装配单例,禁用 = 每块本地 speaker(现状)。显式手势会话(选中/悬停/右键)不走 START_SESSION,保持本地语音(裁决:扩协议面成本不成比例)。
- **IntelliJ**:`CloudSpeechSpeaker`(speak 即返,后台协程合成——调用链在 JBCefJSQuery 泵上,阻塞会停摆桥消息)包装 `ProcessSpeechSpeaker` 兜底;配置懒读 + 5 秒缓存(PasswordSafe 是 suspend+IO,装配链在 EDT 摸不到),`HttpTtsFetcher`(java.net.http,`response_format: "wav"`,内存 AudioInputStream 直开 Clip)。`PreviewSession` 恒构造云端包装,未配置/禁用直走本地——设置改动最迟 5 秒后生效,装配链零改动。云端+本地双失败才异步 `TTS_ERROR`(按最近一次 `launchTts` 的 sentenceId 归句)。
- **配置即时生效**:Chrome 所有会话形态(整页/Alt+T/选区/右键)统一装配云端单例,IDEA 任意会话路径共用——云端与否由每次点击实时读配置决定,与「开始学习」/会话启动顺序解耦(真机教训:快照式生效时机连踩三轮)。
- **音频格式与增益**:Chrome 端 SW 回 mp3、页面 WebAudio(AudioContext + GainNode ×2.5)播放(`volume` 上限 1.0,增益只能走 GainNode;解码被拒/上下文被自动播放策略拒都回落);IDEA 端请求裸 PCM(44.1kHz)自包 wav 头再样本级放大(流式生成的 wav 容器长度字段异常,Java 严格解析器拒、Chrome 宽容能播——idea.log 实锤的 Audio data < 0 根因)。
- **来源三态可见**:☁ 云端 / ⚠ 回落(带原因) / 未配置静默;IDEA 决策日志(不含 Key)写 idea.log。
- **无缓存**:P0 重复点击现拉(裁决);无重试、无修复轮。

## IntelliJ 插件的模型链路(Kotlin 侧)

与 Chrome 端同一骨架,差异点:

- **优先级**:五档同名同序(`USER_RETRY > DETAIL_CLICK > ACTIVE_VISIBLE_CORE > OTHER_VISIBLE_CORE > ACTIVE_PREFETCH_CORE`)。IntelliJ 侧多一档语义:非活动预览的可见块走 `OTHER_VISIBLE_CORE`(Chrome 端只有单文档,用不到)。
- **分块**:`isLoopbackBaseUrl` 判定本地端点(Ollama 等)时每请求 6 句,云端 2 句——与 Chrome 端的 `CLOUD_SENTENCES_PER_REQUEST` 语义一致。
- **缓存**:SQLite(`analysis_cache` 表,跨 core/detail store 的 LRU,键与 Chrome 扩展逐字节一致),导入导出格式与 Chrome 选项页互通(`english-syntax-cache` v1)。设置页显示当前条目数/估算占用,经二次确认可清空 core 与 detail 全部缓存;只删除持久缓存,不停止在途请求、不移除预览页已渲染卡片。导入/导出按钮也挂在设置页:FileChooser 对话框留在 EDT,序列化与文件读写经 `BackgroundDispatcher`(`executeOnPooledThread`)在后台执行、结果 balloon 反馈(`已导出 N 条` / `已导入 N 条,跳过 M 条`,格式校验失败整体拒绝并按 Chrome 选项页同款文案说明原因)——与清空按钮的 `runBlocking` 不同,**导入导出不得在 EDT 上 `runBlocking`**。连接经 `SQLiteDataSource` 直接实例化,**不用 `DriverManager.getConnection`**——后者依赖 sqlite-jdbc 的 ServiceLoader 自动注册,在 IDEA 插件 classloader 下不可靠,曾抛 `No suitable driver found for jdbc:sqlite:` 导致 Action 点击静默失败;`SQLiteDataSource` 不碰全局驱动注册表,动态卸载也无类加载器泄漏。
- **Profile 快照即时刷新**:会话在 `obtain` 时取一次 `repository.active()` 快照,此后设置页「启用」(`setActive`)与保存激活 profile(`applyForm` 且表单 id 即当前激活 id)都会经 `ProfileRefresh` seam 调 `PreviewSessionManager.refreshProfile()` 给全部会话重下快照——已开会话的新请求立即用新 profile,无会话时是幂等 no-op。接线放在 Configurable 侧而非 `ProfileRepository`(仓库是纯状态层,反向依赖会话管理会形成倒置;`PreviewSessionManagerService` 已依赖仓库)。
- **降级**:`JsonSchemaSupport`/`streamSupport`/reasoningControl 三块与 Chrome 端对称,只持久化否定态。设置页「测试连接」按钮(ConnectionProbe)会先保存 profile、再经 `probeJsonCapability` 打一次真模型探测,把 JSON schema 支持态写回 profile 并在状态栏反馈——与 Chrome 选项页「测试连接」同套路。
- **修复 pass**:整块校验失败只把非法句送修复(`jumpQueue` 同优先级插队),修复后仍失败记 `INVALID_MODEL_OUTPUT`,兄弟句不受连坐。
- **追问对话(`AnalysisService.chat`)**:骨架外只读旁路,与 Chrome 端 §2.2 同款约定——**不查/不写缓存、无修复轮**(自由文本无 schema 可校验,模型错误原样上抛,`chatFailureText` 加错误码名前缀后经 `CHAT_ERROR` 明示)。`buildChatPrompt`(`Prompts.kt`)首行 `Discuss the verified translation analysis with the reader.` 是**函数内字面量,不进 contracts.json 的 `promptFirstLines`**——那张表被双端 contracts 钉死,与 Chrome 端「不进 `PROMPT_FIRST_LINES`」同约定;五段结构(中文回答系统指令,含「邻段仅供参考、答案只谈本句」追加句 → `serializeSentence` + 紧凑 core → `Surrounding context` 骨架段 → 历史 → 问题)与 Chrome 端逐字相同(2026-11-28 补段落级上下文段,骨架与 `none` 占位见 §2.2,双端逐字节一致由 `PromptsTest` 的 11 段逐字断言钉住)。邻段 surroundings 由 connector 把桥类型 `PageMessage.ChatAsk.ChatSurroundings` 映射成 model `ChatSurroundings`,经 `launchChatAsk` → `AnalysisService.chat` 穿参进提示词(null 或单字段 null 落 `none`)。调度走 `DETAIL_CLICK` 档(用户显式手势),documentId 带 **`"${documentId}:chat"` 隔离后缀**——`stop()`/`onGenerationChanged`/面板关闭(`Disposer` → `disposePreview`,走 manager 长命 scope 避免与 session job cancel 竞速)三处都追加 `cancelDocument`,chat 的取消不连坐该预览在跑的 core/detail,反之亦然;漏回收会让静默超时的流式回答在预览关走后无限期占住并发槽。**cacheKey 按轮唯一**(conversationId + 问题 SHA-256 前 16 个十六进制字符)——调度器按 `documentId\0cacheKey` 合并在飞请求,同会话两问共用 key 会直接拿到第一问的答案(串答案)。**文本双路径** `completeText`(缓冲)/`completeTextStreaming`(流式):schema 为 null 的文本模式——不带 `response_format`、不做 response_format 嗅探,返回原文**绝不过 JSON 解析**;reasoning 降级两条路径都接线(缓冲走 `request()` 自带嗅探;流式自带探针,被拒去掉 `reasoning_effort` 字段重发仍流式,`stream` 被拒记 `unsupported` 并回落 `completeText` 而不是 JSON 路径)。流式**累积器声明在调度 run 块内部**(可重试错误静默重跑时从零累积,否则两次尝试的流拼成「AB…AB…」),`onStreamedText` 每次回调的都是**截至目前的全量回答**且先过 `redactSecrets`——与 `CHAT_STREAM` 的整段重画约定配套。
- **纠正反馈(`AnalysisService.analyzeWithFeedback`)**:克隆 Chrome `reanalyzeWithFeedback`——单句、首轮 `buildCorrectionPrompt` + **至多一轮修复**(`buildCorrectionPromptRepair` 收**平铺** errors,单句无需 RepairErrorGroup 分组;`jumpQueue` 插队,Chrome requestModel 的 jumpQueue=true 同款)。两条 prompt 首行(首轮 `Reanalyze the supplied sentence using the reader's correction feedback.` / 修复轮 `Repair only the structure of the invalid correction analysis while preserving the entire correction context below.`)与 Chrome 端逐字相同,且是**函数内字面量,不进 contracts.json 的 `promptFirstLines`**——Chrome 端 correction 首行本就不在 `PROMPT_FIRST_LINES`(表恰五键),故零 contracts 变更。与 chat 同为**无缓存旁路**(裁决:SQLite 无 correction 槽位,纠正是一次性探索输入),但刻意分叉两处:调度走 `USER_RETRY` 档(用户显式重试语义,非 `DETAIL_CLICK`),documentId 用**页面 documentId 本身**(不带 `:chat` 式隔离后缀——Chrome 同款,被 stop/换代的 `cancelDocument` 连坐取消是预期语义);调度 cacheKey 仍掺 feedback 文本哈希(chatCacheKey 先例)——不同反馈文本必须各自成请求。失败抛 `ExtensionFailure`(消息已在服务边界脱敏),由会话层转 `FEEDBACK_ERROR`;成功经 `applyOutcome` 落账并复用 `CORE_RESULT` 重画(桥与渲染语义见 [protocol.md](./protocol.md) 的 IntelliJ 小节)。
- **流式**:分片先经 `ProvisionalComponents`/`ProvisionalStructures` 安全过滤(角色枚举、区间界内、有序不重叠)再作为 `CORE_STREAM` 推给页面;分片不写缓存、不改相位——与 Chrome 端约定一致。
