# 协议与数据模型参考

### 学习请求等待

等待期间 SSE 使用注释心跳，缓冲 JSON 使用前导空格。队满或等待到期为 `QUEUE_BUSY`（未提交响应时 HTTP 503）。心跳后 HTTP 200 也可能携带未派发错误：SSE 为序号 0 的 error 事件，JSON 为错误对象。客户端按 `code` 和 `dispatched` 判断，不以 HTTP 200 代表已经完成，不自动重试限流。

### 本机管理配置（V18）

`quota.savedScope` 为 TRIAL/OPEN；运行中可直接切换，不再依赖 tried。已有默认时快速替换提交 `scope=KEEP`、`overrides=KEEP`（无覆盖为 NONE），保持暂停及任务覆盖，拒绝 CLEAR。已验证直接通过 routes 发布。模型测试返回 TRIAL_CHARGED 时先查账，不要重试。overview.stats 汇总当日学习请求、积分及当前执行/等待数；调用尝试提供 outcome 和 reason，X-Status 支持 FAILED。

`/api/v1/quota.remaining` 是当天个人额度减去实际已用的有符号整数，允许为负。`reserved` 仅为兼容历史占用保留，不再预扣个人积分。个人余额 ≤ 0 时停止新请求，缓存仍可读。追问单独耗尽不会禁用普通学习。

同一 READY 权限和 CSRF 表单：非紧急停止时可在线 POST `/api/admin/v1/profiles/check` 传 id、version，返回 `{key,id,model,price,policy,epoch,maxMicros}`，model 是全局模型版本，price 是价格版本；明确同意后 POST `/api/admin/v1/profiles/trial`，参数及结果同 W04，usage 新增 cached。GET `/api/admin/v1/routes` 返回 `{version,epoch,routes:{model,core,detail,chat,correction},selected}`，version 是预算版本，与 epoch 均为字符串；selected 含路由上的去重 Profile（含已被草稿覆盖的版本）。POST 同路径传 version、epoch、confirm=ROUTE 和五个平铺版本号，默认 model 必填正整数，四个覆盖项传 0 表示继承。成功 `{saved:true}`，冲突 409 只刷新，不自动重试。仍被引用的配置停用/删除返回 409 PROFILE_IN_USE。管理请求摘要增加可空 modelVersion、priceVersion 和每次尝试的 cached（字符串或 null）。

平台授权不下发内部模型配置；用户确认第三方处理后，切换平台模型不改变设备登录。旧设备同意范围的兼容处理见下文。

`GET /api/admin/v1/profiles` 返回 `{profiles,writable}`；同路径 POST JSON（CSRF、可信来源、管理员会话为 `READY`，最多 16 KiB）含 `action,id,version`，新建或未保存探测用 `0,0`。`save` 另传 `name,provider,model,baseUrl,timeoutMs,stream,thinking,maxOutput,concurrency,currency,exchangeRate,inputPrice,cachePrice,outputPrice`，价格与汇率是十进制字符串。`enable/disable/delete` 只有公共三项。写成功返回 `{id,version,state,settings,priceVersion,verified,headerCount}`，仅名称、并发、计价变化且原验证仍有效时可继承证据，其他调用配置变更须重新验证；冲突 409。`models/probe` 另传 `baseUrl`，只 GET 上游 `/models`，返回 `{models}` 或 `{connected:true}`，502 不妨碍手填模型。保存或探测可带只写 `apiKey,headers`（对象，整组替换），同地址可省略沿用，保存换供应商或更换地址必须提交密钥，缺省头清空。仅允许公网 HTTPS 域名默认端口，禁止重定向与任意请求头。旧 `/models` 仍只管理未升级的 DeepSeek 配置。

受管密钥和每个头值均限 16–1024 个可打印 ASCII 字符（密钥无空格，头值无首尾空格），禁止放入公开字段。旧短值可读配置但保存、探测、试调和派发均拒绝沿用；先暂停，重填密钥、替换或清空旧头，再试调并重新发布。不得用填充伪造供应商要求的短值；不支持这种请求头。

## W01–W05 本机管理（仅单一 local profile）

V17 `/manage/requests`：单值可选请求头 X-Search（encodeURIComponent 编码的请求短号、用户短号、模型或供应商）、X-Task、X-Status、X-Since（1–48 小时）先筛选再分页。userRef 为脱敏用户短号；model、provider 关联当时版本。queueMs 为排队耗时，elapsedMs 为首次调用至结算，未知为 null。管理员 GET `/console` 仅跳转 `/manage`。仅 READY 的 GET `/api/admin/v1/requests`。沿用无查询串规则，单值请求头 X-Limit（1–50，默认 20）、X-Cursor（上页 next，首次省略），非法 400 INVALID_PAGE。返回 `{items,next}`，末页 next=null。按请求创建时间微秒与请求随机 UUID 的 SHA-256 倒序，滚动 48 小时，先分页请求再展开 attempts。仅显示请求号前八位、UTC 时间、客户端、任务、积分状态、试解析校验结论和尝试摘要。points 是请求 usage，held 是未结算预留；site 是各尝试当前占用总和（未认领仅计未释放预留），人民币六位小数；HELD 在途、UNKNOWN 未核对上界、ESTIMATE 已核对估算，均非供应商账单。无用量为 null，不推断为零。trialValid 仅表示服务端校验，不是启用凭证。缓存命中及预留前拒绝无记录，旧记录随既有留存清理，不另存正文或凭据。

`/api/v1/quota` 保留四种 serviceStatus，附加可空 limitReason（PERSONAL/SITE/SCOPE/CONSENT_REQUIRED/COOLDOWN）。PAUSED 下 SCOPE 仅表示试用账号不匹配；旧同意范围不匹配返回 CONSENT_REQUIRED，学习接口返回同码 403。双端兼容旧 SUPPLIER_CHANGED，保留设备登录。账号页 POST /account/consent（deviceId、accept=platform、CSRF）仅本人可确认仍有效的旧设备。管理概览 availability 取本人原因或状态。Chrome 兼容无原因旧包；请求时 503 SITE_BUDGET 为全站预留不足或预算保护，429 QUOTA_EXHAUSTED 为个人或追问额度不足，RATE_LIMITED 降低并发。流式错误按已校验的请求号前八位与时间核对，非流式错误不保证有编号。

W04 `/manage/test`：READY 同源 CSRF 表单 POST `/api/admin/v1/models/deepseek-flash/check` 空表单，只查本地与 Redis；返回 key（会话单次 UUID，重查覆盖）、maxMicros（含降级）。同前缀 `/trial` 仅收 key、confirmMicros（等于报价）、text（≤800 UTF-16 单元、1–6 句，每句 ASCII 英文字母占字母至少 60%）。200 返回 key、result、ms、usage、micros；400 输入、401/403 授权、409 冲突、429 限额、502 上游或校验失败、503 配置或预算不可用，均不自动重放。`/scope` 增加 scope=EMERGENCY 紧急全停，解除传 scope=RESET、confirm=RESET 和 epoch，仅恢复为 PAUSED。

W03 `/manage/quota`：READY 后 GET `/api/admin/v1/quota` 返回 version、epoch、points、chat（字符串）、site/used/reserved/minimum（元，六位小数）、minimumPoints、limits（六窗逗号串）、model（草稿版本）、scope、pressure、compatible、verified、tried、digest、redis。初始 version=0，site/limits=null。PUT `/quota` 精确单值字段 version、points、chat（正整数最多 16 位）、site（正数，最多 9+6 位）、limits（六个 1–9 位正整数）。POST `/scope` 暂停仅 scope=PAUSED；启用传 scope=TRIAL 或 OPEN、同值 confirm、version、epoch、model。两者均同源表单、X-CSRF-TOKEN；200 {saved:true} 后重新 GET，400 INVALID_POLICY，409 POLICY_CONFLICT 刷新核对，不重放。

`identity/ManagementApi` 独立浏览器过滤链 `/api/admin/v1`，不接受 Authorization、转发头、查询串或跨源 Origin。Host 必须精确为 127.0.0.1:本地端口，写请求必带同源 Origin、Spring 会话 CSRF（X-CSRF-TOKEN 或表单 _csrf）。管理 API 与 `/console` 经 `LocalManagement` 共用回环门、当前 GitHub 用户/绑定/账号有效性复核及 UTC 当日账本查询。仅在单一 local 环境，活跃白名单账号完成 GitHub 登录即获得绑定 Session ID 的新授权（`READY`）。输入、按键、点击等真实操作通过 `/activity` 重置空闲计时，后台轮询和切换标签页不续期。空闲满 30 分钟或自登录起满 8 小时，会话失效，须重新登录；退出立即销毁会话。生产 `/admin`、插件 OAuth 不走此链。

- READY 仅本机 18765：GET `/models` 额外返回 initialization。仅 CONFIRM_UNUSED、canInitialize=true、无历史且 `/profiles` 确认空且不可写时允许 READY 管理员确认首存。POST `/models/initialize` 仅收 X-CSRF-TOKEN 与单值 confirm=UNUSED-INSTALLATION，事务内重验并消耗许可。仅 200 `{restart:false}` 后另发正常 POST `/profiles`（含 Key）；400 确认错误，409 无法安全发放，结果未知只重读、不重放。READY 按 `/profiles` 的 writable 判断可写；CHECK_LOCAL_SETUP、CHECK_INSTALLATION、CHECK_DATABASE、RESTORE_KEYS 分别核对本机启动、部署、数据库、原密钥。缺 initialization 按旧 Java 处理，提示重启升级。
- W02 READY：GET `/models` 和 POST `/models`（version=0）、`/models/deepseek-flash/rotate`（version=当前正整数）成功均返回 200 `{provider,model,version,updatedAt,writable,canInitialize,priceVersion,inputRate,outputRate,maxInput,maxOutput}`，未保存时 0/null。费率为人民币元/百万，输入上限字节，输出 Token。写仅接受 X-CSRF-TOKEN 头及四个单值表单字段 provider=deepseek、model=deepseek-flash、version、apiKey；非法 400 INVALID_MODEL，旧版本 409 VERSION_CONFLICT，缺失或错配主密钥 503 MASTER_UNAVAILABLE。概览无旧配置而有草稿时 checks.model=DRAFT，仍不视为配置就绪。严禁请求体采集。
- GET `/session` → `{stage,nextAction,csrfToken}`：401 SIGN_IN_REQUIRED（LOGIN 或 CONFIGURE_LOGIN）、403 FORBIDDEN（LOGOUT）、200 READY（OVERVIEW，另带 grantId 标识本轮授权）。POST `/activity` 只收空表单，成功返回 200 `{stage:READY}`。POST `/login` 顶层表单跳 GitHub，回跳目标随服务端 pending 保存，成功固定回 `/manage`。登录表单 CSRF 校验失败时，仅通过回环和 Origin 检查的顶层文档导航返回 303 到固定 `/manage/#login-expired`，重新读取会话，等待手动登录，不重放 POST；其他 CSRF 拒绝仍为 403 JSON。POST `/logout` 销毁网页登录并返回 `{stage:SIGN_IN_REQUIRED}`。每次变更后重取 session。
- GET `/overview` 非 READY 仅返回阶段和对应状态码；成功返回 scope（PAUSED/TRIAL/TRIAL_UNAVAILABLE/OPEN，暂停优先；试用账号和 GitHub ID 均匹配当前管理员才是 TRIAL，否则原试用范围不可用，不转移授权）、checks（database/redis/model/policy/ledger/limits/trial）、nextAction、budget（unit=CNY，used/reserved/limit 为六位小数字符串，未设上限 null）。trial 仅当最新草稿有匹配价格的验证记录且可解密时为 VERIFIED，否则 NOT_RUN，零模型探测。数据库读失败 503 DATABASE_UNAVAILABLE，无金额；Redis 不通为 200 + UNAVAILABLE。

Chrome `OfficialStatus.state` 的 `refreshUnknown` 区别于 `offline`（检查网络后重试）和 `expired`（明确失效）。弹窗和设置提示本机缓存仍可用、联网后重新授权；弹窗查看缓存仅发送 `cacheOnly: true`。

隔离示例的官方入口限制请求体 256 KiB，超限 413，按连接来源限流返回 429，管理路径不对外。代理覆盖来源和 HTTPS 转发头，丢弃 Forwarded；应用使用 framework 解析，仅可在受控私网信任固定入口。演练内模拟 HTTPS 头，未验证 TLS。

## 官网与本机控制台

公开 GET `/`、`/sample` 和 `/site.css`；浏览器登录后 `/account` 仅按当前账号读取用量，无设备权限。独立 `/console` 只在单一 local 下接受 127.0.0.1 两端、Host 精确匹配监听端口、无转发头、无认证头或查询串、真实 GitHub 登录 subject 等于 `local-console.github-id` 且仍归当前活跃账号的会话。GET 固定跳转 `/manage`，POST 一律拒绝。暂停和启用走管理 API，拒绝过期表单；TRIAL 只绑定当前白名单管理员账号，OPEN 才清除限制。pause 可在 Redis 掉线时执行。试用范围外账号只见 PAUSED，不显示管理入口或配置；仅单一 local 尚无有效白名单时，GitHub 登录者在账号页可见首次终端配置说明，不能网页自授。启停和版本审计仅取服务器核验的操作人。生产 `/admin` 链不接受此授权。

## 登录账号服务状态

`GET /api/v1/quota` 仍需 quota.read 设备 Bearer；缺策略也返回 200，remaining/reserved/policyVersion 为 0，resetAt 为下一个 UTC 午夜。新增 serviceStatus（旧服务缺省时沿用旧逻辑）：缺配置或策略不匹配 NOT_CONFIGURED，Redis 不可达、全站或本人暂停 PAUSED，本站或本人不足最低预留 EXHAUSTED，否则 AVAILABLE。余额是本人积分，停服不清零；状态不是派发许可，实际模板大小、追问子额度、预载降级、并发与频率在请求时另判。状态查询不触发模型请求。

## 服务管理（默认拒绝）

管理链只认 HTTPS 连接器校验的客户端证书（`admin.cert-sha256` 为叶证书 DER 的小写十六进制摘要）和精确 `admin.peer`，不认转发头、Bearer 或网页登录权限。单一具名管理员 `admin.operator` 和 BCrypt `admin.password-hash` 必须显式配置。GET `/admin/login` 取表单，POST 同址提交 password，连续错误每分钟最多五次；Redis 仅持会话摘要键，独立 Secure、HttpOnly、SameSite=Strict 的 `__Host-admin` 绝对有效期 10 分钟，POST `/admin/logout` 删除。所有 POST 还需 Spring CSRF，禁止查询串。

GET `/admin/usage` 仅今日全站 used、reserved、version、budget、level。POST `/admin/accounts/{id}/disable` 禁用并撤全设备，`/admin/devices/{id}/revoke` 只撤对应 UUID，`/admin/pause` 的 level 为 OPEN、PRELOAD、ALL；`/admin/policies` 只允许将 expected 当前版本切到更大的已审核不可变 version，冲突 409，首次 expected=0 默认全停。变更成功 204，审计仅记录操作者、动作、目标 UUID 或版本及时间；审计失败同事务回滚，无正文、凭据查询接口。

## IDEA 官方授权（构建默认关闭）

IDEA 宿主调用下述网关的 core、detail、correction、chat、repair（含纠正修复），不调用 sentence-details。官方 SSE 校验同一 UUID 与从零递增的 seq（兼容向量 sequence），忽略心跳，仅 done 收尾；普通 JSON 重复回执不含 text，不得作为模型输出或触发修复。

`ProfileRepository.officialAuth` 为应用级共享实例，`OFFICIAL_ORIGIN=null` 时没有实例、设置入口或网络动作。启用仅接受固定 HTTPS 源，不跟随重定向。系统浏览器 GET `/oauth2/authorize`（idea、learning quota.read、S256），先独占 `http://127.0.0.1:<随机端口>/oauth/callback`，只收精确 Host、路径和唯一匹配 state 的单个 code。成功、取消、换代或 180 秒超时关闭。宿主 POST `/oauth2/token`，Bearer GET `/api/v1/me` 与 `/api/v1/quota`；不新增 JCEF 消息。

服务选择、账号指针及按源与账号隔离的刷新凭据走 PasswordSafe，不写 profile XML。访问凭据只驻内存。并发轮换串行，派发前先删除旧刷新凭据，丢响应须重登。登录、切换、退出增加 generation，迟到结果不能提交；退出先封锁并本地删除再 POST `/oauth2/revoke`，失败提示网页撤权，不回退自配。任务分流及按账号清缓存另由会话层接入。

## Chrome 官方授权（构建默认关闭）

`OFFICIAL_ACCOUNT` 限扩展自身顶层 `src/options/options.html`，另允许自身顶层 `src/popup/popup.html` 精确地址仅 status/login（返回去除 accountId）。login 完成或取消仅通知代次就绪，不触发页面导航、切换标签或解析。启用授权的构建从 popup 发起 START_SESSION 必带当前 generation，可选 cacheOnly:true；SW 不转发这两个字段，只读文档 ID 以 `official:cache:` 开头，重启仍只查缓存。status/partition 四键 version/requestId/type/action；login/logout/logoutClear/custom/official 必须加第五键 generation，SW 在换代前拒绝过期或切换中的命令。所有成功回包带 SW 随机 generation。partition 不联网；导入从点击选文件起固定代次，读完后开库前及操作后复核，导出和清空同样绑定显示代次。启用授权的构建拒绝无代次的旧 CLEAR_CACHE 路由。官方文件带 officialAccount，不自动迁移。`officialPreferenceOwner.v1` 与授权同写，仅含账号 ID 或 null；`officialPrefetch.v2:<账号>` 默认关，不继承旧 v1 全局同意。禁止传授权码、地址或令牌。`OFFICIAL_STATUS` 含模式、customSelected（已有自配或已明确选择）、登录态（signedOut/signedIn/offline/expired）、可选 serviceStatus、设置页可选账号 UUID、剩余积分与重置时间、撤权失败提示标志。本地清除失败回 `ERROR/AUTH_FAILED`，不再查状态；只有本地已清而远端撤权失败才标 `revokeFailed`。content 入站与回包均拒绝。`serviceMode.v1` 独立于 profile，缺省 custom；`officialGrant.v1` 仅 SW 读写（受限 local，绑定源、账号和轮换刷新凭据，退出置空）。

`learningGeneration` 在 session 层通知选项页中止传输（避免订阅携带刷新凭据的 local 事件）；`learningReady` 通知切换完成，可能晚于操作回包。选项页在读取预载前按回包代次去重，异代完成通知触发状态刷新；`retiredLearningDocuments` 在 session 层记录切换时作废的文档，防止旧端口重连。退出可清当前官方账号库；本地清除失败也必须提示网页撤权，内存封锁不跨 SW 重启。

## 官方任务 v1（生产默认关闭）

Java Gateway.Event 的序号字段为 `seq`（0 起），done.data 为空对象。Chrome 亦接受向量的 `sequence`，只拼 delta，不重复追加 done。

派发后失败保留 `code`、`retryAt` 和 `dispatched:true`，不自动重试。仅当网关回查该请求的个人账本确认为 `status='RELEASED'` 且 `usage=0` 时，SSE 的 `error.data` 或普通 JSON 错误体才追加 `billing:"RELEASED"` 和 `requestId`（UUID）。Chrome 校验请求号（SSE 须与事件外层一致）后显示「请求 #前8位… 服务响应失败，未扣积分」。旧响应、账本不可读或状态未确认时沿用原提示，不从错误码、HTTP 状态或上游用量推断是否扣积分。

`POST /api/v1/ai/{task}`，`Authorization: Bearer …`、`Idempotency-Key: UUID`，JSON 严格为 `{contract:1,templateVersion,payload}`。`Job.parse(client, route, 原始请求体)` 的 client 从认证设备取，非请求字段。大小上限 262144 UTF-8 字节，树深 ≤16、每容器 ≤1024 项；拒绝重复键、额外字段、隐式类型转换、显式 null 和版本错配。长度按 UTF-16。具体字段、示例头、SSE 及错误见 `shared-fixtures/official-ai-v1.json`。

| task | payload |
| --- | --- |
| core | sentences（1..6，句 ID 非空、最长 128、批内唯一；每句 text ≤16384，tokens 从 0 连号，start/end 半开，leadingWhitespace 与 text 必须无损重建） |
| detail / sentence-details | sentence、core、focus / focuses（后者仅 Chrome；非空去重、闭区间，可下钻到成分子区间） |
| correction | sentence、core、feedback（1..2000） |
| chat | sentence、core、可省 surroundings（before/current/after 各可省，1200/4000/800）、history（user/assistant，≤6 条合计 ≤8000）、question（1..2000） |
| repair | originalRequestId、previousRequestId、raw（完整模型原文，≤131072）；core 另传上轮 sentences、groups（失败 ID 取分组并集）；纠正另传原 correction、平铺 errors，两个请求 ID 相同 |

core 结构沿用 schema，modelProfileId 固定 `official`，不是路由参数。组数、每组或平铺错误数各 1..64，path ≤256，message 1..1024。六种任务仅在假供应商测试栈执行，无 Provider 返回 503。纠正限一次修复，详解与追问不能修复。仅 401 且 dispatched=false 允许刷新重试；上游 401 不透传。须 application/json 和 learning 设备令牌；401 未授权、403 撤权、400 UNSUPPORTED_TEMPLATE、413 INPUT_TOO_LARGE、409 幂等冲突或 INVALID_REPAIR、429 超额/限流。错误 `{code,retryAt,dispatched}`，无重试时间为 null。重复提交仅返回 JSON `{requestId,status,usage}`。

`Accept: text/event-stream` 选择 SSE，逐行 `data: {requestId,seq,type,data}`，seq 从零递增；delta 的 data 为 `{content}`，done 仅 `{}`，error 携错误对象，终态互斥。以此为准，旧向量中的 sequence 与 done.content 不用于线上编码。缓冲成功 `{requestId,text}`；探活用 SSE 注释或 JSON 前导空格，响应头已发送时须按终态对象判错，不能只看 HTTP 200。

一切定义在 `chrome-plugin/src/shared/`。**这是唯一真相**——`background` 与 `content` 互不 import,只靠这里的类型对齐。

> **页面级英文覆盖这条分支没有改任何协议**:16 条请求消息、8 条响应消息、端口推送、storage 键与 IntelliJ 桥消息全部原样——页面发现与排除全部发生在 content 侧的 `page-inventory`/`readable-dom-text` 内部,不新增 SW/JCEF 消息,也不把 DOM 元数据加进任何协议。变化只在 prompt/validator(`CORE_PROMPT_VERSION` 13、`DETAIL_PROMPT_VERSION` 7,`CORE_SCHEMA_VERSION` 3 未变)与缓存键(随提示词版本整体作废重取)。

## 1. 版本常量(`shared/versions.ts`)

| 常量                    | 当前值 | 含义                                                         | 改动影响                                               |
| ----------------------- | ------ | ------------------------------------------------------------ | ------------------------------------------------------ |
| `MESSAGE_VERSION`       | `1`    | 消息信封版本;收发两侧都校验                                  | 改了会让旧页面上残留的 content script 与新 SW 互不认账 |
| `CORE_SCHEMA_VERSION`   | `3`    | core / detail 结果的语义契约版本;**参与缓存键**              | 改了等于全量作废缓存;缓存导入也会因版本不符整体拒绝    |
| `CORE_PROMPT_VERSION`   | `21`   | core 提示词/Token 坐标版本;**参与 core / correction 缓存键** | 改了作废全部 core 缓存                                 |
| `DETAIL_PROMPT_VERSION` | `10`   | detail 提示词/focus Token 坐标版本;**参与 detail 缓存键**    | 改了作废全部详解缓存                                   |

> 缓存键**刻意不含** profile / 模型维度——换模型不该让已有译文全部作废;但**含提示词版本**,因为同一句在不同规则下会被切成不同粒度的成分,旧结果继续复用只会让新旧质量混在一屏。版本 8 彻底删除了要求输出 `COORDINATE_CLAUSE` 的残留旧指令；版本 9 强化 repair prompt 的限定词切分与逐条自检，并配套 core 至多两轮修复；版本 10 补齐从句右边界、后置介词短语和系表结构口径，并要求译文覆盖整段成分；版本 11 在分句角色前先判输入是否成句，无谓语标题/名词短语等使用唯一 `FRAGMENT_HEAD`，祈使句仍按完整分句处理；版本 12 把 `etc.` 合并为单个非标点 Token，并按可收句缩写处理；当前 `CORE_PROMPT_VERSION = 13` 面向页面级英文覆盖重写了双端规则（fragment 内嵌定语从句、arXiv 冒号长标题四段口径、VP/NP 并列对照、finite/non-finite when 对照、allow/force/let 宾语控制、零关系词定语从句、非限定补足成分整体 COMPLEMENT、PP 依附四类映射、中文释义与专名中文类型要求），并删除与黄金集 conventions 重复的旧条目。detail 修复轮同步补输出模板与完整中文角色词表，因此 `DETAIL_PROMPT_VERSION = 7` 同步提升；结果 JSON 形状未变，`CORE_SCHEMA_VERSION` 保持 `3`。

## 2. 请求消息 `RequestMessage`

共同字段:`version`、`requestId`;带页面上下文的另有 `tabId`、`documentId`。

共 19 条。「UI 门」「文档豁免」两列的含义见下一节。

| type                        | 发送方               | 额外字段                                    | SW 侧行为                                                | UI 门 | 文档豁免 |
| --------------------------- | -------------------- | ------------------------------------------- | -------------------------------------------------------- | ----- | -------- |
| `START_SESSION`             | popup / SW 自发      | `prefetchDetail?: true`                     | 注入 content script、读 profile 与预载开关、下发页面命令 | ✅    | ✅(总是) |
| `PAUSE_SESSION`             | popup                | —                                           | 转发页面 + 记状态                                        | ✅    | ✅       |
| `STOP_SESSION`              | popup(见下注)        | —                                           | 转发页面 + `scheduler.cancelDocument`                    | ✅    | ✅       |
| `GET_SESSION_STATUS`        | popup                | —                                           | 回 `activeTabs` 里的快照                                 | ❌    | ✅       |
| `REANALYZE_VISIBLE`         | popup                | —                                           | 转发页面(会话须非 stopped)                               | ✅    | ✅       |
| `SWITCH_PROFILE`            | popup                | `profileId`                                 | 设为启用 + pin 到该 tab                                  | ❌    | ✅       |
| `ANALYZE_CORE`              | content              | `sentences[]`、`bypassCache?`、`offscreen?` | 核心解析主路径                                           | ❌    | ❌       |
| `ANALYZE_DETAIL`            | content              | `sentence`、`core`、`focus`                 | 详解                                                     | ❌    | ❌       |
| `PREFETCH_SENTENCE_DETAILS` | content              | `sentence`、`core`                          | 整句预载全部成分详解                                     | ❌    | ❌       |
| `REANALYZE_WITH_FEEDBACK`   | content              | `sentence`、`core`、`feedback`              | 带用户纠正意见重解析                                     | ❌    | ❌       |
| `PARSE_SELECTION`           | 受信任 UI;或 SW 自发 | `selectionText`                             | 转发页面:解析选中文本                                    | ✅    | ❌       |
| `PARSE_CONTEXT_BLOCK`       | 受信任 UI;或 SW 自发 | —                                           | 转发页面:解析右键处的块(会话须非 stopped)                | ✅    | ❌       |
| `PARSE_HOVERED_BLOCK`       | 受信任 UI;或 SW 自发 | —                                           | 转发页面:解析鼠标悬停的块                                | ✅    | ❌       |
| `DIAGNOSE_BLOCK`            | SW 自发(右键菜单)    | `selectionText?`                            | 菜单监听器经 `sendPageCommand` 下发;`route()` 里穷尽性拒绝 | ❌    | ❌       |
| `EXPLAIN_DIAGNOSIS`         | 页面(有 tabId)       | `diagnosis`                                 | 诊断模型解释请求;回 `DIAGNOSIS_RESULT`                   | ❌    | ❌       |
| `CHAT_ASK`                  | content              | `conversationId`、`context`(含可选 `context.surroundings`)、`history[]`、`question` | 追问对话一轮提问:无缓存、无修复轮,流式推 `CHAT_STREAM`,回 `CHAT_RESULT`;SW 兜底校验 question trim 后 1..2000、history ≤6 项且总字符 ≤8000,违者 `MALFORMED_MESSAGE`,无 profile 回 `CONFIG_MISSING`(无缓存兜底),鉴权暂停直接 `AUTH_FAILED` | ❌ | ❌ |
| `TTS_SYNTHESIZE`     | content              | `text`                                      | 云端朗读合成(content 的 CloudSpeaker 发起,配置与密钥只存 SW)  | ❌    | ❌       |
| `TTS_AUDIO`        | SW → content         | `audioBase64`、`mime`                       | 云端合成的音频(base64 mp3)                                    | ❌    | ❌       |
| `TEST_PROFILE`              | options              | `profileId`                                 | 探测端点能力;**成功即解除鉴权暂停**                      | —     | —        |
| `GET_CACHE_STATS`           | options              | —                                           | 缓存统计                                                 | —     | —        |
| `CLEAR_CACHE`               | options              | —                                           | 清空三个 store                                           | —     | —        |

后三条不带 `tabId` / `documentId`,两道页面级门都不适用(表中记 `—`)。

三个 `PARSE_*` 有两条入口:SW 自己的右键菜单 / 快捷键监听器用 `sendPageCommand()` **直接** `tabs.sendMessage` 给页面(不经 `route()`);而 `route()` 里的同名分支是留给受信任 UI 调用的。`DIAGNOSE_BLOCK` 不同:合法下发方只有 SW 自己的「诊断」菜单监听器(同样走 `sendPageCommand`,**不写 `activeTabs`**,但把无账 tab 的诊断 `documentId` 记在模块级 `diagnosisDocumentIds` 里按 tab 复用——每次现生成新 id 会让 content 侧按 id 再建一个 controller + watchdog 端口且永不回收;有账时优先账上 id 并清掉记忆),`route()` 里的 case 仅为满足 `assertNever` 穷尽性——页面侧伪造的入站一律回 `MALFORMED_MESSAGE`。

`DIAGNOSE_BLOCK` 落到**页面路由**(`content-script.ts`)后是一条 fire-and-forget 分支:立即回 `ACK`(页面命令只承诺"已受理"),诊断编排异步执行——本地证据先上 `DiagnosisPanel`,再经 `EXPLAIN_DIAGNOSIS` 请求模型解释。两个配套的 content 侧守卫:①页面路由开头的入站拒绝列表(`ANALYZE_CORE` / `ANALYZE_DETAIL` / `REANALYZE_WITH_FEEDBACK` / `EXPLAIN_DIAGNOSIS` / `CHAT_ASK`)把页面伪造的 `EXPLAIN_DIAGNOSIS` / `CHAT_ASK` 拒成 `MALFORMED_MESSAGE`——这两条只有 content 自己会发;②`isRuntimeResponse()` 有 `DIAGNOSIS_RESULT` case(`isBlockDiagnosis` 查 `diagnosis` 回显,`model` 三字段 / `modelError` / `profile.model` 逐项把关),这是三层校验的第 3 层。`EXPLAIN_DIAGNOSIS` **不豁免②**:content 用 `DIAGNOSE_BLOCK` 命令里 SW 已解析出的真实 `documentId` 发请求,凭与账上一致**合规通过**;文档换代后旧 controller 攥着旧 id 再发,照旧被判 `REQUEST_CANCELLED`——这正是想要的。

> **注意 `STOP_SESSION` 的一条死路径。** `ChromeRuntimeTransport.cancelDocument()` 也会从 content 发这条消息,但该分支要求受信任 UI,所以它必然被回成 `UNSUPPORTED_PAGE`(调用处 fire-and-forget 吞掉了响应)。真正的取消依赖端口断开与 `tabs.onRemoved` / `onUpdated` 触发的 `cancelTab()`。这两个回收点在既有 `cancelDocument(documentId)` 旁都**追加**一条对 `${documentId}:chat` 的 `cancelDocument`:追问对话的调度命名空间带 `:chat` 后缀,`cancelDocument` 精确匹配够不到它,而流式是静默超时(总时长不设限),漏回收会让页面关走后的回答无限期占住全局并发槽。

> **`CHAT_ASK.context.surroundings` 的形状守卫(2026-11-28,第 1 层 `isRequestMessage` 内)**:`context = {kind: "sentence", sentence, core, surroundings?}`;`surroundings` 可选,出现即须键集 ⊆ {`before` / `current` / `after`} 且**至少一键在场**,各值为 trim 后非空、长度 ≤ 各自封顶的 string——封顶常量 `MAX_CHAT_SURROUNDING_BEFORE/CURRENT/AFTER_CHARS`(1200/4000/800)就定义在 `shared/protocol.ts` 并导出,content 计算侧 import 同一常量、不写第二处数字;IntelliJ 桥的 mirror pair 见 §IntelliJ 预览桥协议。违者整条 `MALFORMED_MESSAGE`。**截断在 content 侧完成**(`chat-surroundings.ts` 纯函数:文档序取本段 ±1,`…` U+2026 只标真截断且**计入封顶**,截断产出恒 ≤ cap),SW/服务侧只兜底把关不截断——判据与产出「length ≤ cap」逐字对齐,真机长段落不会被守卫拒收。邻段缺省不置键,`none` 占位发生在 prompt 侧而非协议层。

关键语义:

- **`offscreen`**:视口观察器带 100% `rootMargin`,一次会放出上下各一屏的段落。content 侧据视口判定并置位,SW 据此把优先级降为 `prefetch-core`。**用户显式发起的解析一律不置位。**
- **`bypassCache`**:「重新解析」用。跳过读缓存,结果照常覆盖写回。这是**请求级**标记,所以合批时按它单独分桶——混进同一条请求会波及别的块。

### 2.1 三道门,别混为一谈

`route()` 开头算出两个布尔量,加上 per-case 检查,一共是三道**互相独立**的门:

```ts
trustedExtensionUi = sender.tab === undefined
                  && sender.id === runtime.id
                  && sender.url?.startsWith(`chrome-extension://${runtime.id}/`)

trustedPageControl = trustedExtensionUi && type ∈ {START_SESSION, PAUSE_SESSION,
                     STOP_SESSION, GET_SESSION_STATUS, SWITCH_PROFILE, REANALYZE_VISIBLE}
```

| 门                | 适用范围              | 判据                                                      | 不过时              |
| ----------------- | --------------------- | --------------------------------------------------------- | ------------------- |
| **①来源门**       | 所有带 `tabId` 的消息 | `sender.tab.id === request.tabId`,或 `trustedExtensionUi` | `UNSUPPORTED_PAGE`  |
| **②文档新鲜度门** | 所有带 `tabId` 的消息 | `activeTabs` 里该 tab 的 `documentId` 与请求一致          | `REQUEST_CANCELLED` |
| **③UI 门**        | 仅 7 个 case 各自检查 | `trustedExtensionUi`                                      | `UNSUPPORTED_PAGE`  |

- 上表的 **「UI 门」列 = ③**:只有 `START_SESSION` / `PAUSE_SESSION` / `STOP_SESSION` / `REANALYZE_VISIBLE` / `PARSE_SELECTION` / `PARSE_CONTEXT_BLOCK` / `PARSE_HOVERED_BLOCK` 这 7 条有。
- 上表的 **「文档豁免」列 = 能否绕过②**:`trustedPageControl` 集合(6 条)可以豁免,`START_SESSION` 无条件豁免。
- **`GET_SESSION_STATUS` 与 `SWITCH_PROFILE` 只在②里被豁免,并没有③。** 它们在 `trustedPageControl` 集合里,但 case 体内没有 `if (!trustedExtensionUi)` 检查——两件事别搞混。

②的豁免为什么必要:popup 并不知道页面真实的 `documentId`,它一律用占位值 `popup-tab-${tabId}`。没有这条豁免,popup 的每一次启停与状态查询都会被判成过期文档。

**推论:占位 documentId 绝不能原样转发给页面。** 每一条会改会话的分支(含 `PARSE_SELECTION` / `PARSE_CONTEXT_BLOCK` / `PARSE_HOVERED_BLOCK`)都要先解析出真实 id——`activeTabs.get(tabId)?.documentId ?? request.documentId`——改写待转发的消息,并把这次手势记进 `activeTabs`。照占位值下发的话,页面路由按 `documentId` 认 controller,会为同一个标签页再建一套会话:卡片与上游调用都翻倍,而这套会话的状态中继又因与账本里的 id 不符被②拒成 `REQUEST_CANCELLED`。不记账则相反:SW 眼里这个标签页始终是 `stopped`,弹窗回落成「开始学习」,「解析此区域」与「重新解析可见段落」一律按停止态拒掉。已在跑 / 已暂停的状态要原样保留,只把 `stopped` 翻成 `running`(清零会抹掉真实计数,还会把暂停谎报成进行中)。

## 3. 响应消息 `ResponseMessage`

| type                      | 字段                                                                 | 何时出现                                        |
| ------------------------- | -------------------------------------------------------------------- | ----------------------------------------------- |
| `ACK`                     | `acknowledgedType`                                                   | 无返回值的命令                                  |
| `SESSION_STATUS`          | `status: SessionStatus`                                              | 启停 / 查询状态;**也被 content 复用为状态上报** |
| `CORE_RESULT`             | `analyses[]`、`failures[]?`、`cacheOnly?`、`error?`                  | core 解析与带反馈重解析                         |
| `DETAIL_RESULT`           | `analysis: DetailAnalysis`                                           | 详解                                            |
| `SENTENCE_DETAILS_RESULT` | `succeeded`、`failed`                                                | 整句预载                                        |
| `CACHE_STATS`             | `stats`                                                              | 缓存统计                                        |
| `PROFILE_TEST_RESULT`     | `profileId`、`success`、`latencyMs?`、`jsonSchemaSupport?`、`error?` | 测试连接                                        |
| `DIAGNOSIS_RESULT`        | `diagnosis`、`model?`、`modelError?`、`profile?`                     | 诊断解释请求的回包(诊断回显 + 模型解释或失败)   |
| `CHAT_RESULT`              | `conversationId`、`answer`                                           | 追问对话的完整回答(缓冲兜底;流式已渲染时用于校平) |
| `ERROR`                    | `error: ExtensionError`                                              | 任何失败                                        |

`CORE_RESULT` 上的 **`error` 是批级的**:鉴权失败或 profile 被暂停时,缓存命中照常返回(键与模型无关),只有未命中句由 content 按该错误标失败——换 / 修模型前译文不消失。

`failures` 是**逐句**的(2026-11-02 起):SW 侧两轮修复仍不合格或请求级失败的句子,以 `{ sentenceId, error }`(消息经 `redactProfileSecrets` 脱敏)随批下发;content 侧逐句优先采用真实原因(如 `CONJUNCTION must cover a coordinating conjunction`),未携带时才退回批级 `error` / 通用兜底文案「模型未返回此句的解析结果」。此前失败清单只留在 SW 内存里,页面排查只能看到笼统文案。

`DIAGNOSIS_RESULT` 同理**从不整包 ERROR**:模型解释只是渐进增强,页面本地采集的诊断证据(`diagnosis` 回显)始终可用,失败一律嵌在 `modelError` 里——无 profile → `CONFIG_MISSING`,profile 已被暂停(早退分支)→ `AUTH_FAILED`,模型请求失败(`ModelRequestError`)→ 原错误码(命中 `AUTH_FAILED` 时同时 `pauseProfile`),其余一切异常(含 `validateDiagnosisExplanation` 形状不符)→ `INVALID_MODEL_OUTPUT`。成功路径的 `model` 三字段逐一过 `redactProfileSecrets`,`profile` 只回 `{ model }`(不下发 profile id 或凭据指纹);`explainDiagnosis` 本身不写任何缓存。

## 4. 端口推送(不是响应)

流式分片走 content 已建立的 `syntax-learning:<documentId>` 端口,由 SW `postMessage`。**它们不经 `isRuntimeResponse` 的 switch**,content 侧用 `isCoreStreamPush` / `isDetailStreamPush` / `isChatStreamPush` 单独把关。

```ts
CoreStreamPush   = { version, type: "CORE_STREAM",   documentId, sentenceId, components[] }
DetailStreamPush = { version, type: "DETAIL_STREAM", documentId, sentenceId, focus, structures[] }
ChatStreamPush   = { version, type: "CHAT_STREAM",   documentId, conversationId, text }
```

前两者承载的都是**未经整句校验**的模型输出:只用于渲染,**不写缓存、不改相位**。`ChatStreamPush` 是追问对话回答的同类展示态文本,同样不写缓存;`text` 是「截至目前的完整回答」而非增量(调度器对可重试错误会静默重跑,追加式 delta 重试后会拼成乱序文本),面板按 `conversationId` 对账后整段重画,`CHAT_RESULT` 到达时以缓冲答案校平收尾。

content 侧的分发契约与此同宽:`RuntimeTransport.onStream` 的 handler 参数就是三种推送的联合类型(`ChromeRuntimeTransport.onStream` 直接入册,不做任何桥接断言),`SessionController.handleStreamPush` 按 `type` 三分支分发(`CHAT_STREAM` → `onChatStreamPush`,按 conversationId 转发面板)。

## 5. `SessionStatus`

| 字段                                              | 含义                                                  |
| ------------------------------------------------- | ----------------------------------------------------- |
| `state`                                           | `stopped` / `running` / `paused`                      |
| `discovered`                                      | 已发现的句数(含屏外尚未入队的)                        |
| `queued`                                          | 相位为 `queued` 的句数                                |
| `ready` / `failed` / `skipped?`                   | 各终态句数(`skipped` = 纯缓存会话未命中)              |
| `inFlight?`                                       | `requesting + validating` 的句数                      |
| `cacheOnly?`                                      | 本次会话没有可用模型,只查缓存(影响所有进度文案的措辞) |
| `detailTotal?` / `detailReady?` / `detailFailed?` | 详解预载的**成分级**计数                              |
| `profileId?`                                      | 本会话 pin 的 profile                                 |

```ts
isSessionComplete(s) =
  s.discovered > 0 && s.queued === 0 && (s.inFlight ?? 0) === 0;
```

要求 `discovered > 0` 是因为会话刚启动时 SW 先塞一个空状态占位;少了这道保护会把"还没开始"当成"已完成"。

## 6. 新增一条消息的三层同步清单

漏掉任何一层都会在真机上以离奇方式暴露。**必须同时改这三处**:

1. `shared/protocol.ts`
   - 往 `RequestMessage` / `ResponseMessage` 联合体加成员;
   - 请求消息还要在 `isRequestMessage()` 的 switch 里加 case(用 `hasOnlyKeys` 白名单字段)。
2. `background/service-worker.ts`
   - `route()` 的 switch 加分支(结尾的 `assertNever` 会在漏加时编译报错——**这是唯一自动帮你的一层**);
   - 决定它是否需要 `trustedExtensionUi` 门;
   - 返回页面的模型文本记得走脱敏。
3. `content/content-script.ts`
   - `isRuntimeResponse()` 的 switch 加 case。

> 漏第 3 层是本仓库出过的真实事故:SW 的成功响应被守卫静默替换成 `ERROR`,缓存写对了但计数全错,一直到真机验收才暴露。
>
> 若新增的是**端口推送**而非响应,第 3 层换成"在 `shared/protocol.ts` 加独立的 `isXxxPush` 守卫,并在 `ChromeRuntimeTransport.connectWatchdog()` 的监听器里接线"——`isRuntimeResponse` 对它不适用,但三处同步的要求照旧。

## 7. 数据模型(`shared/grammar.ts`)

```ts
Token         = { id, text, start, end, leadingWhitespace, punctuation }
TokenRange    = { startToken, endToken }               // 闭区间,两端都是 Token.id
CoreComponent = TokenRange & { role: GrammarRole, translation }
CoreAnalysis  = { schemaVersion, sentenceId, components[], modelProfileId }

DetailStructure = TokenRange & { role: string, explanation, translation? }
DetailAnalysis  = { sentenceId, focus, structures[], grammarPoints[], explanation, modelProfileId }
```

- `CoreComponent.role` 取自 **17 值封闭枚举**;`DetailStructure.role` 是**模型自由文本**(提示词要求中文语法术语),渲染时按中文标签查配色、英文枚举兜底、都不中则灰色。
- `DetailStructure.translation` 是**渐进增强**:缺失时标注块退回两行,不算校验错误。
- 发给模型的 Token 载荷**只有 `{id, text, punctuation?}`**——`start` / `end` / `leadingWhitespace` 是死重量(见 `prompts.ts`)。

### 17 个语法角色

第 17 个 `FRAGMENT_HEAD`(片段主体)是**唯一用于标记不构成分句输入的主体的角色**:它标记不成句的输入(标题、列表项、名词/形容词/非限定动词短语),不是分句的语法成分。

| 枚举            | 中文     |     | 枚举                  | 中文     |
| --------------- | -------- | --- | --------------------- | -------- |
| `SUBJECT`       | 主语     |     | `SUBJECT_CLAUSE`      | 主语从句 |
| `PREDICATE`     | 谓语     |     | `OBJECT_CLAUSE`       | 宾语从句 |
| `OBJECT`        | 宾语     |     | `PREDICATIVE_CLAUSE`  | 表语从句 |
| `PREDICATIVE`   | 表语     |     | `ATTRIBUTIVE_CLAUSE`  | 定语从句 |
| `ATTRIBUTE`     | 定语     |     | `ADVERBIAL_CLAUSE`    | 状语从句 |
| `ADVERBIAL`     | 状语     |     | `INDEPENDENT_ELEMENT` | 独立成分 |
| `COMPLEMENT`    | 补语     |     | `COORDINATE_CLAUSE`   | 并列分句 |
| `APPOSITIVE`    | 同位语   |     | `CONJUNCTION`         | 并列连词 |
| `FRAGMENT_HEAD` | 片段主体 |     |                       |          |

### 核心解析的覆盖率规则

`validateCoreBatch()` 强制:

1. 每个成分的 `[startToken, endToken]` 必须落在句内且两端命中真实 token;
2. 成分之间**有序、不重叠**;
3. **每个非标点 token 恰好被覆盖一次**;标点可以不被覆盖,但不得被覆盖两次;
4. 纯标点成分在双端 `validateCoreBatch` 解析角色前直接丢弃（标点允许不覆盖，省一整轮模型往返）；丢弃后若一个语义成分都不剩，则以 `must contain a non-punctuation component` 拒绝；过滤后再编号，保证双端错误 path 一致;
5. `translation` 非空、无危险文本、长度不超过 `max(500, 英文长度 × 8)`。`translation` 是**该成分自身覆盖文本的局部中文释义**,不存在句级 translation 字段——片段句(`FRAGMENT_HEAD`)同样按成分逐个给局部译文,不新增整句翻译。最终 component 还有**译文质量门**(非语法字段校验,双端逐字一致):必须至少含一个 Unicode Han 字符,且不得在 NFKC + 大小写/空白折叠后等于按 `leadingWhitespace + text` 重建的英文 span;错误文案 `"translation must include a meaningful Chinese gloss for the complete covered English span instead of echoing or only copying it"` 与 grammar 错误同轮返回、不阻断 grammar 诊断;专名保留英文 + 补中文类型(`JSON 数据格式`、`Spring AI 框架`)合法,纯专名回显拒绝;detail 的 translation 不强制(渐进增强字段);缓存读取路径重跑本门,旧缓存里的回显值按 miss 处理;共享 case 见 `shared-fixtures/translation-quality.json`;
6. 组件序列相邻且 Token 区间连续的两个 `PREDICATE` 必须合并；
7. 成分去掉标点后恰好一个 lexical word、role 不是 `CONJUNCTION`，且该词命中**保守的高把握介词白名单**时，不得独立成分，必须并入其管辖短语；`after/before/down/off/over/since/until/throughout/around/inside/outside` 等常见副词、表语或连词兼类词不收；
8. `COORDINATE_CLAUSE` **出现即非法(≥1 个)**——该角色已废弃，并列句一律按同层成分平铺、FANBOYS 单独标 `CONJUNCTION`（`CORE_PROMPT_VERSION` 8 起提示词同步禁用）；
9. `CONJUNCTION` 的 lexical words 必须至少含一个 FANBOYS(`for/and/nor/but/or/yet/so`)；可以同时含其他词，并非只能含 FANBOYS。`ADVERBIAL` / `ATTRIBUTE` 以保守的从属连词门开头时必须改标从句角色：无条件词表 `{although, whereas, unless, lest, whilst}`，`because` 仅第二实词不是 `of` 时命中，`though` 仅成分至少含两个实词时命中；`Because of ...` 与句尾单词 `though` 放行。
10. `PREDICATE` 的**首个 lexical word** 不得是限定词、主格人称代词或 `that`——动词组不可能以它们开头，命中即说明主语被吞进了谓语；
11. `PREDICATE` 的**非首位 lexical words** 不得含限定词（`the/a/an/this/these/those/my/your/his/her/its/our/their`）——限定词是名词短语的左边界，出现在动词组内部说明宾语/表语/补语被吞了进来。`that` 刻意不在这一条里，它更常作宾语从句引导词；
12. `COORDINATE_CLAUSE` 的首个 lexical word 是从属连词（`because/although/as/if/when/while/since/until/that/…`）且整句**没有** `CONJUNCTION` 成分时非法——从属连词引导的是从句，不是并列分句。有 `CONJUNCTION` 时放行，因为 `Because A, B, and C` 里第一个并列分句本来就以从属连词开头；
13. 单个成分覆盖了句子**全部**非标点 token 且句子实词数 ≥ 4 时通常非法——那等于没有划分，卡片会退化成一整块译文。片段语义角色 `{FRAGMENT_HEAD, INDEPENDENT_ELEMENT, APPOSITIVE}` 在实词数不超过 `MAX_WHOLE_SENTENCE_FRAGMENT_LEXICAL_TOKENS = 10` 时豁免；超过 10 仍非法并要求拆成片段主体与修饰语。10 是真实标题挑战集审阅后的启发式上限，不是语法定律。短完整句整体误标 `FRAGMENT_HEAD` 仍刻意不靠词表拦截。
14. （历史判据,已被第 8 条覆盖)曾要求「出现 2 个以上 `COORDINATE_CLAUSE` 时,整句必须另有一个 `CONJUNCTION` 成分或一个 `;` token」;`COORDINATE_CLAUSE` 废弃后任何数量都直接非法,这条不再单独执行。
15. 五类从句角色（`SUBJECT_CLAUSE` / `OBJECT_CLAUSE` / `PREDICATIVE_CLAUSE` / `ATTRIBUTIVE_CLAUSE` / `ADVERBIAL_CLAUSE`）的成分不得只有 1 个 lexical word——从句至少是引导词 + 谓语，或主语 + 谓语。`SUBJECT_CLAUSE_INTRODUCERS = 15` 固定闭集 `{that, whether, what, whatever, which, whichever, who, whoever, whom, whomever, whose, how, why, when, where}`；主语从句首词不命中时拒绝，刻意不收 `if` / `however`。实测线上把 `that` 单独标成 `ATTRIBUTIVE_CLAUSE`、把 `developers` 标成 `SUBJECT_CLAUSE`，从句剩下的部分平铺到主句层，页面上出现两个同级"谓语"，引导词底下还挂着整个从句的译文。
16. `ATTRIBUTIVE_CLAUSE` 的**下一个成分**不得是 `OBJECT` / `PREDICATIVE`——定语从句修饰的名词在从句之前，所以紧跟在从句后面的宾语/表语一定是从句自己的（实测 `that will reach` + `about $650 billion`）。`COMPLEMENT` 刻意豁免：宾补结构 `We consider the movie that she directed a masterpiece.` 中补语合法跟在宾语定从之后；主句谓语与主句状语跟在从句后面也合法。
17. **非从句角色**成分的最后一个 lexical word 不得命中「几乎不可能在短语内悬垂」的介词表（`of/into/onto/upon/within/among/between/despite/during/toward/towards`）——命中通常说明介词的宾语被切了出去（实测 `near the frontier of` + 宾语从句）。五类从句角色豁免：从句内部 `what dreams are made of`、`the range the value stays within` 可合法以悬垂介词收尾；短语角色仍拒绝。`for`/`with`/`at`/`from`/`to` 刻意不收白名单。这一条与第 7 条互补，第 7 条只管「整个成分就是一个介词」。
18. `FRAGMENT_HEAD` **至多一个**——非分句片段的主体只有一个,两个说明模型把一个片段当多句切;
19. `FRAGMENT_HEAD` 存在时,整句不得再出现 `FRAGMENT_FORBIDDEN_ROLES` 列举的分句级角色（`SUBJECT` / `PREDICATE` / `OBJECT` / `PREDICATIVE` / `COMPLEMENT`、`SUBJECT_CLAUSE` / `OBJECT_CLAUSE` / `PREDICATIVE_CLAUSE` / `ADVERBIAL_CLAUSE` 四类从句、`COORDINATE_CLAUSE`）——唯一例外是完整 `ATTRIBUTIVE_CLAUSE` 可紧跟片段主体（fragment-relative）；成句与否是二值判定,其余混标说明模型在给不成句的输入虚构主谓宾。黄金集对应句 `page-zero-relative` 同时钉住非限定补足成分口径：`is steered to produce text` 里 `to produce text` 是一个 `COMPLEMENT`（不定式与其宾语同成分），不把 `text` 拆成同级 `OBJECT`。错误文案显式列出仍禁止的角色。
20. 名词性角色 `{SUBJECT, OBJECT, PREDICATIVE, COMPLEMENT, ATTRIBUTE, APPOSITIVE}` 的 component 若在非首位 lexical word 出现 `of`，说明它吞入了按项目口径必须单列的后置介词短语：在 `of` 前截止，保留中心名词原角色，并把从 `of` 到其宾语标为独立 `ATTRIBUTE`。从句、`ADVERBIAL` 与本来就以 `of` 开头的 `ATTRIBUTE` 不检查，放行 `because of ...`、`what dreams are made of` 和正确的 `of applications` 定语。

第 6–20 条按历史编号共十五项；第 14 条已被第 8 条的废弃门整体覆盖，仅作历史说明保留，而第 9、15 项现在各含两条独立判据（V6 从属连词短语角色门、V7 主语从句引导词门），所以当前共有**十六条 TS/Kotlin validator 逐条同步的代码判据**；第 12 条在废弃门之外仍会作为补充错误独立触发。它们不是 prompt 中一般语言学要求的完整实现。都只看「成分序列 + Token 文本」，不需要句法分析器；词表刻意保守（`then` 是副词不算从属连词，祈使句串的第三个分句就以它开头；缺主语本身不判，祈使句本来就没有主语，`First, install the CLI.` 这类副词开头的祈使句更常见）。**「输入是否成句」同样只用第 18 / 19 两条数量与互斥硬门约束,validator 刻意不试图用词表判定片段缺少限定谓语**——词形兼类(祈使句、`Building apps` 这类动名词短语)会大面积误拒;模型该用而没用 `FRAGMENT_HEAD` 由提示词 completeness-first 规则、黄金集口径与真模型评测约束。grammar 诊断只要求所有 component 都有可用 range/role/translation、区间句内、有序不重叠且非纯标点；unknown field、translation too long、sentenceId 等非结构错误不阻止同轮 grammar 诊断。校验错误文案会被 repair prompt 原样引用，因此两端不仅判据要一致，英文文案也要一致；否则同一个模型输出会得到不同修复指令与缓存结果。

`shared-fixtures/validator-messages.json` 以 schema v1 保存固定句子、原始 core JSON、显式 `accepted` 与 TS 生产 validator 得出的完整有序 errors；TS/Kotlin 测试均只读消费，并用各自生产 tokenizer 重建 Token。`coveredMessageSubstrings` 与 cases 实际错误并集双向闭合，确保覆盖声明不虚报、实际错误不漏报。纯标点成分已由显式 accepted/rejected 两类 case 双端对齐；当前 fixture 只排除前一个 `PREDICATE` 仅含单个助动词/情态动词的相邻谓语，以及负数或 `0.0` Token 区间。

## 8. 错误码(`shared/errors.ts`)

| code                     | 可重试   | 典型来源                                                | 用户可见处理                                               |
| ------------------------ | -------- | ------------------------------------------------------- | ---------------------------------------------------------- |
| `CONFIG_MISSING`         | ✗        | 没有可用 profile                                        | 引导去选项页                                               |
| `HOST_PERMISSION_DENIED` | ✗        | 用户拒绝了 host 权限                                    | 提示重新授权                                               |
| `AUTH_FAILED`            | ✗        | HTTP 401/403                                            | **暂停该 profile**;403 额外提示 Ollama 的 `OLLAMA_ORIGINS` |
| `MODEL_NOT_FOUND`        | ✗        | HTTP 404,或 400 且响应体含 "model not exist"(DeepSeek)  | 提示检查 model 名                                          |
| `RATE_LIMITED`           | ✓        | HTTP 429                                                | 按 `Retry-After` 透明重试                                  |
| `NETWORK_ERROR`          | 5xx 时 ✓ | 其它 HTTP 错误 / fetch 失败 / 消息通道中断              | 重试或提示检查网络                                         |
| `REQUEST_TIMEOUT`        | ✓        | 超过 `profile.timeoutMs`                                | 重试                                                       |
| `INVALID_MODEL_OUTPUT`   | ✗        | 非法 JSON(截断抢救也救不回)、或 core 两轮修复后仍不合格 | 标红该句 + 重试按钮                                        |
| `MALFORMED_MESSAGE`      | ✗        | 消息不合协议(扩展内部消息形状不对/不受支持)             | 静默丢弃;与模型输出无关,不要引向「换模型」                 |
| `UNSUPPORTED_PAGE`       | ✗        | 发送方与目标 tab 不符                                   | —                                                          |
| `UNSAFE_CONTENT_BLOCK`   | ✗        | 无会话时用右键菜单 / 悬停未命中段落                     | 页面内胶囊提示                                             |
| `SENTENCE_TOO_LONG`      | ✗        | 句子超 2000 规范化字符,或超调度器上限                   | 标红该句                                                   |
| `REQUEST_CANCELLED`      | ✗        | 会话停止 / 文档换代 / 显式 abort                        | 静默                                                       |
| `NO_CACHE`               | ✗        | 纯缓存模式下该成分没有缓存详解                          | 面板给中文引导语,**不带错误码前缀**                        |

## 9. 缓存键

```
core 键        = SHA-256(["core", 规范化句文本, CORE_SCHEMA_VERSION, CORE_PROMPT_VERSION, null])
detail 键      = SHA-256(["core", 规范化句文本, CORE_SCHEMA_VERSION, DETAIL_PROMPT_VERSION, [focus.start, focus.end]])
correction 键  = SHA-256(["correction", …同上(用 CORE_PROMPT_VERSION)…, pageUrl, sentenceInstanceId, feedback])
```

规范化 = `text.trim().replace(/\s+/gu, " ")`。

- **detail 与 core 共用同一个工厂**,只多一个 focus 维度——所以**预载路径与点击路径天然同键**。
- 提示词版本进键,且 core / detail **各传自己那条**:两条提示词各自演进,改 core 规则不该作废已有详解。少了这一维,改提示词等于把旧粒度的成分永久钉在缓存里,新旧质量混着显示。
- correction 绑定页面实例与反馈文本,跨人不可命中,因此**不参与导入导出**。

## 10. 存储清单

### `chrome.storage.local`(SW 启动时设为 `TRUSTED_CONTEXTS`,content script 读不到)

| 键                   | 内容                                               |
| -------------------- | -------------------------------------------------- |
| `profiles.v1`        | `ModelProfile[]`                                   |
| `activeProfileId.v1` | 当前启用的 profile id                              |
| `cacheLimitMb.v1`    | 缓存上限,只接受 10/50/100/200,默认 50              |
| `prefetchDetail.v1`  | 预载详解开关,默认关(非 `true` 一律按 false)        |
| `streamRendering.v1` | 流式渲染开关,**默认开**(只有显式存过 `false` 才关) |

### `chrome.storage.session`(标签页关闭即清)

| 键              | 内容                                                       |
| --------------- | ---------------------------------------------------------- |
| `activeTabs.v1` | `[tabId, {documentId, status}][]`,用来熬过 SW 的 30 秒回收 |

### IndexedDB `english-syntax-learning-v1`(version 2)

三个 object store:`core` / `detail` / `correction`,`keyPath: "key"`,各带 `lastAccessedAt` 索引。

记录形状:`{ key, profileId, value, createdAt, lastAccessedAt, estimatedBytes }`。
每次 `get` 会顺手刷新 `lastAccessedAt`;每次 `put` 后执行一次全库 LRU 淘汰到 `limitBytes` 以内。

### `ModelProfile`(`background/config-repository.ts`)

```ts
{
  id, name, baseUrl, apiKey, model,
  headers: Record<string, string>,     // 禁用 authorization/host/content-length/origin/x-syntax-request-id
  timeoutMs,                            // 5_000 ~ 120_000
  jsonSchemaSupport: "unknown" | "supported" | "unsupported",
  streamSupport?: "unsupported",        // 只持久化否定态
  reasoningControl?: "unsupported",     // 只持久化否定态
  disableReasoning?: true,              // 已废弃,仅为兼容旧 profile 保留,不再影响请求
}
```

`PublicModelProfile` = 去掉 `apiKey` 与 `headers`,给 popup / options 列表用。

## IntelliJ 预览桥协议(JCEF)

Chrome 端协议(SW↔content)之外,IntelliJ 端定义 JCEF 页面↔Kotlin 的独立协议,两侧镜像实现(`BridgeProtocol.kt` / `web/bridge.ts`):

- **JS→Kotlin**:`PREVIEW_READY`、`VISIBLE_BLOCKS`(≤2000 块,每块 ≤20,000 字符)、`DETAIL_REQUEST`(focus 非负闭区间)、`RETRY_SENTENCE`、`PREVIEW_RENDERED`(官方预览整体重渲染,带 previewId/generation,四键白名单)、`PARSE_BLOCK`(显式手势按段解析)、`CHAT_ASK`(追问对话一轮提问,防伪造门见下条)、`FEEDBACK_REQUEST`(纠正反馈,防伪造门见下条)、`TTS_SPEAK`/`TTS_STOP`(朗读,门与 feedback 同款)。Kotlin→JS 方向新增 `TTS_ERROR`(previewId/generation/sentenceId/message):朗读失败复位按钮并经状态浮层明示原因(如 Linux 未安装语音命令)。
- **`PARSE_BLOCK`**:六键白名单 `version` / `type` / `previewId` / `generation` / `blockId` / `text`,`blockId` 非空、`text` 长度受 `MAX_BLOCK_TEXT`(20,000)限制。由 `PreviewSessionConnector` 的 `when` 派发到 `PreviewSession.parseExplicitBlock(blockId, text)`。**与 `VISIBLE_BLOCKS` 刻意分开**:后者是自动扫描的批量上报(进 120ms 合批窗口、`PAUSED` 时进 `pausedBlocks` 等 resume);前者是用户手势——单块直派不合批、`offscreen = false` 拿 `ACTIVE_VISIBLE_CORE` 最高可见优先级、`allowPaused = true` 穿透暂停、会话 `STOPPED` 时置 `RUNNING` 轻量启动(不触发全文扫描)。两者共用 `registerFresh`,已出结果的句子照旧被过滤掉,所以对同一段连按快捷键不会重复请求。`bypassCache` 不置位:按段解析要的是"翻这一段",不是"重新翻这一段"。
- **`CHAT_ASK`**(追问对话):九键白名单 `version` / `type` / `previewId` / `generation` / `conversationId` / `sentenceId` / `history` / `question` / `surroundings`;history 每项只许 `{role, content}`(role ∈ user/assistant、content 非纯空白),question 在门里 trim 后须 1..`MAX_CHAT_QUESTION_CHARACTERS`(2000)。**`surroundings` 门**(2026-11-28,与 Chrome 端 `context.surroundings` 形状守卫及 `web/bridge.ts` parse 的 surroundings 分支镜像):键可缺(缺 = 无上下文,合法;空对象零键同样拒收),在场则须为对象、键集 ⊆ {`before` / `current` / `after`} 且**至少一键在场**,各在场值为 trim 后非空、长度 ≤ 对应封顶 `MAX_CHAT_SURROUNDING_BEFORE/CURRENT/AFTER_CHARS`(1200/4000/800,`…` 截断标记计入、按裸长度判)的 string——键在场但解析被拒则整条拒收。值**原样透传不 trim**:surroundings 是 web 侧算好的已封顶文本,question 在门里 trim 的做法刻意不复制(机器输出只校验,用户输入才规范化)。**防伪造门只有桥这一层**:Chrome 版由 content 路由管形状、SW 管数量,两层分工;IntelliJ 的 JCEF 页面可以直接 post,形状与数量/长度上限(history ≤ `MAX_CHAT_HISTORY_TURNS`(6) 项、累计 ≤ `MAX_CHAT_HISTORY_CHARACTERS`(8000) 字符)合并进 `parseChatAsk` 一次判完。trim/空白判断走**与 JS `.trim()` 逐字符一致的显式空白类**(`trimJsWhitespace`,与 Segmenter 共用同一字符集)——JVM 的 `String.trim` 会多剥 U+001C–U+001F、漏剥 U+FEFF,桥是两端一致的门,「什么算空白」必须与 `web/bridge.ts` 同答案。由 `PreviewSessionConnector` 派发到 `PreviewSession.launchChatAsk`:**句子与已核实 core 不过桥**(句原文与已核实 core 都不随消息携带,Kotlin 侧从 `SentenceRecord` 重建,防伪造面不扩大),**段落上下文原文带封顶过桥**(web 侧按文档序取本段 ±1 并在发送前封顶,桥门只校验不截断);connector 在此把桥类型 `PageMessage.ChatAsk.ChatSurroundings` 映射成 model `ChatSurroundings` 穿参(桥类型守门、model 类型进提示词,沿用 `ChatTurn` 分层先例)。记录/core 缺失(「原句已失效」)或无 profile 都回 `CHAT_ERROR` 明示——**刻意不设 STOPPED 静默门**,面板在 stop/RESTORE_ALL 后仍然开着,静默丢弃会把输入框永久卡在禁用态。
- **`FEEDBACK_REQUEST`**(纠正反馈):六键白名单 `version` / `type` / `previewId` / `generation` / `sentenceId` / `feedback`,sentenceId 非空,feedback 在门里 `trimJsWhitespace` 后须 1..`MAX_FEEDBACK_CHARACTERS`(2000,与 `CHAT_ASK` question 同值同款)。由 `PreviewSessionConnector` 派发到 `PreviewSession.launchFeedback`:与 `CHAT_ASK` 同款**刻意不设 STOPPED 静默门**——内联纠正输入行在 stop 后仍开着,静默丢弃会把提交按钮永久卡在禁用态;记录/core 缺失、无 profile、profile 被鉴权暂停都用 `FEEDBACK_ERROR` 明示。纠正是 core 分析的**替换**,成功结果**复用 `CORE_RESULT`**(blockId = 句所在块,不新增结果消息),经 `applyOutcome` 落账(record.core 更新 + READY 相位 + SESSION_STATE);**失败绝不自发 `CORE_ERROR`**——那会把句卡片打成失败行、抹掉仍在 Kotlin 侧的已核实划分,错误只回 `FEEDBACK_ERROR` 由输入行就地显示(message 按 F1 口径:INVALID_MODEL_OUTPUT 带真实脱敏 summary)。
- **Kotlin→JS**:`SESSION_STATE`、`CORE_STREAM`、`CORE_RESULT`、`CORE_ERROR`、`DETAIL_STREAM`、`DETAIL_RESULT`、`RESTORE_ALL`、`CHAT_STREAM`、`CHAT_RESULT`、`CHAT_ERROR`、`FEEDBACK_ERROR`。`CORE_STREAM`/`CORE_RESULT`/`CORE_ERROR` 都必带 `blockId` 与精简 `tokensJson`；JS 侧靠 `blockId` **惰性注册句子**，靠 Token 的 `text` / `leadingWhitespace` / `punctuation` 恢复模型未覆盖的破折号、逗号和句末标点。`CORE_ERROR.tokensJson` 不是可选兜底：没有任何流式分片时，失败卡也必须从它重建准确原句。`DETAIL_*` 不带 blockId(句子在详解前必已注册)。
- **`SESSION_STATE` 的 `cacheOnly` 终态**:无 profile 的纯缓存查询(整个 dispatch 回落 `lookupCore`)以 `state="cacheOnly"` 收尾,计数必须取**会话累计**(`counts.ready/discovered/failed`,与 `applyOutcome` 同口径)——此前发的是本批计数,多批会话下 web 侧拿不到全量 ready/discovered,「缓存命中 x/y 句」的 y 永远不对。miss 句保持原文(置 STALE、不计 failed,对齐 Chrome 纯缓存会话的 skipped 语义),因此 web 浮层对 `cacheOnly` 走专属「✓ 缓存命中 x/y 句」分支,绕过通用 `ready + failed >= discovered` 的 allSettled 公式(该公式在 miss 不计 failed 时永不满足,浮层会卡死)。`FEEDBACK_ERROR` 与 `CHAT_ERROR` 同形(sentenceId + message,无 code 字段),由内联纠正输入行按 sentenceId 关联到唯一打开的行。
- **`CHAT_*` 三件套**:都必带 `generation` 与 `conversationId`——generation 等值门(`parseHostMessage` 顶部)之外,面板按 conversationId **二次把关**,换句重开会话/换代后旧会话的迟到流、结果与错误全部静默丢弃。`CHAT_STREAM.text` 与 `CHAT_RESULT.answer` 都是**截至目前的完整回答**而非增量(调度器对可重试错误会静默重跑,追加式 delta 重试后会拼成乱序文本),面板整段重画、`CHAT_RESULT` 到达时以缓冲答案校平;流式分片与收尾答案都在服务边界过 `redactSecrets`(与 Chrome 端 `CHAT_STREAM`/`CHAT_RESULT` 脱敏同款)。`CHAT_ERROR.message` 形如「`<错误码名>：<脱敏详情>`」(全角冒号;无 code 字段——ErrorCode 枚举被双端 contracts 钉死不加值,错误码只作人类可读前缀,兜底 `NETWORK_ERROR`),`REQUEST_CANCELLED` 前缀由面板渲染为中性提示而非红色错误。
- 公共字段:`version=1`、`previewId`、`generation`;句子消息再加 `sentenceId`,`CHAT_*` 再加 `conversationId`。
- **键白名单**:每类型一组允许键,多余键整体拒绝;`apiKey`/`headers`/`baseUrl` 永远禁止。JS 侧对 Kotlin 回调复检 generation,旧代次丢弃。
- **新增一条页面消息要同步五处,缺一不可**:① `bridge/BridgeProtocol.kt` 的 `PageMessage` 成员;② 同文件 `parsePageMessage` 的分支(键白名单);③ `session/PreviewSessionConnector` 里 `when (message)` 的分支;④ `BridgeProtocolTest`;⑤ **`resources/web/bridge.ts` 的联合类型 + `PAGE_KEYS_BY_TYPE` + `parsePageMessage` 分支(含 `bridge.test.ts`)**。第⑤处运行时并不生效——`bootstrap-entry.ts` 直接构造消息 `postToHost`,不经它校验——所以漏了**不会有任何测试变红**,Kotlin 侧全绿、功能也正常,代价是两侧白名单就此分叉、后来人照抄的是残缺样板。`PARSE_BLOCK` 就是这么漏掉的,实现到一半才发现(见 [invariants.md](./invariants.md))。
- **Kotlin → JS 的全局入口**(不走消息信封,由 `executeJavaScript` 直接调,参数一律 JSON 序列化,绝不拼接模型文本):

| 全局入口                                                     | 何时调                        | 说明                                                                                                                                                 |
| ------------------------------------------------------------ | ----------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| `__englishSyntaxInitialize(previewId, generation, autoScan)` | 注入末尾 / requestScan / 换代 | 第三参数决定 `rescan()` 要不要上报 `VISIBLE_BLOCKS`(手动模式只注册不上报);JS 侧默认 `true` 只为兼容既有调用方,Kotlin 侧总是显式下发 `panel.autoScan` |
| `__englishSyntaxReload(offset)`                              | 重新载入                      | 停可见性观察 + 重扫,再恢复滚动位置                                                                                                                   |
| `__englishSyntaxScrollTo(offset, smooth)`                    | 滚动同步                      | 官方预览滚动联动                                                                                                                                     |
| `__englishSyntaxMessage(json)`                               | 每条 Kotlin→JS 消息           | 唯一的 host 消息入口,内部走 `parseHostMessage`                                                                                                       |
| `__englishSyntaxSetTheme(isDark)`                            | 注入时与主题变化              | 供 `roles.ts` 选色板                                                                                                                                 |
| `__englishSyntaxParseHoveredBlock(target?)`                  | 快捷键按段解析                | 省略 `target` 时查 `:is(:hover)` 取最深元素(Kotlin 就是这么调的;裸 `:hover` 在 quirks 页面恒为空集);定位成功即回传 `PARSE_BLOCK`                     |
| `__englishSyntaxSetHotkey(descriptor)`                       | 注入时(读 keymap 之后)        | 下发页面兼底 keydown 的键位判据;**传 `null` 表示关掉兼底监听**(keymap 里没有可下发的单段字母数字绑定)                                                |

## 2026-09-15 复杂句划分输入的协议影响

外部消息结构未变化,`MESSAGE_VERSION` 与 `CORE_SCHEMA_VERSION` 不升。内部 Token 坐标变化:`GWTC-5.0`/`II.2.1`/`spring.ai.tool` 等点分标识符现在各是一个 Token;两端 tokenizer 正则与优先级一致(URL/邮箱→缩写→点分标识符→数字→普通词→单字符)。因为 core span 与 detail focus 都按 Token ID 定位,缓存版本同步为 core prompt 16 / detail prompt 9。`CORE_STREAM` 与 request/response 字段不变。
