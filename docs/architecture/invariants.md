# 不变量与陷阱

- 模型并发由服务端控制，不把管理员的并发数写进插件。等待者先于新请求参与调度；只等未派发的准入，不重放已调用供应商的请求。`LearningQueueTest`、`GatewayTest`、`deploy/m0.mjs` 双用户场景验证公平性、取消和每人一次结算。

- 平台供应商、模型名、接收地址和定价仅用于管理与服务端处理，普通用户页面和授权快照不读取或下发这些配置。授权前说明发送内容、第三方处理、服务商可能变更及撤销方式；自配用户仍可查看自己的配置。`DeviceGrantTest`、`LocalLoginTest` 检查返回正文而非仅检查是否可见。

- 插件设备令牌不等于网页会话，不经 URL 传递。匿名 GET `/account` 需跳转 `/login/page`，常规登录成功回账号页，避免插件打开空白错误页。API 不跳网页，网页会话也不能读取设备额度接口。`LocalLoginTest.accountLinkWithoutBrowserSessionReturnsAfterLogin` 和 `syntax-portal/browser.mjs` 覆盖。

- Chrome 平台详解预览不是最终结果。临时结构解析或显示异常只能停掉本轮预览，不能中断接收或再派发；取消、模型错误与最终校验仍有效（`analysis-service.test.ts`）。流中断保留已验证的请求号前八位；只有明确未派发的对应 400/413 响应才提示请求格式或长度问题（`official-client.test.ts`）。

- 受管 SSE 的协议结束与 HTTP 尾块到达不是同一时刻。完整正文、stop、用量、`[DONE]` 都通过校验后，主动取消连接导致的清理 I/O 异常不能把成功改成 `PLATFORM_ERROR / RESPONSE`；仅收到用量不能算成功。`ManagedTest.completeEventsBeforeHttpTrailer` 阻塞尾块复现，`ProviderTest` 守住截断失败。

- 设备登录与模型发布独立。平台同意 `PLATFORM_V1` 不绑定供应商、模型或基址；旧设备的明确范围不能静默扩大，超出时只暂停派发，账号页一次确认，不换设备、不续期、不复活已撤销凭据。`DeviceGrantTest`、`FirstLearningTest` 和双端授权测试守住边界。
- 受管 API Key 和头值至少 16 字符。单字母会命中正常 JSON 的 `translation` 等字段，不能靠跳过回显检查解决。`ManagedTest` 覆盖短值、继承、替换及跨帧回显；`FirstLearningTest` 覆盖真实网关拒绝回显，试调和普通派发均保留原值子串拦截。

- `Ledger` 在同日首次认领时，仅压力分级扣除当前请求已锁定的预留，否则刚好用满预算会误拒 503 SITE_BUDGET。全桶硬上限仍含本次；新预留、跨日与降级不得扣除。`LedgerTest.sameDayExactHoldCanDispatchOnlyOnce`、`AdminTest.thresholds` 覆盖等额、其他请求触发九成与越限。

- Chrome 空 refresh 不能证明授权失效：断网或 SW 被终止可能丢失轮换响应。保留账号定位但绝不回填旧令牌，`official-auth.test.ts` 覆盖重启、缓存和请求次数。
- Flash 非 stop 不成功，但不能在 finish_reason 处提前放弃后续用量，否则兼容流的费用证据丢失。`ProviderTest.flashStreamFinalUsage` 覆盖同帧和独立尾帧。

**IDEA 授权或恢复可用不等于同意扫描。** 无配置且无自配缓存时必须在启动与悬停手势接线前引导设置；只读转可用必须废弃旧会话，否则旧预览滚动会产生付费请求。`OfficialSessionTest.firstGestureOffersSetupInsteadOfScanningEmptyCache`、`OfficialAuthTest.recheckCannotTurnCacheOnlyGestureIntoPaidScan` 覆盖。隐藏的自配表单不得在 Apply 时覆盖原凭据（`ProfileRepositoryTest.officialApplyNeverOverwritesHiddenCustomProfile`）。

**查看缓存不是解析许可。** 不能只换按钮文案或只关预载，否则额度恢复后，未命中句会被自动发送。SW 用只读文档 ID 绑定到整个会话，切换读写模式换文档，重启依旧只查缓存。`service-worker.test.ts` 的 pins an explicit official cache read 用例覆盖跨重启、账号分区及旧代次拒绝；同套件拒绝网页与子框架伪造设置操作。

**旧快照不能单独上线。** 快照会复活其后注销的设备；必须离线校验并导入独立、最新、完整的删除日志，再由 `Retention` 启动重放。`deploy/restore-check.sh` 先证明快照中确有旧设备，再检查删除账号、身份、设备归零且对照账号存活。缺日志或校验失败不能恢复流量。

IDEA 官方链路（`OfficialSessionTest`）：跨片检查不能先把候选令牌前缀交给追问桥，后续报错无法撤回已发内容；保留可能匹配的尾部，其余即时发送。EDT 不得用 `runBlocking(IO)` 等待 PasswordSafe，凭据交互可能反过来等待 EDT；用挂起绑定并异步返回。

IDEA 官方修复与下述 Chrome 同限。调度去重必须原子登记且共享完整回执；断流后可见块重报不得自动派发 FAILED 句，避免重复扣费。缓存按文本命中后需重绑临时句 ID 再验证，否则换块离线不可用。守护：`OfficialSessionTest`，`render.test.ts` 保证扣费提示不被通用网络错误吞掉。

Chrome 选项页：账号操作返回后，在读取预载前登记返回代次。否则迟到的同代 `learningReady` 会触发普通状态刷新，抹掉退出独有的撤权失败提示。异代通知仍须立即作废旧读取。守护：`options.test.ts` 的两种 `learningReady` 时序。

Chrome 账号隔离：以手势发起时显示的代次为准，不能选完文件或执行退出时再取当前账号，否则会误写或删除另一账号的缓存。预载同意按账号保存，轮换只消费令牌，不丢缓存定位；退出才清定位。守护：`official-auth.test.ts`、`options.test.ts`、`official.spec.ts`。

Chrome 官方修复：不能仅传失败句，也不能重新 stringify 模型输出，否则 RepairChain 摘要不匹配。传上一轮实际批次、逐字原文、原始和上轮 requestId，以 groups 表示本轮失败集。groups 和每份 errors 各限 64，否则 Job 拒收；截组时须为每个失败句保留一组，不能让前句重复实例挤掉后句。切换时须同时废弃在飞请求、缓存事务和停靠追问；否则旧流会写回。守护：`official-client.test.ts`、`official.spec.ts`。

官方降级：认领被拒不是结算不确定，不能改报 UPSTREAM_ERROR。首轮已派发，故 dispatched=true；未提交返回原业务码与状态（撤权 403、预算不足 503），心跳已提交则沿用原格式，SSE 只发一个 error。`GatewayTest.fallbackRevoked`、`fallbackBudget`、`fallbackAfterHeartbeat` 守护。

官方出口：模板字节不是封装后输入上界，必须计入转义和服务器参数，两种传输形态取大，且每次派发单独认领。缺可靠模型上界不注册，禁止跟随重定向或用收到的错误文本决定重试。断流已收到可信 usage 时仍要交结算，否则误占全站满额；平台错误不扣用户。`ProviderTest.boundedOperations`、`fallbackOnlyOnce`、`truncatedAfterVerifiedUsageChargesOnlySite` 守护。

官方修复：幂等判重必须先于消费父请求，条件更新父 ID 与独立预留同事务，否则同键重查被误拒、并行抢修可能多派或留下冻结。`GatewayTest.repairBoundToPreviousOutput`、`concurrentRepair` 用真实设备令牌、账本、Redis 和假模型调用数守护；断流不能跳过结算。

官方结算：未知结果与未核实成本分开，只有 UNVERIFIED 能追加一次差额；只允许最新尝试结清尚未到期的用户预留。否则有用量的 UNKNOWN 重复回调会冲减全站两次，降级中迟到的首次账单还会提前释放积分。`RecoveryTest.knownPlatformCostOnlyOnce`、`lateFirstCostCannotConsumeFallbackHold` 钉住。

每一条都是**已经踩过**的坑。格式统一为:规则 → 为什么 → 违反时的症状 → 守护它的测试。

> `AGENTS.md` 是这份清单的权威简版(一页读完)。**两处冲突时以 `AGENTS.md` 为准**,并把这里改掉。

## 服务端授权

- 短期授权按摘要、授权 ID 和到期时间同步维护索引，限容且只回收到期项，否则积压的确认会耗尽内存并拖慢每次写入。守护：`boundedGrantsReclaimEarliestExpiry`。
- 绑定须在插入语句内对有效账号 `FOR SHARE`，与注销事务先更新账号再删身份的顺序配合。普通快照可能读到注销前的状态，导致身份在清理后重新挂回已注销账号。守护：`bindingWaitsForDeletionAndRechecksAccount`。

## 跨层协议

### I-1 协议三层校验必须同步

**规则** 新增 / 修改 `ResponseMessage` 成员时,三处缺一不可:`shared/protocol.ts` 的类型、SW 侧的校验与路由、content 侧 `isRuntimeResponse` 的 switch case。

**为什么** 三层各自独立把关,没有任何一处能自动推导出另外两处(只有 SW `route()` 结尾的 `assertNever` 会在漏加请求分支时编译报错)。

**症状** content 层漏 case → SW 的成功响应被守卫静默替换成 `ERROR`。**缓存写对了但计数全错**,一直到真机验收才暴露。

**测试** `chrome-plugin/src/shared/protocol.test.ts`、`chrome-plugin/src/content/session-controller.test.ts` 的 `ContentScriptRouter` 组。

### I-2 流式推送另有一套守卫

**规则** `CORE_STREAM` / `DETAIL_STREAM` 走 `syntax-learning:<documentId>` 端口 `postMessage`,content 侧用 `isCoreStreamPush` / `isDetailStreamPush` 单独把关——`isRuntimeResponse` 的 switch 对它们不适用。但"类型 / SW 侧构造 / content 侧守卫"三处同步的要求照旧。

**测试** `chrome-plugin/src/background/service-worker.test.ts` 的 `provisional core stream push` 组。

### I-3 content script 读不到 `chrome.storage`

**规则** SW 启动时设了 `TRUSTED_CONTEXTS`。任何 content 侧要用的设置,**必须由 SW 在 `START_SESSION` 页面命令上快照下发**。

**症状** 直接读会拿到 undefined 或抛错;更糟的是本地开发时看似能用,打包后失效。

**测试** `chrome-plugin/tests/e2e/extension.spec.ts` 的 "content scripts cannot read the extension's trusted storage"。

### I-4 SW 的会话状态必须持久化到 `storage.session`

**规则** `activeTabs`(tabId → documentId + status)每次变更都 `persistActiveTabs()`;`route()` 里判"是否过期文档"之前必须 `await hydrated`。

**为什么** MV3 的 SW 空闲约 30 秒即被终止,内存状态随之清空。

**症状** 下一次操作生成全新 `documentId`,而页面上已渲染的卡片还攥着旧的——旧 controller 发出的详解 / 纠正请求被判成过期文档拒成 `REQUEST_CANCELLED`,表现为**"点成分报错、点重新解析毫无反应"**。

**测试** `chrome-plugin/src/background/service-worker.test.ts` 的 `documentId 熬过 service worker 重启` 组。

### I-4.1 「忘掉一个标签页」必须同步做完,还要挡住回填

**规则** `cancelTab` 一律**同步**清账(取消调度 → 删 `activeTabs` → 落盘 → 需要时通知页面);回填尚未落地时另外立一块墓碑(`forgottenTabs`),让回填**跳过**这个 tabId——而不是把清理挪到 `await hydrated` 之后。SPA 那一路的墓碑还带「要通知页面」,回填读到时用**存下来的 documentId** 补发 `STOP_SESSION`。

**为什么** 两个方向各有一个坑,只能同时躲开:① 唤醒 SW 的往往正是这次导航 / 关闭本身,那一刻 `activeTabs` 还空着,清理无从下手,紧接着回填又把陈旧记录塞回内存——这个标签页于是**再也忘不掉**;② 反过来,若把清理推到回填之后,紧随导航而来的状态中继会先看到旧 `documentId` 而被判过期文档拒掉,页面的新会话**再也登记不上**(SPA 导航正是这个次序)。

**症状** ① 旧 `documentId` 一直顶着:点成分报错、弹窗回落成「开始学习」;② 新页面整篇解析不出卡片,SW 日志里全是 `REQUEST_CANCELLED`。

**测试** `chrome-plugin/src/background/service-worker.test.ts` 的 `回填落地前就被忘掉的标签页` 组(方向 ①)与 `cancels only the recorded document on tab close and navigation`(方向 ②)。

### I-4.2 「已完成」= 至少落地一句 + 当前无在飞

**规则** `isSessionComplete(status)` 要求 `ready + failed + skipped > 0` 且 `queued === 0` 且 `inFlight === 0`。`SessionStatus.inFlight` 必须与块级在飞判据共用同一张相位表 `IN_FLIGHT_PHASES`(`cache-check` / `requesting` / `validating`)。

**为什么** 口径**不是**「所有 discovered 都出了结果」:屏外句子要滚到可见才入队,按全覆盖要求长页面永远停在「解析中…」。但「没有在飞」单独也不够——扫描登记完、视口回调还没回来时,`queued` 与 `inFlight` 都是 0。而 `transition()` 每换一次相位就上报状态,`cache-check` 漏出相位表就会送出一条假空闲状态。

**症状** 进度胶囊在 t=0 闪一下「✓ 解析完成」再退回「解析中」;弹窗主按钮同时闪成「恢复网页原文」。

**测试** `chrome-plugin/src/shared/protocol.test.ts` 的 `isSessionComplete 与屏外未触发的句子`、`chrome-plugin/src/content/progress-pill.test.ts` 的「句子刚发现、还没派发时不许说完成」。

### I-5 SPA 换页必须通知页面

**规则** `tabs.onUpdated` 里 `changeInfo.url !== undefined` 时调 `cancelTab(tabId, notifyPage = true)`。

**为什么** SPA 走 `history.pushState`:文档不重载、没有 loading 阶段,content script 里的 controller 还活着。

**症状** 只清 SW 侧状态的话,页面里的 `MutationObserver` 会自顾自去解析新页面内容。

**测试** `chrome-plugin/src/background/service-worker.test.ts` 的 `SPA 导航结束会话` 组。

## 模型输出与流式

### I-5.1 IntelliJ Web 源码与注入 bundle 必须同步

**规则** 修改 `intellij-plugin/src/main/resources/web/*.ts` 后必须运行 `npm run bundle-web`，并提交更新后的 `bundle.js`；真机只执行 bundle，不执行 TS 源。

**为什么** Kotlin 桥增加字段而 bundle 仍是旧严格白名单时，模型请求与 Kotlin 校验都成功，但 JCEF 会静默丢弃全部 `CORE_STREAM` / `CORE_RESULT`。

**症状** 日志显示 `dispatch: outcome ready=N`，页面却一张翻译卡都没有，也没有模型错误。

**守护测试** `bootstrap-lifecycle.test.ts` 的 bundle 协议标记断言。

### I-6 分片是未校验的模型输出

**规则** 流式分片**仅用于渲染**:不写缓存、不改句子相位(保持 `requesting`,不计入 `ready`)。双端只放行角色在枚举内、区间在 token 界内、不是纯标点、且与已发成分有序不重叠的成分。纯标点必须读取源 Token 的 `punctuation` 标记判定，不能相信模型给它的角色。

**为什么** `validateCoreBatch` 的整句覆盖率只能等完整响应到齐才判得了。

**症状** 若让分片改相位,会话会被 `isSessionComplete` 误判为已完成,主按钮提前变成"恢复网页原文"。

**测试** `chrome-plugin/src/background/analysis-service.test.ts` 的 `provisional components while a core request streams`、`chrome-plugin/src/content/session-controller.test.ts` 的 `SessionController provisional streaming`。

### I-7 分片也必须脱敏

**规则** `CORE_STREAM` / `DETAIL_STREAM` 的每一片都要过与完整结果同款的 `redactProfileSecrets`。

**为什么** 模型响应里若混入凭据,"只是预览"一样会漏出去。

### I-8 流式用静默超时,读循环自己盯 abort

**规则** 每收到一片就重置 `profile.timeoutMs`,总时长不设限;读循环用 `Promise.race([reader.read(), aborted])`,不依赖 fetch 把中止传播进 body 流。

**症状** 用总时长超时 → 长响应必然被误判超时;不自己盯信号 → 卡死的流永远掐不断。

**测试** `chrome-plugin/src/background/openai-compatible-adapter.test.ts` 的 `streaming core completions` 组。

### I-9 默认关模型思考,被拒再降级

**规则** 请求**默认**带 `reasoning_effort: "none"`;端点拒绝(OpenAI 官方只收 low/medium/high)就记 `reasoningControl = "unsupported"` 并去掉该字段重发一次。**缓冲与流式两条路径都要接线。**

**为什么** 思考模型会为一句话生成上万 token 推理:Qwen3 实测 246 秒、DeepSeek `v4-flash` 实测 153 秒 / 14789 token,远超 `timeoutMs` 的 120 秒上限。

**症状** **整页无译文,而不是变慢**——每句都超时。

**注意** 曾经的约定是"绝不能默认下发,靠用户在选项页勾选",**已废弃**:DeepSeek 现存的两个模型全是思考模型,靠用户自己发现并勾选并不可靠,而降级路径已让默认下发变得安全。`disableReasoning` 字段仅为兼容旧 profile 保留,不再影响请求。Ollama 只认这个参数,`think: false` 与 `chat_template_kwargs.enable_thinking` 都被兼容层忽略。

**测试** `chrome-plugin/src/background/openai-compatible-adapter.test.ts` 的 `默认关闭模型思考` 组。

### I-10 能力位只持久化否定态,且三个写入器都要接线

**规则** `jsonSchemaSupport` / `streamSupport` / `reasoningControl` 探到"不支持"才写回;`undefined` 表示值得一试。`createProfileCapabilityWriters()` 返回的三个写入器**必须全部装配到适配器上**。

**症状** 漏掉任一个 → 每次请求都重复交同一笔学费(被拒的 `response_format` 或 `stream` 各要白费一趟 4xx)。

**测试** `chrome-plugin/src/background/service-worker.test.ts` 的 `profile capability writers` 组。

### I-10.1 双端分句必须从同一批自定义候选边界出发

**规则** TS 与 Kotlin 都按「句末标点串 + 可选收尾引号/括号 + 后随空白」产生候选边界。强非终结缩写（称谓等）始终向后合并；可收句缩写 `U.S.` / `Ph.D.` / `Inc.` / `Ltd.` / `Co.` / `Corp.` / `etc.` 只在下一片段以小写词或数字开头时合并，遇大写新句保留边界。token regex 内部空白统一使用显式 JS Unicode whitespace class（含 NBSP、U+2000–U+200A），不得用平台 `\s+`。initial、编号和无实词片段仍按双端同构规则处理；尾部剥离也只能用该显式类，不能用 JVM `trimEnd()` 的更大集合。共享向量固定 `Acme Inc.\u00a0It opened.` 为两句、`Acme Inc.\u001cIt opened.` 为一句；`rebuildTokens` 只对 segmentBlock 已 trim 的生产句文本无损。不得分别从平台边界后处理。

**为什么** 两个平台的原始边界本来就不一致；例如编号列表文本会分别切成不同段数。后处理只能修当前已知样例，无法把两套上游边界变成同一个算法。规范化句文本、Token ID 与跨端缓存键会随之漂移。

**症状** 同一段文本在 Chrome 与 IntelliJ 产生不同句数/句文本，交换缓存不命中，甚至相同模型结果落到不同 Token 区间。

**守护测试** 双端 Segmenter 测试共同消费 `shared-fixtures/segmenter-vectors.json`。

## 提示词与 token 预算

### I-11 句子走 `serializeSentences`,其余 JSON 走 `serialize`

**规则** prompt 里的句子一律用 `serializeSentences` / `serializeSentence`(只发 `{id, text, punctuation?}`);其余内嵌 JSON(核心结果、focus、校验错误、待修复 JSON)一律用 `prompts.ts` 的 `serialize`——它不缩进。**别再自己 `JSON.stringify(x, null, 2)`。**

**为什么** 模型只按 Token ID 定位。美化完整 Token 记录曾把 prompt 撑到原文的 **35 倍**;缩进的内嵌 JSON 让整句详解 prompt 多付 **9%** 的 prefill。

**测试** `prompts.test.ts` 与 `analysis-service.test.ts` 各有一组 `/\n {2}"/` 断言钉住这点。

### I-11.1 提示词的角色定义与黄金集口径必须一致

**规则** 一个 role 的判定标准只能有一处定义。提示词规则、黄金集 `conventions`、黄金标注三处必须说同一件事;改任一处先对齐另两处。

**为什么** `PREPOSITIONAL_PHRASE_RULE` 曾把 `ATTRIBUTE` 限死成「名词短语内部的修饰语」并只给前置修饰的例子(`"fully formed" inside "fully formed designs"`),而黄金集 conventions 明写「既可前置也可后置」;`PREDICATE_SCOPE_RULE` 曾举例 `"is independently deployable" is one PREDICATE`,而同一份规则清单里的 `PEER_COMPONENT_RULE` 禁止 `PREDICATE` 吸收可分离的 `PREDICATIVE`。两处互相矛盾时模型只能猜,同一句在两次调用之间会跳。

**症状** `the development of applications` 里 `of applications` 被标成 `ADVERBIAL`(应为 `ATTRIBUTE`),译文退化成单字「的」;系表结构一半句子合成一个 `PREDICATE`、一半拆成 `PREDICATE` + `PREDICATIVE`。两者都**完全通过**当时的全部硬门,直接写进缓存长期显示在页面上。

**守护测试** `prompts.test.ts` 的 "closes the four gaps behind the observed misanalyses" 钉住四条新措辞;`core-gold-annotations.test.ts` 的 "keeps every of-phrase out of the noun-phrase component it modifies" 钉住黄金集这一侧的 of 口径。

### I-11.2 非分句片段不得被强套进分句角色

**规则** 技术文档里大量输入根本不成句(标题、列表项、名词/形容词/非限定动词短语)。completeness-first:有成句结构(显式限定谓语,或省略主语的祈使句)才用既有分句角色;不成句的输入**恰有一个** `FRAGMENT_HEAD`,可分离的后置介词/分词/不定式短语标 `ATTRIBUTE`,**绝不虚构 `SUBJECT` / `PREDICATE` / `OBJECT` 等分句角色**去拼一个主谓宾。唯一的多 head 例外是**并列项**:并列名词片段被同位语 / 破折号插入语 / 定语从句隔开时,两个并列项无法并进同一成分,各项各一个 `FRAGMENT_HEAD`、连词单列 `CONJUNCTION`;未被隔断的并列短语仍是一个成分。core 19 起该例外只覆盖 **FANBOYS 连词**连接的并列——逗号 / 分号 / `vs` 连接的并列不逐项各标(短并列整体一个 head、长并列首项 head + 后续项 `APPOSITIVE`),详见 I-11.3。三处必须说同一件事:提示词 `COMPLETENESS_FIRST_RULE`(内嵌正例 `Portable API support across AI providers…` 与祈使反例 `Install the CLI` = `PREDICATE("Install")` + `OBJECT("the CLI")`)、黄金集 `conventions` 与 `fragment-*` 标注、双端 validator 的两条硬门(至多一个 `FRAGMENT_HEAD`,唯并列项例外——每个额外 head 的紧邻前一个语义成分必须是 `CONJUNCTION`;存在时不得混 `FRAGMENT_FORBIDDEN_ROLES` 显式列举的分句级角色——唯一例外是完整 `ATTRIBUTIVE_CLAUSE` 可以紧跟片段主体,fragment-relative 放行只移出这一类,其余从句门照旧)加上整句单成分门对该角色的唯一豁免。`CORE_PROMPT_VERSION` 11 落地,core 缓存整体作废;`FRAGMENT_HEAD` 的 `translation` 与其它成分一样只译自身覆盖的局部短语,没有句级 translation。validator **刻意不用词表判「缺限定谓语」**——词形兼类(祈使句、动名词短语)会大面积误拒,「模型该用而没用 `FRAGMENT_HEAD`」由提示词、黄金集与真模型评测约束。

**为什么** 文档页里片段输入与成句输入同样高频;把 `Portable API support…` 强拆成主谓宾会得到完全虚构的语法讲解,而单靠「缺主语不判」的既有硬门一个都拦不住——这正是「一个 role 的判定标准只能有一处定义」在成句判定上的延伸。祈使句反例同样关键:祈使句没有主语但有限定谓语,是分句不是片段。

**症状** 标题/列表项被拆成虚构的 `SUBJECT` + `PREDICATE`,卡片显示不存在的语法关系;或反过来祈使句被整体标成一个 `FRAGMENT_HEAD`,丢了谓语/宾语的讲解;混标输出(`FRAGMENT_HEAD` + `PREDICATE` 同现)则两种错误叠在一屏。 2026-10-11 真机报告「这段话翻译不了」 (`A DESIGN.md - … - and a FRAME.md, which is …`) 属于**反向**症状:并列片段的正确划分(两个 head + 隔开它们的同位语)被旧硬门判非法,模型诚实输出与两轮 repair 都返回同一份 JSON,整段因此拿不到译文;把破折号换成逗号的同结构对照实验里,repair 反而把第二个并列项**错标成 `APPOSITIVE`** 换通过——门禁过严与过松在这里是同一个洞的两面。

**守护测试** `analysis-validator.test.ts` / `AnalysisValidatorTest.kt` 的片段组(accepts a non-clausal fragment with one FRAGMENT_HEAD and modifiers、accepts one FRAGMENT_HEAD covering a whole multi-word fragment、rejects more than one FRAGMENT_HEAD、accepts coordinated conjunct heads joined by a CONJUNCTION component、rejects a second FRAGMENT_HEAD that swallows its coordinating conjunction、rejects FRAGMENT_HEAD mixed with clause level roles、accepts a short fragment covered by one component);`prompts.test.ts` / `PromptsTest.kt` 的 "classifies complete clauses before fragments without adding sentence translations"(含正反例与 `FRAGMENT_HEAD` 在 `Clause-structure-first rule` 之前的顺序);`core-gold-annotations.test.ts` 的 "defines fragments as one FRAGMENT_HEAD without fake clause roles and preserves imperatives" 与 `fragment-coordinated-heads`(并列片段:两个 `FRAGMENT_HEAD` + `CONJUNCTION` + `APPOSITIVE` + `ATTRIBUTIVE_CLAUSE`)、`fragment-portable-api` 等 5 句的钉死标注(其中 6..14 的 `ATTRIBUTE` 因原始验收范围**覆盖终止标点**,是全黄金集「标点不覆盖」约定的唯一例外);`core-evaluation.test.mjs` 的 "scores FRAGMENT_HEAD as a normal labeled span"。

### I-11.3 修复轮指令不得封死 validator 的合法出路

**规则** 修复轮指令教模型的「修正路线」必须是 validator 眼里**真实存在**的合法形态。改任何 repair 指令前,先对照 validator 对应错误的完整判定:指令推荐的路要与错误文案给出的全部出路一致,而不是只服务其中一种输入形态。

**为什么** core 18 的修复轮指令「多 head 错误 → 每个并列项一个 FRAGMENT_HEAD、连词单列 CONJUNCTION,**不得**把并列项改标 APPOSITIVE/ATTRIBUTE」只对 FANBOYS 并列成立。validator 错误文案明说出路是「merge into the fragment head **or** retag it as ATTRIBUTE or APPOSITIVE」;逗号/分号/`vs` 连接的并列里**没有**可单列的连词,旧指令把两条合法出路同时封死,模型无路可走——只能保持多 head(被「至多一个」门拒)或把 `,`/`；`/`vs` 虚构成 CONJUNCTION(被 FANBOYS 词表门拒)。两轮修复必然失败,core 19 把指令改为按「并列项靠什么连接」分流。**v20 教训:分流维度本身也要对**——按整表分流在混合列表(`A; B; and C`)里仍会死锁,模型看到末项前的 and 就套 FANBOYS 分支,分号隔开的中间项永远非法(2026-11-03 该句 6/6 试验全败、三轮输出逐字相同);core 20 把首轮与修复轮都改成**逐项判定**(每个额外 head 只看紧邻前一个语义成分是不是 FANBOYS 连词),与 validator 硬门逐字同口径。**v21 教训:出路指引可以整条缺席,不封死同样死锁**——「FRAGMENT_HEAD 与分句级角色混用」错误此前没有任何针对性修复指令,词条式「名词短语 - 定式谓语」输入(`Tool Calling - Permits the model to request the execution of client-side tools and functions, thereby accessing …`,2026-11-24 真机)里模型把词条标 FRAGMENT_HEAD、谓语照常分句级,唯一合法出路是「整句其实是完整分句,词条就是谓语所缺的主语」——错误文案只禁混用、不提这条路;core 21 首轮教该口径,修复轮指令补齐「先重判是否成句」的两条出路(成句 → 去掉 head 按分句重析;确非分句 → 保留唯一 head 并降级混入角色,整条定语从句除外)。

**症状** HyperFrames vs Remotion 对比页 7/49 句(页标题 `HyperFrames vs Remotion`、h2 `Same request, two agents`、引导长句、表格数量单元等)在页面上全部显示笼统的 `INVALID_MODEL_OUTPUT：模型未返回此句的解析结果`;真模型复现的逐轮原始输出显示模型在「多 head ↔ 虚构连词」之间反复横跳,三轮返回同一形态。该症状同时暴露了 failures 不随 CORE_RESULT 下发的问题(协议侧已一并修复)。

**守护测试** `prompts.test.ts` / `PromptsTest.kt` 的 "teaches non-FANBOYS coordination as one merged head and forbids punctuation conjunctions"(core 与 repair 双侧钉住新口径)与改写后的 "teaches coordinated fragment heads…"(FANBOYS 分支保留);`core-gold-annotations.test.ts` 的 `fragment-vs-heading` / `fragment-comma-conjuncts` / `fragment-comma-quantity` 三句真机失败句钉死标注,v21 补 `page-dash-term-subject` 真机失败句与 `prompts.test.ts` / `PromptsTest.kt` 的 "teaches a dash-separated term supplying the missing subject as SUBJECT, not FRAGMENT_HEAD";`service-worker.test.ts` 的 "非鉴权失败的 outcome.failures 逐句随 CORE_RESULT 下发且消息脱敏"。

### I-12 别改 prompt 首行措辞

**规则** 假模型服务器按 prompt 首行前缀识别请求类型(`chrome-plugin/tests/support/fake-openai-server.ts` 的 `detectKind`)。

**症状** 改了首行 → 该类请求落进 `unknown` 分支 → 一片 E2E 失败,而错误信息完全指不到这里。

### I-13 假服务器里任何模型内容都要过 `writeContent`

**规则** core / detail / sentence-details / compound / probe,一个分支都不能漏。

**症状** 直接 `response.end(completion(...))` 会让流式请求收到 JSON 体,客户端判定不支持流式后回落重发,**依赖 fetch 计数的用例随之错乱**。这条踩过两次。

### I-13.1 脚本化响应的队列长度要覆盖重试轮

**规则** `FakeOpenAiServer.script(model, outcomes)` 是 FIFO 队列,**耗尽即回落默认合法响应**。一条失败路径在生产里要走几轮(首轮 + 修复轮),脚本就得为每一轮各排一个非法响应。

**症状** 「非法输出不再直接判死,整批无效交修复轮」这一版改完,只排了一个 `invalid-json` 的用例就红了:首轮非法交给修复轮,修复轮拿到队列耗尽后的默认合法响应,页面**渲染成功**,`.sentence-failure` 永不出现(20s 超时)。反过来同类改动也能造成**假绿**——本该失败的路径靠默认响应通过。附带线索:两个这样的超时用例能把整轮 E2E 从 45 秒拖到 17.9 分钟,**「E2E 跑得异常久」本身就是有用例在等超时的信号**。

**守护测试** `extension.spec.ts` 的 "an invalid response envelope fails the block visibly instead of hanging" 排两个 `invalid-json`,并断言 `core` 1 次 + `core-repair` 1 次——判死之前必须真的多要过一次。

## 调度与并发

### I-14 优先级与插队边界

**规则** `user-retry(0) > detail-click(1) > visible-core(2) > prefetch-core(3) > prefetch-detail(4)`。同优先级内 `jumpQueue` 先出队,**专供修复 pass,不得跨优先级抬高**。

**症状** 跨优先级抬高 → prefetch 的修复会插到读者正在看的段落前面。

**测试** `chrome-plugin/src/background/request-scheduler.test.ts`、`chrome-plugin/src/background/analysis-service.test.ts` 的 `repair requests jump their own priority queue`。

### I-15 1 请求 = 1 槽位

**规则** `RunTask` 接单个 `ScheduledRequest`,没有批处理、没有 `batchKey`。

**为什么** 早先的设计把整批交给 runner,让它在一个槽位里 `Promise.all` 扇出:配置的 `concurrency` 与真实在飞请求数就脱钩了,兄弟请求要等最慢那个才能结算,单个可重试失败会重发整组。

**推论** `backgroundConcurrency`(默认 `concurrency - 1`)是必需的——**在跑的请求不会被抢占**,光有优先级挡不住两个整句预载占满全部槽位。

### I-16 `MAX_SENTENCES_PER_REQUEST` 三处共用

**规则** content 攒批、`analyzeCore` 切块、调度器上限,三处必须是同一个常量(`shared/protocol.ts` 的 `6`)。

**症状** 超出上限的请求被调度器直接拒成 `SENTENCE_TOO_LONG`,整段拿不到译文。

### I-17 `offscreen` 只由视口判定,显式解析不置位

**规则** content 依视口判定并置位 `ANALYZE_CORE.offscreen`,SW 据此降为 `prefetch-core`。**用户显式发起的解析(选中 / 悬停 / 右键 / 重新解析)一律不置位**——选区锚点这类元素可能压根不在视口里。

**测试** `chrome-plugin/src/content/session-controller.test.ts` 的 `SessionController offscreen marking`。

### I-17.1 一句同时只在飞一趟

**规则** 块是下发单位,每句只属于一个块,所以哨兵挂在块上:`BlockRecord.inFlight` 记着那一趟下发的 Promise,`analyzeBlocks` 只下发 `inFlight === undefined` 的块,其余改挂等待链(`redispatchAfterInFlight`,一个块只挂一根),落地后重走 `queueVisibleBlock` 让终态闸门决定还要不要补发。同一批里重复出现的块只算一份(`queueBlock` 去重),重连计划(`reconnectAndResume`)也不许重入。

**为什么** 同一批句子再发一条请求有两笔代价:白付一次上游调用,且换代会把先到的那条响应整条作废——用户反倒从头再等一轮。实测一句失败要付三次调用(首轮 + 视口重复回调 + 一次 SW 回收带来的重连补发)。

**症状** 上游账单是预期的两三倍;页面上「解析中」竖条久久不散,失败句要等最后一趟才出「重新解析」。

**测试** `chrome-plugin/src/content/session-controller.test.ts` 的 `resubmits after reconnect only once the in-flight round has landed` 与 `spends exactly one upstream round on a sentence a dead worker keeps failing`。

## 缓存

### I-17.2 本地可判的语法粒度规则必须进入双端 validator

**规则** 不能只在 prompt 里要求模型遵守；TS/Kotlin `validateCoreBatch` 必须同步执行十六条可判硬门（完整清单与逐条理由见 [protocol.md](./protocol.md) 覆盖率规则第 6–20 条；`CORE_PROMPT_VERSION` 11 起含 `FRAGMENT_HEAD` 的两条边界门）。`SUBJECT_CLAUSE_INTRODUCERS = 15` 的闭集钉住主语从句首词；bare-preposition 仅对 role 不是 `CONJUNCTION`、去标点后恰好一个 lexical word 且命中**保守的高把握“必须带宾语”白名单**时生效；`after/before/down/off/over/since/until/throughout/around/inside/outside` 等常见副词/表语/连词兼类词不收。grammar 是否执行只看结构可信度（全部 component 都有可用 range/role/translation、区间句内、有序不重叠、非纯标点），不得被 unknown field、translation too long、sentenceId 等非结构错误阻断；两类错误必须可同次报告。错误英文文案逐字一致。

**为什么** prompt 只是生成建议，未被 validator 拒绝的违规结果会直接进入跨 profile 共用缓存。错误文案又会被 repair prompt 原样引用，因此它同时是可执行修复指令。

**症状** 模型偶发把动词链/介词短语切碎、把 `the development of applications` 整块吞为宾语，或把简单句套成单个并列分句，首轮仍被当作成功缓存；双端若文案不同，同一错误会收到不同 repair 指令。

**守护测试** 双端 `AnalysisValidatorTest` / `analysis-validator.test.ts` 的各类语法粒度用例，正反两侧都要有（每条硬门既有 reject 用例，也有证明它不误拒的 accept 用例：祈使句无主语、以情态动词开头的动词组、`announced that`、有 `CONJUNCTION` 的从属连词起首并列分句、三实词以内的片段、恰一个 `FRAGMENT_HEAD` 的非分句片段）。单成分片段语义角色 `{FRAGMENT_HEAD, INDEPENDENT_ELEMENT, APPOSITIVE}` 的启发式上限由 `MAX_WHOLE_SENTENCE_FRAGMENT_LEXICAL_TOKENS = 10` 固定；超过 10 必须拆主体与修饰语，挑战集审阅记录保留在对应 SDD workspace。`shared-fixtures/validator-messages.json` 再由 `validator-messages.test.ts` / `ValidatorMessagesTest.kt` 共同只读消费，逐 case 比较完整有序 errors，并要求 `coveredMessageSubstrings` 与实际错误并集双向闭合；fixture case 显式带 `accepted`，既能钉拒绝文案也能钉预过滤后通过；纯标点现已双端对齐，当前只排除单助动词相邻谓语与负数/`0.0` 输入。`core-gold-annotations.test.ts` 的 `passes the production core validator sentence by sentence` 再把整份黄金集压上——新硬门把正确答案判非法比漏判更糟。

### I-17.3 Core repair 至多两轮，且失败卡必须自带原句 Token

**规则** TS/Kotlin core 编排都允许首轮后至多两轮 repair；每一轮只携带当时仍失败的句子、该轮最新的非法 JSON 子集和对应 validation errors，已经修好的兄弟句不得回流。repair prompt 对“谓语吞入限定词开头的名词短语”必须明确要求在限定词前切开，并在返回前逐条自检 validation errors。IntelliJ 的每一个 `CORE_ERROR` 构造都必须带 `tokensJson`；Kotlin/JS bridge 都以严格键白名单和必填字符串校验它，`renderCoreError` 必须登记句序并保存 Token。

**为什么** DeepSeek `deepseek-v4-flash` 对真实长指令句首轮会把 `classify the request` / `say the classification out loud` 的宾语吞进 `PREDICATE`，第一轮 repair 又会偶发原样返回；只给一次修复会把可恢复输出判死。失败路径还可能一片流式成分都没产生，此时渲染器若只依赖 stream/result 留下的 Token，就没有任何来源可恢复原句。

**症状** 同一句在模型偶发不执行第一轮 repair 时直接显示 `INVALID_MODEL_OUTPUT`；IDEA 失败卡只剩错误提示和重试按钮，原句整句消失，或错误句未登记进块内顺序而根本不出现。

**守护测试** Chrome `analysis-service.test.ts`（第二轮只重试剩余失败句、两轮后失败）、`prompts.test.ts`（限定词切分与逐条自检）、E2E `extension.spec.ts`（首轮 + 两轮 repair 的探针计数）；IntelliJ `AnalysisServiceTest` / `PromptsTest`、`BridgeProtocolTest` / web `bridge.test.ts`（`CORE_ERROR.tokensJson` 必填且严格校验）、`PreviewSessionTest`（所有错误构造携带 Token）与 web `render.test.ts`（无流式分片仍重建原句并保留句序）。

### I-18 详解缓存键两侧必须同构

**规则** 详解缓存键 = 规范化句文本 + schema 版本 + `DETAIL_PROMPT_VERSION` + focus 区间(**与 profile / 模型无关**)。预载路径与点击路径共用同一键;core 键同构,只是换成 `CORE_PROMPT_VERSION` 且 focus 为 `null`——两条提示词各自演进,改 core 规则不作废已有详解。

**症状** 改任一侧的键构造而不同步 → 预载全部白跑,点击时仍要发请求,而计数看上去一切正常。改了提示词却不升版本 → 屏幕上新旧粒度的成分混在一起,无从判断哪一句是哪版规则的产物。

**做法** 改完必须**用对方路径读回验证**。

**测试** `chrome-plugin/tests/e2e/extension.spec.ts` 的 "enabling detail prefetch caches every component and a click needs no model call"。

### I-18.1 Tokenization 改动必须同时提升 core 与 detail 提示词版本

**规则** 任何会改变 Token 数量或 ID 的分词改动，都必须同时提升 `CORE_PROMPT_VERSION` 与 `DETAIL_PROMPT_VERSION`；当前值分别为 `21` 与 `10`（版本 13/7 面向页面级英文覆盖重写双端 prompt 并给 detail 修复轮补输出模板与完整中文角色词表；core 18 只改片段并列口径、core 19 在其上补非 FANBOYS 并列(逗号/分号/vs)的合并口径并修复修复轮指令矛盾,core 20 把判定改为逐项(混合列表的分号项一律 `APPOSITIVE`),core 21 补词条式「名词短语 - 定式谓语」的完整分句口径与「混用」错误的修复轮出路,均不动 tokenization，所以 detail 仍为 `10`；`CORE_PROMPT_VERSION` 13 起单句规则段预算由预算测试钉住,系数按版本递进 1.35→1.42→1.48→1.53(基线为版本 12 实测 8207 字符,每次上调须在预算测试注释里给出测量依据)），而输出契约未变，`CORE_SCHEMA_VERSION` 保持 `3`。

**为什么** core span 与 detail focus 都使用 Token ID。两条缓存键虽各自带提示词版本，但 Token 坐标是共同依赖；只升一条会让另一类旧缓存仍以过期坐标命中新文本。

**症状** core 卡片覆盖错词，或点击一个成分却命中旧 focus 的详解。

**守护测试** `shared-fixtures/contracts.json` 的双端契约测试、缓存键向量与 `architecture-docs.test.ts` 的版本一致性断言。

### I-19 缓存值仍要过校验

**规则** 从 IndexedDB 读出来的 core / detail 都要再过一次 `validateCoreBatch` / `validateDetail`。

**为什么** 库里可能躺着旧结构(schema 升级、导入的外部文件)。

## 页面渲染

### I-20 段落标记必须用 data 属性 + inset box-shadow

**规则** ① 用 data 属性,**不能用 class**;② 竖条用 `inset box-shadow`,**不能用 `border-left`**;③ 重连彻底失败时单独清标记。

**症状** ① `BlockReplacement` 靠"原文本来有没有 class 属性"决定还原时删不删空 `class`,标记先一步加 class 会让它误判,在页面上留下 `<p class="">`(而此时标记已迁到卡片上,清理不到原文)——曾一次弄红三条 E2E;② `border-left` 参与布局计算会让文字位移,推翻折行布局 E2E;③ `reconnectAndResume` 用尽重试后直接返回,相位停在 `requesting`,竖条会常亮。

**测试** `chrome-plugin/src/content/block-activity-marker.test.ts`、`chrome-plugin/src/content/session-controller.test.ts` 的 `段落解析中标记`、`chrome-plugin/tests/e2e/layout.spec.ts`。

### I-21 显式手势不套用自动扫描的取舍

**规则** `scanDocument` 是页面语义清单(`page-inventory`)的 automatic 投影:先在得分最高的正文容器内枚举语义单元,再按**分类型门槛**判自动资格——统一 20 字符门已取消,仅 loose div/section/span 与非语义类保留最短 20 字符,标题/dt/th/caption 只要有可读英文实词,其余语义标签靠 principal root + 英文占比把关;`nearestSafeBlock` 只服务用户指到的那一处,**不走正文容器与最短长度这两道统计门**(英文占比仍适用,非英文内容照旧拒绝)。

**症状** 套用后表现为"鼠标明明停在段落上,快捷键却报『未找到可解析的段落』"——多 `<article>` 页面、SPA 换内容后缓存失效、短段落全中招。

**两条路径共同的规则**:按渲染盒子而非标签名认块(Mintlify 一类文档站整篇正文都是 `<span data-as="p">`,只按标签名会把这类站点整页判成"未找到");且只认叶子块(否则往上找会撞到包着整篇正文的外层容器)。

**注意** happy-dom 里内联元素的 computed display 是**空串**而非 `"inline"`,判据要把空串算作非块。

**测试** `chrome-plugin/src/content/document-scanner.test.ts` 的 `nearestSafeBlock on an explicit gesture`、`scanDocument 对 CSS 排版的正文`、`自动扫描放宽后仍有的克制`。

### I-21.1 一个元素只许有一条块记录

**规则** `scanDocument` 与 `nearestSafeBlock` 都经 `getBlockId(element)`(模块级 `WeakMap`)认块 id,所以同一个元素永远拿同一个 id。显式手势要先查 `this.blocks.get(candidate.id)`:已登记就**复用那一条**,只有元素完全没登记过时才 `registerCandidates`。跨段选区、或落在没有安全块的位置,才另造一个临时锚点元素(它是新元素,不与页面块抢宿主)。复用时**不为这次选区改写记录里的句子**——按它自己的整段文本重来。

**为什么** 同一个宿主被两条记录各渲染一张卡,两张卡还各自把它 `display:none`,谁 `restore()` 都还不回原样;改写在飞记录的句子则会让响应与卡片对不上(与快捷键连按同一个坑)。

**症状** 选中一段已翻好的文字再「解析选中文本」→ 页面上同一段出现两张卡片,停止后原文不回来。

**测试** `chrome-plugin/src/content/session-controller.test.ts` 的「选区落在已登记的段落上时复用那条记录，不再多渲染一张卡」「扫描跳过的短段落:选区把它登记成正式块，第二次选区不会再造一条」。

### I-21.2 悬停定位查的是 `:is(:hover)`,不是裸 `:hover`

**规则** 两端(`chrome-plugin/src/content/hover-target.ts`、`intellij-plugin/.../web/preview.ts`)的悬停链一律查 `:is(:hover)` 取链尾;链为空时才退到 `document.elementFromPoint(x, y)`,坐标由**内容脚本装载时**就挂上的 capture + passive 的 `pointermove` / `mousemove` 记着。

**为什么** 页面没有 doctype 时(`document.compatMode === "BackCompat"`)Chrome 套用 [hover/active 怪癖](https://quirks.spec.whatwg.org/#the-active-and-hover-quirk):裸 `:hover` 只让链接匹配,`querySelectorAll(":hover")` **整页恒为空集**,快捷键在这类页面上全线失灵。怪癖只在「复合选择器里除伪类之外别无他物」时生效,`:is()` 让它落进子选择器语境、不再适用(实测同一 quirks 页面同一位置:`:hover` → 空集,`:is(:hover)` → `html > body > main > p#safe`);标准模式下两者恒等,所以不必先探文档模式。IntelliJ 预览页同一判据:那份 HTML 由 IDEA 生成,doctype 有无不由插件说了算。

坐标兜底**不足以**替代 `:is()`:快捷键常常是冷启动,内容脚本正是被这一按注入的(`service-worker.ts` 先 `inject` 再下发 `PARSE_HOVERED_BLOCK`),此后指针不动就永远等不到第一个 pointer 事件,`point` 恒为 undefined。它守的是另一种情形——引擎压根没建立 hover 状态(如指针已移出窗口)时,最后见到的坐标是唯一线索。装载即挂同理:用户早在按键之前就把鼠标放好了。

**症状** 无 doctype 的页面上按 `Alt+T` 报「未找到可解析的段落」,同一份内容加上 doctype 就正常。

**测试** `chrome-plugin/src/content/hover-target.test.ts`(钉住选择器字面量与两条兜底分支)、`intellij-plugin/.../web/preview.test.ts` 的 `deepestHovered`;真机由 `sweep-d-hotkey` 的「quirks 页面冷启动照样解析」一条钉住(同时断言裸 `:hover` 仍恒空——若哪天不空了,说明 Chrome 改了怪癖,这条不变量该重写)。

### I-21.3 `header` 只在站点横幅位置排除

**规则** `header` 不在 `EXCLUDED_REGION_SELECTOR` 里。它由 `excludedRegionAncestor()` 条件排除:祖先链上的每个 header 逐个判定——**不被** `article, main, section, [role=main]` 包住的才算站点横幅(如 arXiv 站点工具条);正文容器内的 header 是页面自己的标题区,照常进清单。安全块、principal root 评分、fallback 评分、排除分类四处统一走这一个 helper,不许再有第二处直接 `closest(EXCLUDED_REGION_SELECTOR)` 的判定。

**为什么** Mintlify(aspen 主题)把页面引导段落渲染在 `main > header > div > p` 里,当年为 arXiv 加的无条件 `header` 排除把这类页首段落(连同 h1)整体挡在清单外。

**症状** hyperframes.heygen.com/thirty-days 的首段 "The official 30 Days of HyperFrames lessons…" 自动扫描与悬停手势都报不可解析(`excluded-region`),页面其余段落正常——凡「整页只有页头描述翻不了」先查这条。

**测试** `chrome-plugin/src/content/page-inventory.test.ts` 的「header 条件排除(站点横幅 vs 内容标题区)」四用例(内容标题区进自动清单 / body 直属横幅仍排除 / header 内 nav 与按钮仍按各自理由排除 / 显式手势同口径);arXiv fixture 的 `arxiv-site-header` 是 `<body>` 直属,契约理由(`outside-principal-content`)不因本条变化。

### I-21.4 `contenteditable="false"` 是只读展示区,不触发隐藏/危险排除

**规则** 隐藏判据与危险后代判据、`nearestSafeBlock` 的编辑区守卫都只匹配**可编辑**状态:`[contenteditable='true'],[contenteditable=''],[contenteditable='plaintext-only']`(收敛在 `page-inventory.ts` 的 `EDITABLE_CONTENT_SELECTOR`,三处统一引用,不许再写裸 `[contenteditable]`)。`contenteditable="false"` 是明确的只读展示区,按普通内容参与扫描。

**为什么** X Articles 的正文是 Draft.js 编辑器的只读渲染,根节点(`public-DraftEditor-content`)带着 `contenteditable="false"`;按属性存在匹配时,整篇文章正文连同 Alt+T 手势一起被判成隐藏内容,而同页的推文与评论正常——正是「富文本预览类站点整页翻不了」的成因。

**症状** hyperframes.heygen.com 推文页里 X Articles 文章正文整页识别不出、评论区正常;任何用 `contenteditable="false"` 做只读富文本预览的站点同理。

**测试** `chrome-plugin/src/content/page-inventory.test.ts` 的「contenteditable=false 只读展示区不触发隐藏排除」三用例(只读容器段落进自动清单 / true|""|plaintext-only 照旧排除 / 只读后代不把宿主判成危险后代);`chrome-plugin/src/content/document-scanner.test.ts` 的「nearestSafeBlock 对 contenteditable=false 的只读富文本」两用例(手势可达 / 可编辑照旧拒绝)。

### I-21.5 诊断必须复用生产判定,不得复制判据

**规则** 段落诊断(`block-diagnosis.ts`)的每一项证据都必须调用**生产判定函数本身**——逐门判定走 `page-inventory.ts` 的 `explainElement`,分句/分词走生产 `segmentBlock`/`tokenize`,英文占比、短块阈值、请求可行性批上限一律取生产实现——不得在诊断路径里重写一份判据副本。对 `explainElement` 的守护刻意是**集合包含式**断言(排除单元的失败门集合 ⊇ 产出其 `exclusionReason` 所需的门),而不是「首个失败门唯一决定 reason」:classifyExclusion 的优先级链与 covered-by-child 的吸收方向都依赖整页两遍算法,单元素函数无法逐门复刻优先级。

**为什么** 诊断的价值在于回答「生产管线为什么拒绝了这个块」。判据一旦分叉,报告描述的就是一条不存在的管线——用户照着报告去改页面或配置,生产扫描却按另一套判据行事;模型解释也基于失真证据给出南辕北辙的建议。这类分叉只在「诊断与生产各改一处」时出现,两侧单测可以同时全绿。

**症状** 报告说「english-dominant 门拒绝(占比 0.5)」而生产扫描实际放行(或反之);报告的分句数与卡片句数对不上;阈值调整后报告里的门数值停在旧值。

**守护测试** `chrome-plugin/src/content/page-inventory.test.ts` 的「explainElement 只读诊断出口」组(两份冻结 fixture 的集合包含式一致性 + english-dominant 词级占比数值 + min-auto-text-length 条件门与 classifyExclusion 同款);`chrome-plugin/src/content/block-diagnosis.test.ts`(resolveDiagnosisTarget 三优先级、diagnoseElement 证据字段、URL 净化、requestFeasibility 两档批上限、formatDiagnosisReport 小节)。

### I-21.6 右键菜单注册必须由 SW 启动兜底

**规则** `chrome.contextMenus` 的注册不能只挂在 `runtime.onInstalled` 监听器里——必须在 SW 每次启动时兜底确保一次(守卫去重,同一生命周期内 `onInstalled` 再到为 no-op;扩展升级换新 SW 生命周期自然重建)。`service-worker.ts` 的 `ensureContextMenus()` 同时挂事件与顶层调用。

**为什么** `--load-extension` 首次加载(E2E harness 与开发者装包复测的路径)以及部分真机场景下 `onInstalled` 不触发;事件不来,菜单就永远不建——三个入口(解析选中文本/解析此区域/诊断)全部消失,而单测的 chromeApi mock 层永远会替你触发监听器,测试全绿掩盖了它。2026-10-13 用户真机报告「右键看不到诊断菜单」,真浏览器探针(`contextMenus.update` 探测不存在的 id 会回 lastError)复现三项全缺失。

**症状** 装包后右键菜单里没有扩展的任何入口(或旧版本升级后新入口缺失),但单测里菜单注册断言全绿。

**守护测试** `chrome-plugin/src/background/service-worker.test.ts` 的「SW 启动本身就要注册三个右键菜单,不依赖 onInstalled 事件」(不触发任何事件,断言三项注册且 `onInstalled` 再到不重复);`chrome-plugin/tests/e2e/diagnose.spec.ts` 的「SW 启动即注册三个菜单」(真浏览器 + update 探针,可自动化的唯一真机形态)。

### I-22 合批分桶与定时器顺序

**规则** 待发块按 `${是否屏外}:${是否跳缓存}` 分桶;`enqueueForBatch` 里**先把条目写进 `pendingBatches` 再起定时器**。

**症状** 不分桶 → `bypassCache` 波及同批别的块;顺序反了 → 同步触发的定时器在条目写入前就跑 `flushBatch`,找不到东西直接返回,这一批**永远发不出去**。

**测试** `chrome-plugin/src/content/session-controller.test.ts` 的 `SessionController 跨段落合并请求`。

### I-23 详解面板的行判定需要真实布局

**规则** 用 `rect.height > 0` **显式判断有没有真实布局**,而不是靠数值比较。

**症状** happy-dom 等零尺寸环境里所有矩形都是 0,数值比较会误判成"下面还有成分"而选错插入分支。

**测试** `chrome-plugin/tests/e2e/layout.spec.ts` 的"长句折行时,详解面板出现在被点成分那一行的下方"。

### I-23.1 IntelliJ 渲染器的全局句子映射必须随块重注册一起清空

**规则** `PreviewRenderer.registerBlock()` 换掉 `#blocks` 里的记录时,必须把旧记录名下的 sentenceId 从全局 `#sentences` 里删掉。

**症状** 「停止并恢复原文」→ 再点开始:`initialize` 清空防重扫描注册表后重扫同一批元素,blockId 由元素上的 `data-english-syntax-block` 沿用、sentenceId(`s-{blockId}-{index}`)也照旧复用,于是新旧条目精确相撞。`#ensureSentence` 判「这句已存在」提前返回 → 新 `BlockRecord.sentences` 永远拿不到这一句 → `#repaintBlock` 算出 `hasContent=false` → 走 `#restoreBlock`,**卡片一张都画不出来且无任何报错**。官方 `updateDom` 重渲染不会撞(整个 body 被换掉,blockId 全部重新分配),所以只有停止→再开始这条路径会踩。

**测试** `intellij-plugin/src/main/resources/web/render.test.ts` 的 "renders again after restoreAll when the same block is registered a second time";会话侧对应 `PreviewSessionTest` 的 "stop then start dispatches the same blocks again"。

### I-23.2 显式按段解析的每一种「没下发」都必须回一句话

**规则** 三个显式手势(`PARSE_HOVERED_BLOCK` / `PARSE_SELECTION` / `PARSE_CONTEXT_BLOCK`)的返回值是这条路**唯一**的反馈通道——content script 把这三种消息的 ERROR 一律交给 `pill.notice()`(`isExplicitParseCommand`),因为快捷键根本没有反馈渠道、右键菜单只反馈「已触发」,而 SW 会丢弃页面命令的响应。因此:已出卡(悬停命中 `replacement.currentElement()`)或全到终态 → `该段已解析`;任一句处于 `cache-check`/`requesting`/`validating`,或落在同块 `PARSE_DEBOUNCE_MS`(400ms)窗口内 → `该段正在解析中…` **且不下发**;候选被 `registerCandidates` 静默丢掉 → `这一段没有可解析的句子…`。`queued`/`discovered`/`stale` 一律放行(显式手势的本意就是把排队的那段提前发走)。

**为什么** 快捷键没有右键菜单那样的「已触发」反馈,静默返回等于让用户以为键坏了。而放行在飞的第二按会为同一批句子再发一条 `ANALYZE_CORE`,`++operationVersion` 让第一条的响应整条作废——白付一次模型调用、用户从头多等一轮;落在注册句子的 `await`(SHA-256)窗口里的连按更狠:两遍 `registerCandidates` 后一遍整条换掉前一遍的 `BlockRecord`,卡片留在 DOM 上却没人认领(与 `performScan` 过滤已注册 id 防的是同一件事)。

**症状** 第二次按快捷键报「未找到可解析的段落」(卡片宿主在浅 DOM 里没有文本,`nearestSafeBlock` 只会返回 `null`),或什么反馈都没有;连按则同一段被解析两遍。

**守护测试** `chrome-plugin/src/content/session-controller.test.ts` 的 `同一段落重复触发快捷键幂等`、`同一段在飞时再按快捷键`、`连按两次落在注册句子的 await 窗口里`、`去抖只挡住窗口内的重复`、`鼠标停在已替换的卡片上`、`整块解析失败后再按`。IntelliJ 侧同源规则见「按段解析:页面先自曝「解析中」,Kotlin 侧不得静默返回」。

### I-23.3 详解面板:占位与终态同一落点,且插在句外时不许让句子变块级

**规则** 加载占位面板与最终面板必须调用**同一个**落点函数(IntelliJ 侧 `PreviewRenderer.#anchorDetail`)。只有在「句内还有位于点击行下方的成分」时才插在句内并加 `english-syntax-has-detail`;否则插到与点击行**共行的最后一句之后**,并**摘掉**该类(对齐 Chrome 端 `.sentence:has(.detail)` 仅在面板真在句内时命中的语义);`#closeAllDetailPanels` 也要清残留的类。

**症状** 占位若图省事直接 `sentence.after(panel)`,面板先出现在整句末尾、等模型内容回来才跳回点击行(I-23 的行判定修好后,这条后加的占位路径没跟着走同一判据,老 bug 以「先在句尾、后跳回来」的形式复发)。无条件加 `has-detail` 则让句子撑满整栏,本来与它共行的短句被挤到面板下方——用户看到的是「本来一行,点一下变两行」。

**测试** `intellij-plugin/src/main/resources/web/render.test.ts` 的 "anchors the loading placeholder on the clicked line so the panel never jumps when content arrives" 与 "keeps sentences that share a visual line on that line: the panel goes after the last one"(happy-dom 零布局,靠 mock `getBoundingClientRect` 造行)。

### I-23.4 chat 气泡的 markdown 渲染只经受限渲染器,禁 innerHTML

**规则** assistant 气泡(流式分片 / 落定答案 / `restoreHistory` 历史轮)的 markdown 渲染**只允许走受限渲染器** `chat-markdown.ts`(双端平行实现,子集与安全约束逐字同款):全部节点经 `createElement` / `createTextNode` / `textContent` 构造,**绝无 `innerHTML` / `insertAdjacentHTML`**;只渲染 assistant 气泡,user/error/notice 保持纯文本;`ChatTurn.content`、桥消息与 SW 协议存**原始文本**,渲染纯在显示层。双端任何一侧要动子集或行内解析规则,另一侧必须同步(平行实现没有共享代码可依赖,靠两侧同构测试钉住)。

**为什么** chat 提示词不约束输出格式,模型默认回 markdown,纯文本显示会满屏 `**`/列表符号;但「引 marked + DOMPurify」会往 MV3 bundle 塞两个依赖、sanitize 配置本身是新出错面(v1 spec 列为非目标即为此)。渲染器不解析的内容(链接、嵌套列表、原始 HTML)一律原样字面显示——这是安全边界不是缺陷:模型输出的 `<script>` / 事件属性天然变成文本节点,XSS 面与纯 `textContent` 持平。

**症状** 有人图省事改用 `innerHTML`(或新加了链路直写 HTML)→ 模型回答里混进 `<img onerror=…>` 即注入,预览页/页面上下文里执行任意脚本;或一侧改了子集另一侧没跟 → 双端同一模型同一回答渲染不一致。

**守护测试** 双端 `chat-markdown.test.ts` 的「原始 HTML 字面显示:不产生 script/img 元素节点」与 12 条同构用例;`chat-panel.test.ts` 的「assistant 回答经受限 markdown 渲染」「user 气泡不渲染 markdown」(Chrome 侧 4 条 / IntelliJ 侧 5 条,含 error 气泡守卫)与 preview.css 文本钉(IntelliJ)。

## 测试与验收

### I-24 用探针,不用墙钟

**规则** 判"是否真调了模型"用 fetch 计数 / 请求记录;判"预载成功"断言 `detailReady === detailTotal && detailFailed === 0`,不能只断言"结束了"。

### I-25 教学语料只断言结构不变量

**规则** `chrome-plugin/tests/fixtures/teaching-sentences.json` 的测试只校验分句、无损分词、声明的词元数,**永不断言唯一的模型答案**——不同模型对成分的切分本就可以不同。

### I-25.1 准确性修改必须用黄金集评分，CI 保持离线

**规则** core 准确性变化要用 `core-gold-annotations.json` 与纯评分器比较 baseline/candidate，至少看整句 exact、span/labeled span P/R/F1、exact-span role accuracy 和逐句错误；不能只凭某一句手测。CI 只校验黄金 fixture 自洽与 scorer/runner 公共逻辑，不运行 `.superpowers/acceptance/run-core-gold-evaluation.mjs`，也不访问真实模型。

**为什么** 单句手测会把随机性与样例偏差当成整体提升；反过来把真模型评测放 CI 会引入密钥、费用、网络和 provider 波动。

**症状** 修好一个例句却让整体 span F1 下降，或 CI 因外部模型限流/输出漂移随机红。

**守护测试** `core-gold-annotations.test.ts`、`scripts/core-evaluation.test.mjs`、`scripts/core-evaluation-runner.test.mjs`。

### I-25.1.1 黄金标注不得只靠 validator 收编

**规则** 进 `core-gold-annotations.json` 的每一句都要人工核过语言学正确性。通过 `validateCoreBatch` 只说明结构自洽(区间在句内、有序不重叠、覆盖完整),不说明划分对。

**为什么** 2026-08-30 那批 32 句(`auto-gen-*` / `retry-*` / `improved-*`)是模型批量生成后只跑结构校验就并进来的,9-02 逐句复核出 15 处错标:`that` 单独当 `ATTRIBUTIVE_CLAUSE`、`developers` 当 `SUBJECT_CLAUSE`、`near the frontier of` 介词悬空、系表结构两种口径混用、`It's` 整体当主语(整句没有谓语)。黄金集是「正确划分」的定义,错标注会让评分器**奖励**线上正在犯的错——用户截图里的错误划分与 `auto-gen-035` 的标注完全同构。

**症状** 提示词改对了反而掉分;线上反复出现的某类错误在评分里看不见。

**守护测试** `core-gold-annotations.test.ts` 把能机器判定的口径都钉住了(整份过生产 validator、of 短语不得藏在名词短语成分里、角色覆盖面),但**语言学正确性没有自动守护**,只能靠复核。新增句子时同时补一条能机器判定的口径断言。

### I-25.2 真模型 runner 的 base URL 必须先校验再使用

**规则** `CORE_EVAL_BASE_URL` 只接受 HTTP(S)，拒绝 username/password、query 与 fragment；启动时必须在任何日志、Vite 初始化或网络请求前完成校验。completion 请求、控制台与 candidate artifact 统一使用去尾斜杠的规范化安全 URL。

**为什么** URL credentials、query 或 fragment 可能携带密钥或改变 provider 请求语义；若网络请求与 artifact 记录不同值，评测结果将无法可靠复现，也可能在日志或文件中泄露凭据。

**症状** runner 把秘密写进控制台/candidate JSON，或 artifact 声称请求了一个端点、实际请求却带了额外参数。

**守护测试** `scripts/core-evaluation-runner.test.mjs` 的默认 URL、协议、credentials、query、fragment 与尾斜杠用例。

### I-26 lint 基线是恰好 1 个错误

**规则** 那一个是 `chrome-plugin/src/options/options.test.ts` 的 `no-unnecessary-type-assertion`。不修它,也不新增。在 `chrome-plugin/` 里用 `npm run lint:baseline` 判定,别看 `eslint .` 末尾那行(它报的是"可自动修复"的计数)。

### I-27 验收脚本永不提交

**规则** 放 `.superpowers/acceptance/`(已 gitignore),API key 只从环境变量读,日志一律脱敏。

## IntelliJ 插件

### 密钥不进 JCEF

**规则**:API key 只经 `CredentialStore` 存取(生产实现是 PasswordSafe);任何发往 JCEF 页面的脚本、bridge 消息、缓存值、日志与异常 message 都不得包含它。

**为什么**:预览页运行在 JCEF 渲染进程里,等于把内容暴露给一条不可信信道;一旦 key 混进 JS 可见面,页面注入即可外传。`onPageMessage` 在入口就经 `BridgeProtocol.parsePageMessage` 做键白名单过滤,`apiKey`/`headers`/`baseUrl` 一律整体拒绝。

**症状**:密钥泄漏通常没有功能症状,只在审查/抓包时暴露——所以靠测试钉住而不是靠观察。

**守护测试**:`intellij-plugin/src/test/kotlin/.../integration/SecretIsolationTest.kt`(脚本与桥消息双向断言)。

### generation 双闸

**规则**:预览重渲染(`setHtml`)后 generation 递增;Kotlin 侧 `PreviewSession.onGenerationChanged` 取消旧 document 的在飞请求并清空句子记录,JS 侧 `parseHostMessage` 丢弃 generation 不匹配的一切回调。

**为什么**:Markdown 每次保存都会重建预览 DOM;不设闸的话,旧文档的迟到响应会把新 DOM 渲染成上一版内容(卡片文本与页面文本错位)。只在一端校验不够:Kotlin 漏闸会浪费请求并污染会话,JS 漏闸会污染 DOM。

**症状**:切换文档后短暂出现"不属于这篇文章的译文"。

**守护测试**:`PreviewSessionTest`(`generation change bumps and clears sentences`)+ `bridge.test.ts`(`drops messages from stale generations`)。

### 渲染换代边沿必须排除「我方主动清卡」

**规则**:MutationObserver 用「卡片从有到无」(trackPreviewRendered)判官方 `updateDom` 重渲染、上报 `PREVIEW_RENDERED`。**我方主动清卡(`RESTORE_ALL` 触发 `renderer.restoreAll()` 删卡)必须在 RESTORE_ALL 分支同步把「有卡片」基线 `previewHadCards` 复位为 false**,让它不构成 true→false 边沿。

**为什么**:清卡也是 DOM 变更,同样会触发 MutationObserver。若不清基线,「停止并恢复原文」把自己删的卡误判成官方重渲染,Kotlin 换代重扫后 `rescan()` 又会 `setStatus("正在解析 N 段…")`——表现为点完停止进度浮层反而重现。

**症状**:点「停止并恢复原文」后,预览页右下角又亮起「正在解析」进度浮层(看似又开始翻译)。

**守护测试**:`intellij-plugin/src/main/resources/web/bootstrap-lifecycle.test.ts`(`RESTORE_ALL 清卡后不再把清卡误判成官方重渲染、也不重新亮出进度浮层`)。

### 卡片句子必须按源序排列

**规则**:`#blockSentenceOrder` 只按消息到达顺序累积句子 ID,但 `#repaintBlock` 渲染前**必须**按 sentenceId 末尾的 `index` 数值升序重排(`bySourceOrder`),让卡片里句子顺序等于原文出现顺序。

**为什么**:流式分片按模型输出到达,可能先吐后半句(s2 先于 s1 到)。若不重排,`#blockSentenceOrder` 里就是乱序,最终卡片英文会和原文顺序对不上。Chrome 端用 `setExpectedSentenceIds` 从宿主拿源序;IntelliJ 端 sentenceId 是 `s-{blockId}-{index}`,index 即源序,可直接从 ID 推断。

**症状**:翻译卡片的英文行顺序与原文不一致(常见于一句分多次流式、或多个句子乱序到达)。

**守护测试**:`render.test.ts`(`renders sentences in source order even when streamed messages arrive out of order`)。

### IntelliJ 自动扫描必须保留连字符自定义标签的正文

**规则**:`scanMarkdownBlocks` 除标准 Markdown 块 `h1-h6/p/li/blockquote/dt/dd/caption/th/td/figcaption` 外，还必须把标签名含连字符的自定义元素作为候选；所有候选仍经过自动排除区、叶子块与英文占比校验，短语义标签(h1-h6/dt/caption/th)有英文实词即可、其余候选维持最短 20 字符——不能放宽成扫描任意容器。

**为什么**:Markdown 中的 `<HARD-GATE>`、`<EXTREMELY-IMPORTANT>` 等原始 HTML 会被官方预览保留为自定义 DOM 元素，内部直接文本不会自动生成 `<p>`。只查询标准块标签会在进入 Kotlin 分句和模型请求前整段漏掉。

**症状**:普通标题和段落均能翻译，但自定义标签起止行之间的英文完全没有翻译卡片，也没有模型错误。

**守护测试**:`intellij-plugin/src/main/resources/web/preview.test.ts` 的 "collects text wrapped by hyphenated custom elements"。

### Markdown 内部 API 不出 `markdown/` 包

**规则**:`org.intellij.plugins.markdown.*` 类型只允许出现在 `markdown/` 包与 `plugin.xml`;不反射访问官方 `MarkdownJCEFHtmlPanel` 私有字段。官方 Markdown JCEF 面板**只经平台基类 `com.intellij.ui.jcef.JCEFHtmlPanel` 引用**,绝不引用 Markdown 插件的具体面板类(FQN 在 IDEA 版本间会迁移:2026.2 把 `MarkdownJCEFHtmlPanel` 从 `org.intellij.plugins.markdown.ui.preview.jcef` 挪到 `com.intellij.markdown.jcef.preview` content module;绑定任一 FQN 都会在用户升级 IDE 后 NoClassDefFoundError)。面板的 `UserDataHolder` 也不由平台基类承诺——经运行时 `as?` 转换接住两端。

**为什么**:Markdown 插件的 API 没有 compat 承诺;泄漏面每多一个包,升级时编译断裂点就多一处。

**症状**:IDEA 版本升级后随机位置编译红。

**守护测试**:无自动化(包依赖约定);`check-docs-drift.mjs` 会把 `markdown/` 的改动路由到 rendering/overview 提醒核对。

### 页面消息必须有消费者,接线只有一处

**规则**:JS→Kotlin 的 `VISIBLE_BLOCKS`/`DETAIL_REQUEST`/`RETRY_SENTENCE`/`PARSE_BLOCK` 必须经 `PreviewSessionConnector`(Start Action 调 `PreviewSessionConnector.start`,按段解析走同文件的 `parseHovered`)派发进会话;接线顺序不可拆——先 `connect` 再 `manager.start`,会话初始为 `STOPPED`,先于 start 到达的 `VISIBLE_BLOCKS` 会被 `onVisibleBlocks` 直接丢弃。`PARSE_BLOCK` 是唯一不需要「后启动会话」的一条:`parseExplicitBlock` 在 STOPPED 时自己置 RUNNING,所以 `parseHovered` 只接线、不调 `manager.start`,也不置 `autoScan`。

**为什么**:Panel 的 `onPageMessage` 只做协议校验与转发,自己不认识会话;「移除自建预览面板」重构(ca8b93c)曾把接线整体丢掉,协议、会话、渲染每一层单测全绿,但端到端没有任何一条页面消息到达会话。

**症状**:点「开始句法学习」弹正常提示,预览页毫无变化、无任何报错——每层都以为别的层在消费。另:合成 `PREVIEW_READY` 喂回 `onPageMessage` 只是 Kotlin 侧自言自语,驱动 JS 重扫必须执行 `window.__englishSyntaxInitialize`(经 `panel.requestScan()`)。

**守护测试**:`intellij-plugin/src/test/kotlin/.../session/PageMessageWiringTest.kt`(走 Panel 桥接入口断言 VISIBLE_BLOCKS 真正注册进会话;同文件另有一例走 `PARSE_BLOCK` 断言按段解析同样到达会话)。

### 预览页 CSP 没有不安全 eval——bundle 必须走顶层注入

**规则**:向官方预览页注入的脚本里**禁止** `eval('代码')`、`new Function(...)` 与动态 `<script>` 内联(含 `textContent = code` 的 script 元素)。要执行大段 JS(`web/bundle.js`),把它**原样**作为一次独立的 `executeJavaScript` 调用发出(浏览器 API 级注入,不经过页面 CSP);需要字符串拼进脚本的只有小段字面量(CSS、JSQuery 回调),走 `escapeJsString`。

**为什么**:官方 `MarkdownJCEFHtmlPanel` 的页面带 CSP(`PreviewStaticServer.createCSP`):`script-src` 只允许官方静态服务器 URL、`connect-src 'none'`,**没有 `'unsafe-eval'`**。页面上下文里的字符串求值会被 CSP 静默拦截——bootstrap 那句 `eval('$injectJs')` 使整个 bundle 一行都没执行过,`window.__englishSyntaxInitialize` 从未定义。CEF 的 `executeJavaScript` 与 DevTools 控制台同级,不受页面 CSP 约束(官方 `updateDom` 自己就这么执行 JS)。

**症状**:与前一条接线丢失完全同相——点开始后毫无变化、无报错。两个 bug 叠在一起先后修过,排查时先确认 bundle 是否执行(页面上 `window.__englishSyntaxInitialize` 是否为函数),再看消息是否被消费。

**守护测试**:`EnglishSyntaxPreviewPanelTest` 的 `injection never evaluates strings because the official preview CSP has no unsafe-eval`(断言注入输出里没有 `eval(`/`new Function`/`<script`,且会触发 initialize)。

### 首屏可见性不能依赖 IntersectionObserver 的初始回调

**规则**:`observeBlocks(...).start()` 必须**先用几何判定**(`getBoundingClientRect` 与视口±一屏求交)播种可见集合并立即上报,IntersectionObserver 只负责之后的滚动增量。fallback 分支(rAF/scroll)本来就是几何判定,不受影响。

**为什么**:JCEF 里 IntersectionObserver 的初始回调不可靠——`observe()` 之后可能不产生任何 entries。而 start() 若只重发「当前 Set」,那是个空集,`rescan` 的回调里 `visible.length === 0 → return`,**`VISIBLE_BLOCKS` 永远不会发出**。真机日志证据:注入成功、双向通道正常(`PREVIEW_READY` 两次到达)、然后一片寂静——卡在这一环。

**症状**:与 CSP/接线丢失同相:点开始后毫无翻译、无报错。三层 bug 叠着修过;排查顺序:先看 `onPageMessage: PreviewReady` 有没有(没有=JS 没跑/通道死),再看 `onVisibleBlocks`(没有=本条坑)。

**守护测试**:`preview.test.ts` 的 `reports geometrically visible blocks immediately even if IntersectionObserver never fires its initial callback`(stub 一个永不回调的 IO,断言 start() 仍同步上报非空可见集)。

### 渲染的 DOM 变更会回流成新的 VISIBLE_BLOCKS——两端都要防环

**规则**:Kotlin 侧 `onVisibleBlocks` 只对「首次到达或 FAILED/STALE」的句子注册/入队,**READY 句绝不重置重派**;JS 侧 `rescan` 的可见性回调对「相同可见集合(blockId 指纹)」不重复上报,指纹在 `initialize`(新代次)时重置。

**为什么**:插件自己的卡片渲染也是 DOM 变更,而 MutationObserver 监听整个 document——`CORE_RESULT → 渲染卡片 → mutation → rescan → 再次 VISIBLE_BLOCKS(同一批块)`。若 Kotlin 无条件把句子重置为 DISCOVERED,链路闭合成环:缓存命中 → 再发 CORE_RESULT → 再渲染 → 循环不止。真机症状:**CPU 狂转、请求风暴、卡片反复重建**(实测一轮 10 块 24 句,13 秒一循环)。单端防不够——Kotlin 防环保住模型请求不发,JS 指纹去重保住桥消息不刷屏,两层各自独立生效。

**症状**:开始后翻译出现,但 CPU 持续高占用、日志里 `onVisibleBlocks → dispatch → outcome(cacheHit=true)` 无限重复。

**守护测试**:`PreviewSessionTest` 的 `repeated visible blocks after ready do not redispatch`(同一批块重复上报三次,断言 `analyzeCalls` 恒为 1、相位保持 READY)。

### 详解必须复用已校验的核心分析

**规则**:IntelliJ `PreviewSession` 收到完整 `CoreBatchOutcome` 后,必须把每句 `CoreAnalysis` 保存在对应 `SentenceRecord`;点击成分时只允许把这份权威结果传给 `analyzeDetail`。核心结果尚不存在时不发详解请求;`CORE_STREAM` 的暂定成分只供渲染,不能充当 verified core。

**为什么**:详解提示词明确把 `verifiedCore` 视为不可变输入。若会话临时构造 `components=[]`,模型看不到正文已经确认的成分边界,会重新猜结构;复杂语序下容易把相邻短语重复拆分,局部译文也与正文卡片错位。

**症状**:正文核心卡片看似正常,点击后详解标注却重复/交叠,或把组件级 gloss 按英文语序硬拼成不自然中文。

**守护测试**:`PreviewSessionTest` 的 `detail request reuses the verified core analysis`。

### 详解结构不得越出 focus 或互相重叠

**规则**:`DetailAnalysis.structures` 每项必须完全位于请求 focus 内,按 Token ID 升序且互不重叠;完整响应和缓存读取由双端 `validateDetail` 把关,流式 `ProvisionalStructures` 使用同一范围/顺序规则。提示词同时禁止“先返回整段,再重复拆内部”。

**为什么**:结构只是自由数组,JSON Schema 只能约束字段类型,不能表达跨项区间关系。若不做语义校验,模型会同时返回 `how much process the request needs`、`how much`、`process`、`the request`、`request`、`needs`,渲染层忠实还原后就像把同一句重复了多遍。

**症状**:详解标注英文重复、区间嵌套,圈号解释列表也重复描述同一批词。

**守护测试**:双端 `AnalysisValidatorTest` / `analysis-validator.test.ts` 的 focus/overlap 用例,以及 IntelliJ `AnalysisServiceTest.detail stream drops nested structures before rendering`。

### Action 的 `update()` 绝不能触发 JCEF 注入

**规则**:三个句法学习 Action(`Start`/`TogglePause`/`Stop`)的 `update()` 只允许**只读定位**已存在的面板 wrapper(`EnglishSyntaxPreviewPanel.findWrappedPanel`,内部只 `getUserData(WRAPPER_KEY)`),**禁止**调用会 `wrap`/`attach`/注入的 `findPanel`。`findPanel` 只在用户真正点按钮的 `actionPerformed` 里用。第四个 Action `ParseHoveredBlock` 把这条推得更彻底:它的 `update()` **连面板都不查**,只看「当前文件是 Markdown」与 JCEF 是否可用(`PreviewActionSupport.hoverParseEnabled`)——它挂着快捷键,IDEA 在按键分发与菜单刷新时都会跑 `update()`,查面板的代价比只从菜单进入更高。

**为什么**:IDEA 展开 Tools 菜单、刷新工具栏等高频事件会对菜单内每个子 action 跑一次 `update()`。若 `update()` 里调用 `findPanel`(内部 `wrap → attach → 注入 bundle + __englishSyntaxInitialize`),会导致「点开工具菜单就自动初始化 JS、扫描全文、给每段打解析中标记、显示状态浮层」的**假翻译**——页面看起来像自动翻译了,但 Kotlin 侧从未有过 RUNNING 会话,也就没有真实模型请求,「翻译不出来」,且暂停/停止因无会话而灰色。曾因把定位改成按当前文件面板而在 `update()` 里调用 `findPanel` 触发此回归。

**症状**:点「工具」菜单即出现解析中竖条 + 右下角状态浮层,但无翻译结果;暂停/停止按钮灰色(无会话)。

**守护测试**:依赖设计约定,`findWrappedPanel` 只读 `getUserData`、不创建 wrapper(结构上无法注入);三个会话 Action 的 `update()` 一律走 `findWrappedPanel`。`ActionStateTest` 的 `hover parse availability only depends on file type and runtime` 钉住第四个 Action 的启用判据里不含面板。

### 新增页面消息要同步五处,其中一处漏了不会变红

**规则**:新增一个 JS→Kotlin 页面消息,五处缺一不可——`bridge/BridgeProtocol.kt` 的 `PageMessage` 成员、`parsePageMessage` 分支、`session/PreviewSessionConnector` 的 `when`、`BridgeProtocolTest`,以及 **`resources/web/bridge.ts` 的联合类型 + `PAGE_KEYS_BY_TYPE` + `parsePageMessage` 分支(含 `bridge.test.ts`)**。

**为什么**:JS 侧那份 `parsePageMessage` **运行时并不生效**——`bootstrap-entry.ts` 直接 `postToHost(...)` 构造消息,不经它校验,它只被 `bridge.test.ts` 调用。它存在的意义是让两侧白名单逐字对齐、供后来人照抄。因为不在运行链路上,漏了它**不会有任何测试变红**,Kotlin 侧全绿、功能也正常。

**症状**:没有即时症状。代价在下一次——后来人照着 `bridge.ts` 加消息时,抄到的是一份缺项的样板;或有人误以为页面消息经过 JS 侧校验而把校验逻辑只加在那一侧。`PARSE_BLOCK` 就是这么漏掉的,实现到一半才发现。

**守护测试**:无自动化(结构性约定)。`bridge.test.ts` 只能钉住已加进去的那些消息,钉不住「有没有漏加」。

### 显式手势不套用自动扫描的取舍(IntelliJ 侧)

**规则**:`nearestPreviewBlock` 只保留四条判据——排除区、内容边界、叶子块、文本非空。内容边界通常是渲染盒子；但标签名含连字符的 Markdown 自定义元素即使 computed display 是 `inline`，也必须认元素自身。**不得**加上 `scanMarkdownBlocks` 的 20 字符下限与英文占比 60% 门槛；普通 `span/em` 仍按渲染盒子向上找，不能误当整段。

**为什么**:`scanMarkdownBlocks` 要在整篇里躲开边栏与样板文字,那些门槛是为「自动决定翻什么」服务的;快捷键悬停解析是用户已经指明了目标,再拿统计门槛去否决用户就是纯粹的误判。按渲染盒子而非标签名认普通块的理由同 Chrome 端:Mintlify 一类文档站整篇正文都是 `<span>`。但 `<HARD-GATE>` 等自定义标签在 Chromium 中默认是 `display:inline`，元素本身却是 Markdown 作者声明的内容边界；若仍要求块级显示，它会被跳过，向上又只能撞到包住全文的非叶子容器。

**症状**:鼠标明明停在段落上,按快捷键却提示「未找到可解析的段落」——短段落、术语行、中英混排行、span 排版的文档站，以及 `<HARD-GATE>` 等连字符自定义标签全中招。

**守护测试**:`preview.test.ts`(`accepts short and non-english blocks that the auto scanner would skip`、`accepts a div whose only children are inline`、`accepts a hovered hyphenated custom element even when the browser renders it inline`)。

### 手动扫描模式下 rescan 绝不上报

**规则**:`autoScan=false` 时 `rescan()` 只做 `registerBlock`,**不得** `postToHost(VISIBLE_BLOCKS)`。`EnglishSyntaxPreviewPanel.autoScan` 默认 false,只有 `PreviewSessionConnector.start` 置 true。

**为什么**:我们插入卡片本身就是 DOM 变更,会触发 MutationObserver → rescan;保存后官方 `updateDom` 重渲染还会经 `PREVIEW_RENDERED` 换代重发 `initialize`,那一路会 `resetScanRegistry()` 并清空 `lastVisibleFingerprint`,于是全部块重新变成「未注册」。任一条都会把整篇文档送去翻译。

**症状**:按一次快捷键(或按一次后保存文件),整篇文档全部开始翻译——「按段翻译」变成整篇翻译,长文档瞬间几十上百次模型请求。

**守护测试**:`bootstrap-lifecycle.test.ts`(`autoScan=false 时只注册不上报，浮层也不亮`)、`PageMessageWiringTest`(`parse block from the page lightweight-starts the session and registers only that block`,断言 `panel.autoScan == false`)。

### 按段解析:页面先自曝「解析中」,Kotlin 侧不得静默返回

**规则**:`parseHoveredBlock` 在按下的那一刻就打上「解析中」竖条并亮起浮层,撤掉它的**唯一**信号是该 `blockId` 的 `CORE_RESULT` / `CORE_ERROR`。因此 `PreviewSession.parseExplicitBlock` 里 `registerFresh` 返回空集时**不得** `return`,必须走 `replayBlock(blockId)` 把该块已存的 `CoreAnalysis` 经同一个 `applyOutcome` 原样重发一遍。页面侧则要在下发前先挡住「已经出过卡」的段落(`HIDDEN_ATTRIBUTE` 判据),两头各守一道。

**为什么**:`registerFresh` 有反环不变量——已到终态的句子不再注册(我方插卡本身是 DOM 变更 → rescan,否则永远循环),所以「同一段再按一次」必然拿到空集。空集静默返回等于让页面自己许下的承诺无人兑现。重发不构成环:不调模型、按段路径 `autoScan=false` 不上报 `VISIBLE_BLOCKS`、整篇模式下 READY 句同样被 `registerFresh` 挡掉;全部在飞时只记日志,否则同一句会被发两遍。

**症状**:同一段已经翻译好,再按一次快捷键就永远停在「解析中」(竖条呼吸动画 + 右下角浮层不灭);顺带 `renderer.registerBlock` 清空该块的句子映射,卡片还在 DOM 上但点成分毫无反应。

**守护测试**:`PreviewSessionTest`(`parse explicit block replays the stored result instead of going silent`)、`bootstrap-lifecycle.test.ts`(`同一段解析完再按：提示已解析、不重复下发，卡片仍点得动`)。

### 被卡片替换的原文必须真的隐藏

**规则**:`preview.css` 必须有 `[data-english-syntax-hidden] { display: none !important; }`。属性本身只是标记(`restoreBlock` 据它精确删除),隐藏是 CSS 的责任;`!important` 是为了压过官方 Markdown 主题里特异性更高的 `p`/`li` 规则(与 Chrome 端注入 `.<hide-class>{display:none!important}` 同款考虑)。

**为什么**:卡片插在原文**之后**,原文是卡片的兄弟节点。规则缺失时一段翻完屏上有两份文字,而且鼠标本来就停在那份可见原文上——`parseHoveredBlock` 里的 `closest("[data-english-syntax-card]")` 只拦得住「停在卡片里」,拦不住兄弟节点,于是同一段被重复下发(见上一条)。

**症状**:一段翻译完成后原文与卡片同时显示;紧接着再按快捷键就复现「一直显示在翻译状态」。

**守护测试**:`render.test.ts`(`the injected stylesheet really hides the replaced original, not just marks it`——happy-dom 不加载注入的样式表,只能按文本钉住规则)。

### 评测 artifact 的派生元数据要确定性重算,不能混进 provider 输出

**规则**:`validatorErrors`、`report`、`hashes.messages`/`hashes.prompt` 这类**派生元数据**与 provider `raw` 是两类东西。生产行为变更(validator/prompt 改动)后,已保存 baseline 的派生层要么按生产代码确定性重算、要么显式登记 partition drift——**绝不能用旧 validator 的判定冒充新行为下的产物,也不能为了对齐而重跑或改写 provider raw**。

**为什么** Task 4 曾在 runner 里让普通轮绕过 production 校验、用自己算的 `validatorErrors` 冒充生产诊断(修复:首轮一律走 committed `productionValidationErrorsFor`,Task 5 又曾把 first-pass 模式接错作用域拿到 `ReferenceError`,随后统一成共享生产诊断 helper);Task 9/10 的 validator/prompt 变更让六份旧 baseline 的「最后拒绝集合」与冻结 partition 不一致,靠 Task 4 ruling 的「只重算派生元数据、provider raw 一字不动」化解。反过来,**Gradle 配置缓存会把 `:intellij-plugin:test` 标成 UP-TO-DATE 而无视 `shared-fixtures/` 的变更**——fixture 相关任务必须 `--rerun-tasks`,否则你验证的是上一次的 fixture。

**症状** ① runner 首轮出现 `ReferenceError: validationErrorsFor is not defined`,或失败句被标成 `.invalid` 假失败;② 旧 baseline 复评时拒绝文案仍是已删除的旧措辞,`--compare-manifest` strict 门变红;③ 改了 `shared-fixtures/` 后 Gradle 全绿,单测却仍消费旧 fixture——Kotlin 侧的「双端一致」是假绿。

**守护测试** `scripts/core-evaluation-runner.test.mjs`(first-pass 与评分 API 强制 production 校验上下文)、`scripts/core-evaluation.test.mjs`;baseline 重算后逐份 `--validate-artifact` strict 复核 + provider raw 摘要逐字节比对。

### 真页面评分以修正口径为准,记账差不算语义退化

**规则**:三次配对评测的上线判断用**预测尾标点归一化**后的数字(纯标点成分丢弃 + 句尾终止标点尾巴裁剪,与生产 validator `semanticComponents` 同口径;gold 不动,`fragment-portable-api` 尾标点例外保持可区分)。归一化把 core40 exact mean 从 0.675 修正回 0.84167(35/33/33 of 40)、visible 从 0.43333 修正回 0.46667(10/9/9 of 20)、final failures 3 → 0、c2wf 0——修正后仍非 exact 的合并才是真退化,记为 v14 回归靶:`ho-clause-1/2` 系表合并成单个 `PREDICATE`、`spring-vp-coordination` OBJECT 吞分词后置 ATTRIBUTE、`arxiv-figure-caption` FRAGMENT_HEAD+ATTRIBUTE 双重合并、`nonfinite-when-phrase` 教学空隙。

**为什么** gold 总体约定标点不覆盖,而 prompt 明文允许成分含标点;模型把句尾 `.` 并进最后成分只是覆盖记账差,不归一化会被 exact 与 span 记账双重惩罚,把「模型行为变化」误报成「语义回归」(Task 11 曾据旧口径误判 candidate 大跌,又在更正后把因果写反——标点措辞自 v12 起逐字未变,变的是模型行为)。

**症状** 修复前后的真实差异被 9 句「差 1 字符」的 lost-exact 淹没;或反过来,归一化被当成洗白——它只对称移除记账差,`ho-clause-1/2` 这类真实合并照旧非 exact。

**守护测试** `scripts/core-evaluation.test.mjs` 的归一化双向用例(纯标点丢弃、尾标点裁剪、gold 例外保持 exact、等值预测不反向惩罚);`core-evaluation-traces.json` 与真实 artifact 的内嵌 `report` 均按归一化 scorer 重算。

### repair 错误坐标必须与模型所见 JSON 一致

**规则**:repair prompt 里每条错误都要能唯一定位——按 `sentenceId` 分组(含 missing/duplicate 的四类路径与 `rawOccurrence`),组内 `components[k]` 的 `k` 必须是**该句 raw 数组的原始下标**,不是 validator 过滤纯标点成分后的下标;语法门的邻接判断仍按**语义成分序列**取(被跳过的纯标点不算「紧跟」)。

**为什么** 验证器按句单独调用,错误路径恒以 `sentences[0]` 起;多句错误被 `flatMap` 扁平拼装后,真机 108 个 repair 里 47 个多句样本的所有错误都标着 `sentences[0]`,模型无从判断该改哪一句。component 索引错位实测 15 例:错误指向 `components[10]` 而模型 JSON 里真正该改的是第 11 个(中间一个纯标点成分被丢弃),模型照着指令改错成分,两轮修复预算被白白烧掉。

**症状** repair 轮数居高不下但失败句不变;对 repair prompt 做 `toContain(sentenceId)` 断言通过(输入句列表本来就带 ID)却测不出分组缺失;把邻接判断误换成原数组下标后,定语从句后接宾语的拒绝门静默失效(接受集合改变)。

**守护测试** `analysis-validator.test.ts`(原始下标用例 + 接受集合不变用例 + 邻接平移用例)、`repair-errors.test.ts`(四类路径与重复并存)、`analysis-service.test.ts`(解析 `Validation errors:` 段的分组与逐轮收窄)、Kotlin 同构三件套;离线差分脚本(新旧 validator 对同一批真机 Invalid JSON,唯一允许差异是路径)。

### MathML `alttext` 是 TeX 源码,不是页面文本

**规则**:`<math>` 送进句子层的文本一律读「剔除 annotation/annotation-xml/mphantom/隐藏子树后的可见 MathML 文本」,**绝不读 `alttext`**——LaTeXML 的 `alttext` 恒为 TeX 源码(`H_{0}={71.9}_{-7.5}^{+9.1}`、`\Lambda`),采它会把 TeX 语法污染进句文本、Token、缓存键与页面显示(2026-09-12 真机实测 79/1548 个成分含反斜杠,模型对公式 span 只能回显 LaTeX 而进译文质量门)。

**为什么** 旧实现「alttext 优先」基于「alttext 是公式的规范文本表示」的假设;LaTeXML 生成的页面里它其实是渲染前的 TeX 源码,可见文本才是用户所见(`H0=71.9−7.5+9.1`、`Λ`)。该改动改变 token 文本,必须与两条提示词版本一起升(见 model-pipeline)。

**症状** 页面卡片上出现 `\Lambda`、`\vec{\phi}` 这类源码;公式成分的译文是 LaTeX 回显;换任何模型都复现(不是模型问题,是输入表示问题)。

**守护测试** `readable-dom-text.test.ts`(alttext 不采用、可见树读取、mtext 保留、mphantom 排除、嵌套 math 不重复、隐藏子树阻断、空表示不产出空片段);page-inventory 冻结契约(fixture 文本随可见文本更新,如 `p(z|Λ)` 不再是 alttext 的 ASCII 转写)。

### 「通过校验但标错」必须与失败分开度量

**规则**:验收不得只看 failures——`II.2.2` 编号被切成独立 `FRAGMENT_HEAD`、标题词降级 `ATTRIBUTE` 这类**静默错标**通过全部校验、写进缓存、长期显示。固定审计集(`shared-fixtures/audit-silent-mislabel.json`)按 token 区间约束裁决,报告两轴(运行:未运行/未终态/校验失败/通过 × 裁决:待裁决/满足局部约束/满足完整 gold/违反约束/违反 gold)与两个比率(静默错标率、正确率下界);分母为 0 报 N/A 不是 0%。局部约束通过不等于整句符合 gold(只有 `acceptedAnalyses` 逐组整体命中才算),待裁决项不算正确,没有逐句终态证据不得推定通过(流式分片先建 DOM 但仍 `requesting`)。

**为什么** 只看失败率会把「模型从静默错变成全部失败」误读成退化,或反过来把静默错当成功。审计器第一版有三处会虚报正确:把局部约束通过命名成 `meets-gold`、把 `pending` 计进正确分子、CLI 把任何匹配到的 DOM sentence 硬编码为 `passedValidation: true`(流式临时卡片也会命中);三处都已由单测钉住。审计集本身也曾标错:`figure-label-noun-fragment` 的 `must-cover-together` 要求主体吞入后置 of 短语,会把符合口径的正确拆分判违反——oracle 错了比没有 oracle 更糟,所以 `validateAuditSetV1` 现在用生产 tokenizer 校验 tokenCount 与 span 边界。

**症状** 「失败块比例下降」但页面上的错标没人看见;prompt 教学效果的验收退化为主观目测。

**守护测试** `scripts/silent-mislabel-audit.test.mjs`(坏预测判违反、好预测判符合、未运行不进分母、oracle 自洽校验);CLI 直接消费真机报告。

### 脚注标号必须在 DOM 提取层处理,不能在纯文本分句层猜

**规则**:LaTeXML/ARIA 脚注按 DOM 结构(`.ltx_role_footnote`/`[role=doc-footnote]`/`sup.ltx_note_mark`)整棵排除;`segmentBlock` 不写 `字母.数字` 脚注启发式。

**为什么** 真实页面把 `<sup>2</sup>` 粘到句号后得到 `uncertainties.2`,会让两句粘成 97 词畸形长句。但纯文本层的 `字母.数字 + 大写` 无法区分脚注与 `IV.2 Implications` / `Appendix B.2`;曾在 segmenter 加删除规则,直接把规范章节号腰斩,还破坏 start/end 相对输入文本的偏移契约。脚注是 DOM 产物,应该在有结构证据的层解决。

**症状** 长句中出现裸数字 `FRAGMENT_HEAD("2")`;或章节标题 `IV.2 Implications` 被切成两句。

**守护测试** `readable-dom-text.footnote.test.ts`(真实脚注 DOM) + `segmenter.section-number.test.ts`(IV.2/II.2/Appendix B.2 不腰斩)。

### 冒号先判结构类型,再赋角色

**规则**:所有含冒号输入统一走三步优先级:①冒号后是完整分句/疑问句→整体按 clause 分析,短字段标签标 `INDEPENDENT_ELEMENT`,不得用 `FRAGMENT_HEAD`;②前缀是 section/caption label→label 与中心词绑定为一个 `FRAGMENT_HEAD`;③后半是长标题重命名→冒号不覆盖,重命名中心标 `APPOSITIVE`;其它按内部谓语/宾语/状语拆。不得把三种情形写成互相平铺、无优先级的独立规则。

**为什么** 旧 prompt 同时有 Heading-number/Field-label/Colon-title 三条散文规则,模型不知道先判哪条:`Binary flag: is this galaxy…?` 5 次真机 9/10 失败(label 被标 `FRAGMENT_HEAD` 与主谓混用);`Table 1:`/`Figure 2:` 稳定产出两个 `FRAGMENT_HEAD`。

**守护测试** `prompts.test.ts` 的 Colon-structure 三分支断言、`field-label-contract.test.ts`、黄金句 `caption-label-binding`/`heading-number-binding`。

### 数学式豁免不能吞普通技术英语

**规则**:Han 译文门只豁免纯标点/数字引用和含**无歧义 Unicode 数学标记/希腊字母/U+2061-2064/括号内短公式形态**的 span。ASCII `/ ~ ^ _ | \` 不算数学标记——`TCP/IP`、`km/h`、`A/B testing`、`and/or`、`foo_bar` 都仍要求中文。

**为什么** 第一版把 ASCII 歧义字符放进数学字符类,会让整段技术英语的纯英文回显直接通过并写缓存,违背「翻译辅助理解英文」与 spec §5.2 专名必须补中文类型。

**守护测试** `translation-quality.symbol-span.test.ts` 13 个正反例 + Kotlin 共享 `translation-quality.json`。

### 会话入口的非取消异常必须就地兜底,记账读 PasswordSafe 也要失败隔离

**规则** `PreviewSession` 的每个入口(dispatch/dispatchRetry/detail/chat/feedback)都跑在普通 child Job 上(`PreviewSessionManager.obtain` 给会话的是 `Job(parent)`,非 SupervisorJob),协程内任何非取消 Throwable 逸散都会取消会话 Job——之后所有 `scope.launch` 静默 no-op。所以:① 每处 `analyzeCore` 调用都包同款兜底 catch(取消重抛 → 版本守卫 → AUTH_FAILED 走缓存兜底 → 其余折 NETWORK_ERROR 终态);② `pauseRegistry.recordAuthFailed`(suspend,组装凭据指纹要读 PasswordSafe)必须经 `recordAuthFailedSafely` 失败隔离——读失败只影响「这次没记上」(下次真实失败还会再记),log 后继续,取消照常重抛。

**为什么** F6 记账曾把这个洞从 dispatchRetry 扩到 dispatch:dispatch 的 outcome 记账在 try/catch 之后裸调,PasswordSafe 读失败直接逸散;dispatchRetry 则连 `analyzeCore` 都没有守卫。会话 Job 一死,state 仍停在 RUNNING、页面无任何报错,唯一救法是重建 preview 面板(2026-11-12 终审 Important)。整体 `runCatching` 吞掉一切也不行:吞掉 `CancellationException` 会破坏 stop()/换代的取消语义,必须显式重抛。

**症状** 模型层抛一次非取消异常(或 PasswordSafe 抖动一次)后,会话「假死」:崩溃句永远停在 QUEUED(无 CORE_ERROR 终态,JS 侧 settledBlocks 凑不满),新块再也不派发;测试里表现为 `manager.sessionJobForTest(...)` 不再 isActive、后续 `analyzeCalls` 不增。

**守护测试** `PreviewSessionTest`:`retry model crash folds to network error and keeps the session dispatching`(重试崩→NETWORK_ERROR 终态+会话活)、`pause bookkeeping failure during dispatch does not brick the session`、`retry pause bookkeeping failure is isolated and a later failure records the pause`(隔离只丢当次、PasswordSafe 恢复后照常记账)。

## 模型修复轮救不了结构性错误,detail 先本地 sanitize(2026-11-16)

- **规则**:`validateDetail` 失败后先走 `sanitizeDetailResponse`(排序/裁界/去重叠/替换回显键),二次校验通过即采用;只有不可救才进模型修复轮。SW 的 INVALID_MODEL_OUTPUT 错误透传上游真实 message。
- **为什么**:乱序/越界/重叠是本地可判、本地可修的结构错误,模型修复轮对它们没有额外信息优势。真机实测 deepseek-v4-pro 流式对详解稳定输出多形态病态(乱序+越界、逐 token 滑动重叠、```json 栅栏),修复轮输出甚至更糟——temperature 0 下同一 prompt 稳定复现,表现为「重试永远失败」。
- **症状**:详解面板报 INVALID_MODEL_OUTPUT,怎么重试都一样;SW 通用文案「模型输出不是合法 JSON」盖掉真实原因(正文解析失败 vs 逐条校验失败完全不同路),排查只能靠猜。
- **守护测试**:`analysis-service.test.ts` 的「detail 结构性错误先本地规范化解掉」(不进修复轮)与「structures 全部不可救时仍走模型修复轮」;`service-worker.test.ts` 的「INVALID_MODEL_OUTPUT 附带脱敏后的真实原因」。真机复现脚本:`.superpowers/acceptance/detail-invalid-json-repro{,2,3}.ts`(gitignored)。

## detail 本地结构修复必须双端同构(2026-11-18 补 IntelliJ)

- **规则**:Chrome `analysis-service.ts` 的 `sanitizeDetailResponse` 与 Kotlin `AnalysisService.kt` 的同名私有函数逐条同构(排序/裁界/贪心去重叠/替换回显键/截 grammarPoints,产物必须重过 validateDetail)。修一端必须同步另一端。
- **为什么**:2026-11-16 只修了 Chrome 端,2026-11-18 真机在 IDEA 插件复现同款「重试永远 INVALID_MODEL_OUTPUT: structures must be ordered and non-overlapping」——双端不一致等于一半用户裸奔。
- **症状**:详解/解析失败行显示「Model output remained invalid after two repairs: structures: must be ordered and non-overlapping」,重试无效。
- **守护测试**:`AnalysisServiceTest` 的「detail structural errors are sanitized locally without a repair round」与「still enters the repair round」(与 Chrome analysis-service.test.ts 同构);`render.test.ts` 的「INVALID_MODEL_OUTPUT 失败行不给纠正入口」。另注意 Kotlin `buildJsonObject` 的 put 返回旧值——`?.let { put(...) } ?: put("")` 会把真值覆盖成空串(elvis 陷阱,本条修复时踩过)。
