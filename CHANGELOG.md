# 更新日志

版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## 未发布 — 官方 AI 隔离验收

- 增加本地一次性部署、默认拒绝派发、示例反代回滚及加密恢复删除重放检查；补充双模式隐私草案。官方入口未开放，不代表已完成真实客户端、供应商或生产验收。

## 1.9.0 — 2026-11-28

追问对话的四块拼图一次补齐,悬停快捷键同步升级:气泡正确渲染模型 markdown、关闭后同句重开恢复聊过的内容、模型上下文从单句升到整段(前后各带一段)、悬停解析快捷键(Alt+T)升级为「译文/原文」开关循环。双端(Chrome 扩展 / IDEA 预览)对等,缓存与调度语义零变化。

### 双端新增

- **追问对话气泡渲染受限 markdown**:模型回答默认带 markdown 标记(粗体/列表/标题/代码块),此前纯文本显示会满屏 `**` 与符号。现在 assistant 气泡(流式逐片、落定答案、重开恢复的历史轮)经双端平行实现的 `chat-markdown.ts` 渲染成真实排版:分段、标题(紧凑样式)、有序/无序列表、围栏代码块、引用、粗体、斜体(三星为斜体套粗体)、行内代码、段内换行;链接、嵌套列表、表格原样显示。**安全不变量**:只经 `createElement`/`textContent` 构造节点、绝无 innerHTML,模型输出的原始 HTML 天然变字面文本(XSS 面与此前纯文本持平);user/错误气泡保持纯文本;`ChatTurn` 历史与协议存原始文本,渲染纯在显示层。提示词、协议、缓存、contracts 零改动(chat 本无缓存)。IDEA 预览侧亮/暗两套样式齐备(暗色含字色显式覆盖,避免浅色 `#111` 落在深底上不可读)。

追问对话的模型上下文从「本句」升到「段」(2026-11-28 拍板):本句所在段整段 + 前后各一段的**原文**注入 chat prompt——指代(this/it/they)、省略、跨句衔接的先行词常常落在别的句子里,上下文钉死单句时这类追问回答不准。邻段只作参考(指令钉死「答案只谈本句」,不做成分分析、不翻译上下文段落)。双端同构落地(prompt 五段骨架逐字节一致、封顶常量五处同值),会话、缓存、调度与流式语义零变化(chat 本就无缓存;协议面唯一变化:新增可选 surroundings 字段与桥白名单 8→9 键)。

- **段落级上下文(Chrome `CHAT_ASK.context.surroundings` / IntelliJ 桥 `CHAT_ASK.surroundings`)**:`askChat` 按 `compareDocumentPosition` 的**文档序**取本段 ±1——刻意不用 Map 插入序,「轻量→全量升级」(悬停块先注册)与突变刷新(失效块删后重插尾部)都会让插入序错位、静默喂错「上一段」;轻量会话(选中/悬停冷启动)首次追问做一次性只读扫描取清单(不注册块、不观察视口、不触发解析,换代作废)。邻段原文带封顶过 SW/桥,**服务侧只校验不截断**;IntelliJ 的句子与已核实 core 仍不过桥(Kotlin 从 `SentenceRecord` 重建,防伪造面不扩大),connector 把桥类型 `ChatSurroundings` 映射成 model 类型穿参进提示词(沿用 `ChatTurn` 的桥/模型分层先例)。
- **封顶与截断**:before 1200(保尾)/ current 4000(句锚窗口,锚句起点优先)/ after 800(保头);`…` 截断标记(U+2026)**计入封顶**——截断产出恒 ≤ cap,与 SW 守卫/IntelliJ 桥门「length ≤ cap」判据一致,真机长段落不会被 `MALFORMED_MESSAGE` 拒收/整条拒收。常量五处同值:Chrome `shared/protocol.ts`(单一来源,content 侧 import)、IntelliJ web `bridge.ts` 与 Kotlin `BridgeProtocol.kt` 各自镜像、加上 IntelliJ web `chat-surroundings.ts` import `bridge.ts` 常量(计算侧消费,不在提示词侧)。
- **协议与 prompt**:Chrome `ChatContext` 增可选 `surroundings`、IntelliJ 桥 `CHAT_ASK` 升**九键白名单**(键可缺,在场则须对象、键集 ⊆ before/current/after 且至少一键、各值 trim 后非空、≤ 各自封顶,违者整条拒收;值**原样透传不 trim**——机器输出只校验,用户输入才规范化);chat prompt 升为**五段**结构,`Surrounding context` 段骨架逐字固定(缺省占位 `none`),双端逐字节一致由两端提示词测试的**镜像字面断言**长期钉住(Chrome `prompts.test.ts` / IntelliJ `PromptsTest` 各自逐字断言同组字符串;开发期临时对拍 fixture 已移除),上下文原文**直排**、不走 `serialize`(无需 Token 定位,紧凑直文已是最省)。
- **IntelliJ 端到端钉子**:`PageMessageWiringTest` 从真实桥 JSON(CHAT_ASK 带 `surroundings`)断言服务层 `chat` 收到**逐字段等值**的模型 `ChatSurroundings`——桥门、connector 映射、session/服务穿参任何一环断开或漂移(换位/丢键/换类型)都会红。

### 功能:悬停解析快捷键(Alt+T)升级为开关循环

翻译完的段落,鼠标停在上面再按一次就恢复英文原文,再按一次卡片按既有译文回来(不重新调模型)。双端对等,协议、SW、Kotlin 桥零改动。

- **开关循环**:解析完成后鼠标停在卡片(或已隐藏原文)上再按 = 恢复原文;卡片被收起后再按 = 重显卡片——句子相位、块记录、缓存全部不动,重显不发新请求。卡片是否在页上就是开关状态,没有新状态字段。
- **只有悬停快捷键获得开关语义**:选区解析与右键「解析此区域」维持「该段已解析」提示。
- 解析进行中再按:提示「该段正在解析中…」,不做取消;开关动作与首次按键共用 400ms 去抖,窗口内的连按静默忽略,防止翻译/原文来回闪。

#### 端点行为

- **Chrome**:整块纯缓存未命中(skipped,卡片从未上页)不参与开关,维持「该段已解析」提示;失败行随卡片一起收起、重显后「重新解析」按钮照旧可用;关卡时追问面板若锚定该块的句子,随停停靠收走。
- **IntelliJ**:renderer 新增单块 `restoreBlock`/`repaintBlock` 与句子→块查询;重显路径绝不走 `registerBlock`(会丢句子映射,卡片虽回却点不动);关卡同步复位「有卡片」基线,避免删卡被误判成官方重渲染而触发换代重扫(那会让「开」退化成重新下发、追问停靠被清);追问面板仅当其锚定句属于被关的块时随停停靠收走,锚定别的块不受牵连;纠错行与详解状态按块收,别的块卡片不动。

### 双端修复

- **追问对话重开恢复**(真机反馈:面板关闭后再点开,聊过的内容不见了——原设计「对话不持久化:面板关闭即丢」按新裁决改为按句恢复):点「关闭」或换句追问后,同句再点「问」,气泡与历史原样回来(每端内存内按句停靠,最近 8 句,随会话停止/换代清空)。conversationId 每次打开重新生成——恢复的是对话内容而不是会话 id,关闭前在飞的一轮答案不会窜进重开后的新问题里。面板头部新增**「新对话」按钮**:同一句想重新开始时显式丢弃当前对话(换新会话、清空历史);重开恢复上线后「再点一次问」不再重置,重置入口由该按钮承担。
- **强调标记按星号游程配对**:两侧带空格的 `** 空格 **`、残缺组合 `***重要**` 此前会被单星扫描吞标记配出畸形 `<em>`,现整段字面;`***重要***` 正确渲染为斜体套粗体(与 CommonMark 一致)。

### 测试

- Chrome:单测 1535 项(段落上下文 26 项、markdown 渲染与面板接线、开关循环 8 项含追问面板判块收走)、Playwright E2E 50 通过 2 跳过全绿(「再按快捷键」改造 + 三连按循环用例,core fetch 计数探针钉死重显不调模型)。
- IntelliJ:web vitest 251 项全绿(重开恢复、markdown 渲染、段落上下文、开关循环含「关卡不误报重渲染」与「关后去抖窗口内『开』静默」);`bundle.js` 已随合并后 web 源码重建;Kotlin 零改动(开关循环),Gradle `test` 474 项全绿。

## 1.8.1 — 2026-11-24

修复一个真机修复死锁：功能列表词条句 `Tool Calling - Permits the model to request the execution of client-side tools and functions, thereby accessing …` 首轮与两轮模型修复输出逐字相同，整段拿不到译文。根因不在「没修」而在「修不动」——模型把词条标成片段主体（FRAGMENT_HEAD）、谓语照常标分句级角色，被「FRAGMENT_HEAD 不得与分句级角色混用」硬门拒绝；而修复轮对这类错误此前没有任何针对性出路指引，唯一正解（词条就是定式谓语所缺的主语，整句按完整分句重析）模型自己想不到。本版 `CORE_PROMPT_VERSION` 20→21（双端同步，规则段预算信封 1.48→1.53），旧 core 缓存按新版本键作废、重访页面重新解析一次；输出形状、协议与权限零变化，详解缓存不受影响。

### 双端修复

- **词条式「名词短语 - 定式谓语」输入按完整分句分析**：破折号/冒号前的名词短语若补足其后定式谓语所缺的主语，就标 SUBJECT 而非 FRAGMENT_HEAD（同页 `Tool Search handles large tool sets` 即同构）；宾控结构 OBJECT + COMPLEMENT，后置 of 短语照常单列 ATTRIBUTE，结果分词短语标 ADVERBIAL。
- **修复轮补「混用」错误的出路指引**：先重判输入是否成句——成句则去掉 FRAGMENT_HEAD 按分句重析；确非分句才保留唯一 head 并把混入的分句级角色降级（整条定语从句除外）。出路指引整条缺席与指错路同样死锁（invariants I-11.3 的 v21 教训）。
- 双端提示词逐字同步（parity fixture 钉住，trace fixture 重建并重算哈希）；黄金集新增该真机失败句 `page-dash-term-subject`（第 104 句）钉死正解形态并补 conventions 口径。

### 测试

- Chrome：单测 1475 项、Playwright E2E 49 项全绿（新增词条主语教学与修复轮出路指令断言；黄金集 104 句全量过双端 validator）。
- IntelliJ：web vitest 180 项、Gradle `test` 465 项、`buildPlugin`/`verifyPluginProjectConfiguration` 全绿（shared-fixtures 变更后 `--rerun-tasks` 重跑，避免配置缓存假绿）。

## 1.8.0 — 2026-11-21

双端朗读获得**可选云端语音源**（OpenAI 兼容 `/v1/audio/speech`，如硅基流动 FunAudioLLM/CosyVoice2）：神经 TTS 音质远超系统语音。默认关闭、不配置时行为与 1.7.0 完全一致；云端任何失败自动回落本地语音，朗读永远有声。

### 双端新增

- **「朗读语音源」设置**：开关 + 服务地址/密钥/模型（预填硅基流动默认值）+ 音色下拉（anna/alex/benjamin/charles/david/diana）。Chrome 存 `chrome.storage.local`（密钥只在 SW 侧、永不下发页面；启用态保存时申请对应 optional host 权限），选项页带「测试语音」逐环诊断（配置/站点权限/合成请求三态结果，含 HTTP 401/404 具体化提示）；IDEA 非密钥进 `english-syntax.xml`、密钥走 PasswordSafe（不进明文 XML），设置页带独立的「Save speech source」按钮与「Test speech」（结果显示已保存配置状态）。配置独立于模型 profile——LLM 与 TTS 常不同家。
- **配置即时生效（全形态）**：云端与否由每次点击实时读配置决定——启用、禁用、改地址、改 Key 下一次点喇叭立即反映；Chrome 整页/Alt+T 按段/选区/右键所有会话形态统一装配，IDEA 任意会话路径共用，与「开始学习」、会话启动顺序彻底解耦。
- **朗读来源三态可见**：云端播放 →「☁ 云端语音」（Chrome 胶囊 / IDEA 每会话首次通知）；云端失败回落 →「⚠ 云端语音不可用(原因)」（Chrome 胶囊 / IDEA 通知）；未配置/禁用 → 静默本地。IDEA 的朗读决策（读到的配置值、合成结果、回落原因，不含 Key）写入 idea.log 可远程定位。
- **Chrome 云端链路**：每页一个 `CloudSpeaker` 单例，点喇叭发 `TTS_SYNTHESIZE` → SW 内联合成（mp3）→ WebAudio（AudioContext + GainNode）播放；代际作废（点停/换句后晚到的音频直接丢弃，不叠声）；8 秒看门狗兜底消息通道挂死。
- **IDEA 云端链路**：`CloudSpeechSpeaker` 的 `speak` 立即返回、合成在后台协程（不阻塞桥消息泵）；配置懒读 + 5 秒缓存；请求裸 PCM（44.1kHz）自包 wav 头（绕开流式 wav 容器长度异常——Java 严格解析器会拒而 Chrome 宽容能播）；云端+本地双失败才异步 `TTS_ERROR`。
- **云端播放增益（约 +8dB）**：COS 系模型合成电平偏低——Chrome 走 GainNode 2.5×（`volume` 属性上限 1.0 只能换播放链），IDEA 在 PCM 样本级放大后 clamp；本地系统语音不受影响。

### 真机修复（首版验收暴露）

- Chrome：合成耗时超过手势激活窗口时 `play()` 被自动播放策略拒绝且无人接（无声+无提示+按钮卡死的静默死路）；本地选音首选网络语音（墙内挂死无事件）——加 2.5 秒启动看门狗，摘除网络语音重走白名单本地语音重试（绝不裸奔系统默认的老式 Albert——嘶哑回归）；降级路径同样经白名单。
- IDEA：设置页 OK/Apply 未接持久化生命周期（配置随窗口丢弃）；tts 保存被 profile 校验异常连坐跳过；粘贴 Key 尾空白使 JVM 拒发请求（Chrome 宽容两端一通一不通）；配置读取异常静默当未配置。

### 测试

- Chrome：单测 1473 项、Playwright E2E 49 项（云端合成计数/自然复位/失败胶囊明示/中途配置即时生效/Alt+T 冷启动走云端/禁用零请求）；假模型服务器新增 `/v1/audio/speech` 端点（45 帧静音 mp3——1 帧在 headless 下 duration=null 会直接 error）。
- IntelliJ：Gradle `test` 464 项（CloudSpeechSpeaker/HttpTtsFetcher/TtsSourceRepository/设置节/保存按钮五组 + 生产装配端到端 TtsEndToEndTest/TtsSpeechIntegrationTest——「保存→读取→真实 HTTP 合成→不回落」全链钉死，profile 刻意无效 tts 仍完整落库）；web vitest 180 项照跑。

## 1.7.0 — 2026-11-18

IntelliJ 插件获得与 Chrome 扩展对等的**朗读**（发音查证），并补齐详解「重试永远失败」在 IDEA 侧的同类修复。Chrome 扩展本版无功能变化（双端同版本号发布）。

### IntelliJ 插件新增

- **朗读三层喇叭（与 Chrome 1.6.0 对等）**：句头整句朗读（紧跟「问」按钮）；详解面板条目朗读（标注是可下钻按钮，朗读按钮为兄弟节点，下钻到单词那层即单词发音；流式加载中不挂）；面板焦点朗读（读当前详解区间，下钻/返回随层级换文本）。
- **交互语义**：朗读中再点同一喇叭即停、点新喇叭立即切换；按下态 `aria-pressed`。朗读失败（如 Linux 未装语音命令）经状态浮层明示原因并复位按钮，不留死按钮。
- **本地系统 TTS，零网络**：macOS `say`（自动解析 `say -v ?` 按白名单挑现代语音，novelty/老式语音垫底——与 Chrome 端修「嘶哑」同源名单）；Windows 用 .NET 自带 `System.Speech`；Linux 用 `spd-say`（回落 `espeak`，都缺则明示安装）。
- **桥协议**：`TTS_SPEAK`/`TTS_STOP`（防伪造门与 CHAT_ASK 同款：键白名单 + trim 后 1..2000）与 `TTS_ERROR`，双端镜像单测钉住。
- **生命周期**：每个预览会话一个朗读进程，新朗读销毁旧进程；停止/换代/关闭预览编辑器三处全停（关面板后长文本不会成为无法停止的幽灵朗读）。

### IntelliJ 插件修复

- **详解「重试永远 INVALID_MODEL_OUTPUT」双端对齐**（Chrome 1.6.0 同款修复的 Kotlin 补漏）：模型输出乱序/重叠/越界的 structures 现在先经本地结构修复（排序、裁到焦点界内、去重叠），一次解掉、不再花模型修复轮——只有本地不可救才进修复轮。
- **格式错误的失败行不再显示「纠正」入口**：用户没见过任何解析结果，无从「描述需要纠正的划分」，重试是唯一合理动作（Chrome 端同款裁决）。

### 测试

- IntelliJ：web vitest 180 项、Gradle `test` 432 项、`buildPlugin`/`verifyPluginProjectConfiguration` 全绿；桥门双端镜像向量（含 U+FEFF 空白类边界）、dispose 路径停声、本地 sanitize「不进修复轮/仍进修复轮」双向用例。
- Chrome：本版无代码改动，发版门禁照跑（单测 1443 项、E2E 44 项）。

## 1.6.0 — 2026-11-16

Chrome 扩展新增**句子与单词朗读**（发音查证：遇到不会读的词、没把握断句的长句，点一下听读音），并修复一个详解「重试永远失败」的真机死锁。零新增权限、零协议变更、零设置，朗读用浏览器本地语音，不联网、不花钱。IntelliJ 插件本版无功能变化（双端同版本号发布）。

### Chrome 扩展新增

- **句头整句朗读**：解析成功的句子，句头「问」按钮旁多出一个小喇叭，点击朗读整句（尾标点省略）；失败/跳过句不出现。
- **详解面板条目朗读**：面板里每个成分/子结构标注下方有自己的小喇叭，点谁读谁——配合下钻功能，钻到单词那层就是单词发音。流式加载中不挂（未校验内容不朗读）。
- **面板焦点朗读**：面板顶部另有「朗读所选成分」喇叭，读当前正在详解的区间；下钻/返回后自动跟随层级换文本。
- **交互语义**：朗读中再点同一喇叭即停；点新喇叭立即切换（跨面板、跨段落都生效）。语音自动挑选：Google 网络语音 > 常见现代系统语音（Samantha/Ava/Aria/Daniel…）> 其他，novelty/老式语音（Albert/Bells/Whisper…）垫底——修复了 macOS 上被选中 Albert 导致「朗读声音嘶哑」的问题；环境无语音时按钮自动隐藏。
- **详解失败重试改为纯重试**：移除了此前点击「重新解析」时弹出的「请描述需要纠正的语法解析」弹窗——格式错误场景下用户没见过任何解析结果，无从描述，且纠正通道修的是成分划分、与详解失败错位。

### Chrome 扩展修复

- **详解「重试永远 INVALID_MODEL_OUTPUT」**（真机死锁）：部分模型（实测 deepseek-v4-pro 流式）对详解请求稳定输出乱序/重叠/越界的结构，模型修复轮也救不回且输出甚至更糟。现在校验失败后先做**本地结构修复**（排序、裁到焦点界内、去重叠、替换回显字段），修好即用，只有不可救才进模型修复轮。
- **错误原因透传**：`INVALID_MODEL_OUTPUT` 不再只显示「模型输出不是合法 JSON」通用文案，真实原因（如具体哪条结构校验失败，脱敏后）会附在后面，排查不再靠猜。

### 测试

- Chrome：单测 1443 项、Playwright E2E 44 项全绿；语音挑选含 macOS 真机语音列表缩样与「localService 占位值不可信」边界；详解本地修复含「不进修复轮」与「全不可救仍走修复轮」双向用例；真机复现脚本验证 deepseek-v4-pro 实际输出被一次解掉。

## 1.5.0 — 2026-11-16

双端同发**详解面板内子结构下钻**：点击成分看详解后，面板里的子结构标注（①名词核心、②后置介词短语…）也可以继续点击，以该子结构的 token 区间为新焦点再看一层详解；面板顶部「← 返回上级」逐级回退，纯前端恢复、零网络等待。单词级子结构同样可下钻（词性/时态/搭配的词级讲解），下钻自然收敛、无深度限制。子结构区间独立进详解缓存，第二次下钻同一标注秒回。本版不涉及提示词与缓存键变化（`CORE_PROMPT_VERSION` 仍为 20、`DETAIL_PROMPT_VERSION` 仍为 10），已有缓存继续有效。

### Chrome 扩展新增

- **详解标注下钻**：完整渲染的标注块变为可点按钮（悬停手型 + 「查看『xxx』的详细解析」提示），点击后面板**原地**转加载（位置不动），新详解替换面板内容。
- **返回栈**：下钻时父级详解自动压栈；「← 返回上级」弹栈纯前端重画；点其他成分/打开新面板即清栈。
- **错误态保留返回**：下钻失败的面板保留「← 返回上级」（可退回已核实的父级内容），重试原地重载、栈不丢。
- **流式期间标注不可点**：流式分片是未校验输出，标注为纯静态文本（无可点样式），点击只属于完整渲染。

### IntelliJ 插件

- **预览页详解下钻（与 Chrome 对等）**：桥协议与 Kotlin 侧零改动（`DETAIL_REQUEST` 本就接受任意合法 token 区间），web 预览页标注可点、返回栈同款；失败呈现沿用既有失败行语义（句子变失败行，带重试/纠正入口）。
- **详解面板竞态守卫（既有缺口修复）**：面板按「当前等待/展示的焦点区间」把关，晚到的详解响应不再**重开已关闭的面板**、不再把**返回后的父级内容跳回去**、不再**顶掉切换中的新焦点**——快速连续点击不再被旧响应打断。
- **面板隐式销毁即清栈**：兄弟句重画/换代/恢复原文销毁面板时，返回栈一并清空，「面板不在 = 栈必空」。

### 测试

- Chrome：单测 1414 项、Playwright E2E 42 项（含下钻真请求探针与返回零请求断言）全绿；假服务器新增 `detail-split` 脚本让 E2E 能验证下钻真实发起模型请求。
- IntelliJ：web 侧 vitest 164 项、Gradle `test`/`buildPlugin`/`verifyPluginProjectConfiguration` 全绿；`bundle.js` 同步重建（真机只执行 bundle）。

## 1.4.2 — 2026-11-12

双端大版本：Chrome 扩展新增**段落诊断**与**追问对话**两大功能并修复并列片段划分；IntelliJ 插件补齐追问对话与七项功能对齐 Chrome，兼容 IDEA 2026.2。

### Chrome 扩展新增

- **段落诊断「这段为什么没被翻译」**：右键任意段落（含选区）即可查看——本地证据（扫描六道门判定、落点优先级、分句分词、请求可行性）加模型解释的结构化面板，一键复制。失败不再是黑箱。
- **追问对话面板**：句头聊天气泡图标打开浮层面板，针对该句成分多轮流式问答（回答边生成边显示、携带历史上下文）；面板在点击处锚点旁弹出（不再固定右下），标题栏可拖动，换锚定句自动重置会话。
- **逐句失败原因直达页面**：两轮修复仍失败的真实校验错误随 `CORE_RESULT.failures` 到达卡片失败行——排障不再需要打开服务日志。
- **选区冷启动轻量化**：对选中文字右键解析不再触发整页翻译（冷启动只解析目标）。
- **右键菜单注册兜底**：部分环境 SW 启动不跑 `onInstalled`，右键菜单永不出现——改为 SW 每次启动即注册。

### 双端划分准确性（`CORE_PROMPT_VERSION` 17 → 20，已有 core 缓存按版本键作废重析，属预期）

- **并列名词片段不再整段拿不到译文**（18）：`A DESIGN.md - a markdown file ... - and a FRAME.md, ...` 这类被破折号同位语隔开的并列项，旧硬门「片段至多一个 `FRAGMENT_HEAD`」判非法，整段无译文；现在双端只对并列项放行（各项各一个 head、连词单列 `CONJUNCTION`），修饰语标 head 照旧被拒。
- **非 FANBOYS 并列的修复死锁**（19）：逗号/分号并列的片段此前修复轮反复改标同一种错法；诊断落点同步收敛到语义单元（不再诊断容器元素）。
- **混合列表逐项判定**（20）：`A; B; and C` 的分号项按各自紧邻连词逐项判定，不再一刀切。

### IntelliJ 插件

- **追问对话面板（与 Chrome 全量对等）**：桥消息三件套、流式分发与取消回收、句头问按钮、浮层面板——多轮历史、锚定重置、深色主题全套。
- **兼容 IDEA 2026.2**：官方 `MarkdownJCEFHtmlPanel` 面板类迁移导致 Option+T 报 `NoClassDefFoundError`——改经平台 `JCEFHtmlPanel` 引用。
- **功能补齐七项（对齐 Chrome 扩展）**：逐句失败原因上屏（`INVALID_MODEL_OUTPUT` 显示真实校验摘要）；纠正反馈闭环（失败行「纠正」→ 内联输入 → 单轮修复、无缓存）；「重新解析全部段落（绕过缓存）」；设置页缓存导入/导出；profile 切换即时生效；`AUTH_FAILED` 暂停与缓存兜底（凭据指纹记忆、三条解除路径）；纯缓存模式收尾（累计计数、miss 句保持原文）。
- **渲染修复**：纯缓存模式命中句上屏（此前浮层报「✓ 缓存命中 x/y 句」但页面无译文）；失败行持久渲染（不再被兄弟句重画吞掉，重试/纠正按钮不消失）。

### 测试与验收记录

- 段落诊断、追问对话（双端）、并列片段修复各有 E2E/单测/真机验收记录；评分与黄金集变化见提交历史。
- 真机复现与验收脚本留在 `.superpowers/acceptance/`（不提交）：真 DeepSeek 上对比修复前后同一句的划分与失败原因。

## 1.4.1 — 2026-10-11

两处页面扫描修复：只读富文本展示区（X Articles 等）与正文容器内的页首区域不再被整体排除。本版不涉及提示词与缓存键变化（`CORE_PROMPT_VERSION` 仍为 `17`、`DETAIL_PROMPT_VERSION` 仍为 `10`），已有缓存继续有效；IntelliJ 插件无功能变化，版本号随扩展同步升为 1.4.1。

### 修复

- **只读富文本展示区不再触发隐藏/危险排除**：`contenteditable="false"` 是明确的只读展示区（X Articles 的 Draft.js 只读渲染、各类富文本预览），不是编辑器。此前判定按「属性存在」匹配任意值，把 X 文章整篇正文连同 Alt+T 手势一起拒绝，表现为「整个页面都翻译不了，评论区却正常」。现只匹配可编辑状态（`true` / 空串 / `plaintext-only`），自动扫描与显式手势两条路径同源修复。真机复验：X 文章页正文 38 个段落/标题/列表项全部进入自动分析并可翻译。
- **header 只在「站点横幅位置」排除**：正文容器内的 header 是页面自己的标题区——Mintlify 一类文档站把 h1 与页面引导段落渲染在里面，无条件排除会让页首段落永远翻不了。现按「不被任何正文容器（article/main/section/[role=main]）包住」判横幅位置；祖先链上多个 header 嵌套时逐个按各自位置判定，外层横幅照旧排除。

### 测试与验收记录

- Chrome 发布候选：51 个测试文件 / 1264 个单测全部通过；E2E 37 通过、2 个商店截图用例跳过；lint 保持唯一既有基线错误。
- X 文章页（x.com 登录态）由用户重装构建后真机复验：此前整页无法识别段落的文章正文可正常识别并翻译。

## 1.4.0 — 2026-10-07

这一版把英语句法伴读从正文段落扩展到**完整页面语义覆盖**，同时修复复杂句在科学页面上的输入污染、无优先级结构判断与 repair 坐标错位。Chrome 与 IntelliJ 两端继续共享同一套分句、分词、提示词、校验和缓存契约。

**升级后请重新加载扩展并刷新页面；IDEA 插件需要安装新版 zip。** `CORE_PROMPT_VERSION` 由 `10` 升为 `17`，`DETAIL_PROMPT_VERSION` 由 `5` 升为 `10`，`CORE_SCHEMA_VERSION` 保持 `3`。已有 core 与 detail 缓存会按版本键整体作废并重新分析，这是预期行为。

### 修复通道与科学页面准确性

本部分先修**修复通道本身在指错位置**的缺陷，再修科学页面的文本表示与标注口径。真机验收（真 Chrome + 真扩展 + 真 DeepSeek，arXiv 2609.04991v1）是相关决策的证据来源。

#### 复杂句成分划分改进（目标导向诊断）

- **失败率随句子复杂度上升的根因不是翻译慢,而是结构输入被污染与规则无优先级**:真机逐句重放显示失败率从 ≤12 词 6.5% 单调升到 >40 词 20.9%;失败句的冒号/括号/引用密度分别是成功句的 4.2×/2.4×/5.1×。本批不再围绕聚合分数调参,而是逐类修正划分入口与结构决策。
- **脚注 DOM 不再粘句**:LaTeXML `<sup>2</sup>` 曾把 `uncertainties.` 与下一句粘成 97 词畸形输入,模型产出 `FRAGMENT_HEAD("2")`。现只在 DOM 提取层排除脚注;审核发现纯文本启发式误杀 `IV.2` 后已删除。真机该 97 词句与 `recombined.4` 在同版 3 次中均 3/3 恢复成功。
- **冒号结构改为有优先级的决策过程**:`COLON_STRUCTURE_RULE` 先判冒号后是否完整分句/疑问句(字段标签→`INDEPENDENT_ELEMENT`),再判 section/caption label(label+中心词→一个 `FRAGMENT_HEAD`),最后判长标题重命名(`APPOSITIVE`)。替代三条互相平铺的规则。
- **点分标识符整体化**:`GWTC-5.0`/`II.2.1`/`spring.ai.tool` 不再拆成 `GWTC-5` `.` `0`;双端同步,core/detail 版本为 16/9。真机 `GWTC-*` 标题与脚注句在同版三次均稳定修好。
- **名词后的 `of` 短语不再被吞进中心名词成分**：`the development of applications` 若整块标为 `OBJECT`，双端 validator 现在会要求在 `of` 前切开为 `OBJECT("the development") + ATTRIBUTE("of applications")`；从句、状语和以 `of` 开头的合法定语不受影响。core/repair/detail 同步钉住「开发过程」+「应用程序的」的自然局部译文，避免详解出现“该开发”；core/detail 版本升为 17/10，旧缓存自动失效。
- **Han 门只豁免真正不可译的符号 span**:纯引用/标点与含无歧义数学标记的公式不再必然失败;`TCP/IP`、`km/h`、`A/B testing`、`and/or`、`foo_bar` 等含歧义 ASCII 的技术英语仍要求中文,专名 `JSON`/`GWTC-5.0`/`H0`/`GC` 仍须补中文类型。

#### 修复

- **repair 错误按句分组并携带实例坐标**:多句 repair 的错误此前被扁平拼装且全部标着 `sentences[0]`(真机 47/108 个 repair 如此),模型无从判断该改哪一句;component 索引也因「先丢纯标点再重编号」与模型所见 JSON 错位(实测 15 例,错误指向隔壁成分)。现按 `sentenceId` 分组(invalid/missing/duplicate 四类路径 + `rawOccurrence`),错误路径改用原始数组下标,语法邻接仍按语义成分序列判。新增单测覆盖原始下标、语义邻接与成功结果投影；纠正差分脚本的源码路径与 Token 重建后重跑两份真机 artifact：flash 168 例有 9 处路径变化、pro 115 例有 5 处，接受集合、成功成分与错误文案均为 0 差异，符合「仅诊断坐标改变」契约。
- **公式文本改取可见 MathML**:LaTeXML 的 `alttext` 恒为 TeX 源码,旧实现「alttext 优先」把 `\Lambda`、`H_{0}` 这类源码送进句文本与页面(真机 79/1548 个成分含反斜杠)。现一律读「剔除 annotation/annotation-xml/mphantom/隐藏子树后的可见 MathML 文本」(`Λ`、`H0`),嵌套 math 只读一次,空表示不产出空片段。
- **作者邮箱块按元数据排除**:整块由邮箱串与转换残留构成的段落不再被当正文解析(此前被切成「谓语 show + 三个宾语邮箱」);正文里出现的邮箱照常保留。
- **对齐助动词相邻谓语的错误文案**:TS 侧更精确的 `auxiliary/modal verb "…" must be merged…` 指令此前 Kotlin 侧缺失,双端逐字一致并进共享 fixture。

### 新增

- **句末引用附着与章节编号绑定口径**:prompt 新增 Trailing-citation(句末书目引用并入前一成分;括号列表值不算引用)与 Heading-number(编号不单独成片段主体)两条规则,黄金集新增两句真机样本。真机验证教学例句的引用已正确并入,全页独立引用成分 ~10→5;编号绑定 deepseek-flash 未学会,记为教学回归靶。
- **静默错标审计器**:`scripts/silent-mislabel-audit.mjs` + 固定审计集,把「通过校验但标错」变成与失败率分开的两轴报告。局部约束通过只报 `meets-constraints`,只有 `acceptedAnalyses` 逐组整体命中才报 `meets-gold`;`pending` 不计正确分子;预测必须带逐句终态证据,没有就报 `not-terminal`;oracle 用生产 tokenizer 校验坐标。
- **评测 runner 补齐 `--corpus`**:文档描述的开关此前未实现(fixturePath 写死);另支持 `CORE_EVAL_ROOT` 在 worktree 上评测。
- **页面语料 v2 → v3**:v2 重钉 `spring-np-coordination` / `spring-zero-relative` 的句尾标点边界,消除约 2/20 的 exact 惩罚偏置;v3 按 spec D7 用真页面原文重核 arXiv 图注/表注——v1/v2 里 `arxiv-figure-caption` 与 `arxiv-table-definition` 省略了 `Figure 2:` / `Table 1:` 标签与 `(solid line)` / `(histogram)` 括注,现恢复 verbatim 文本并按生产 tokenizer 重新导出边界。**v3 的 baseline 与 candidate 均未运行**(外部模型额度耗尽),因此本批次没有可引用的 corpus 数字。

#### 测试与验收记录

- Chrome 发布候选为 51 个测试文件 / 1255 个单测全部通过；IntelliJ Web 为 5 个测试文件 / 81 个测试通过，Kotlin 312 个测试、插件构建与项目配置校验通过。lint 保持唯一既有基线错误。
- E2E 发布候选完整重跑：37 通过，2 个商店截图用例跳过。构建前置步骤保留子进程输出，失败时不再只显示笼统的 `Command failed`。
- 验收尚未全部完成：P0 离线差分已按正确源码路径与生产 tokenizer 重跑并通过；小规模真实配对存在模型波动，不构成不劣性证明。页面 corpus v2 的 candidate 只完成 run1，run2 首次因 provider raw 与 strict artifact subset 不符被拒；之后页面 run2/run3 与 core40 评测因 HTTP 402 `Insufficient Balance` 无法继续，随后冻结的 v3 尚未运行 baseline 或 candidate，停止付费请求。
- 最新全页 DOM 观察：公式中的 TeX 命令形态为 0、未见邮箱解析卡片；含失败卡片为 37/182，未达到 ≤5% 效果目标。该观察不是已证明的整页覆盖率。审计器对这份报告的三项里,Figure 2 判为校验失败,其余两项因该报告不含逐句终态证据而报 `not-terminal`——修正后的审计器不把 DOM 卡片当通过,因此本批次尚未产出可信的静默错标率。
- 单个 artifact 的 `report.transitions.correctToWrongOrFailure` 描述首轮到修复终态的转移，不能当成 baseline/candidate 跨版本回归结论；完整配对验收仍待完成。
- 外部模型额度已耗尽（DeepSeek 402 `Insufficient Balance`、Zhipu 达到周期上限、OpenAI 未被本批使用），因此**真机全页运行与两套 corpus 配对都停在这里**；不依赖外部模型的确定性验证已全部完成，发布候选的最终门禁数字见本节首条。

### 页面级英文句法覆盖

这一版把「翻得好」的目标升级为「**看得见的英文页面都被覆盖**」:文档标题、章节标题、列表项、定义项、表格题名/表头/自然语言单元格、图注、脚注、callout 与参考文献题名等短语义单元进入页面语义清单并按分类型门槛自动分析;科学文档(MathML/公式/占位符)有专门的文本归一化;双端新增译文质量硬门,拒绝「英文原样回显当译文」。

#### 新增

- **页面语义清单（`page-inventory.ts`）**：自动扫描改为「语义单元枚举 → 分类型门槛 → principal root → 父子去重」的清单投影，枚举标题/正文/列表/定义/表格/图注/脚注/callout/文献题名/松散块，并给每个单元一个明确结局——自动分析，或 14 种稳定排除原因之一（`outside-principal-content` / `excluded-region` / `unsafe-interactive` / `hidden` / `non-english` / `no-readable-words` / `loose-block-too-short` / `display-math` / `math-auxiliary` / `conversion-placeholder` / `reference-metadata` / `unsupported-reference-layout` / `covered-by-child` / `unsafe-partial-replacement`）。排除不再静默消失。**统一 20 字符门取消**：标题/dt/th/caption 有可读英文实词即可，p/li/dd/td/figcaption/callout 靠语义标签 + principal root + 英文占比把关，仅 loose div/section/span 保留 20 字符。
- **科学 DOM 文本归一化（`readable-dom-text.ts`）**：页面覆盖初版让 `<math>` 只取一个稳定表示（当时为 `alttext` 优先）、annotation 与 assistive fallback 不重复，并折叠 Unicode 空白；后续真机发现 LaTeXML `alttext` 是 TeX 源码，本版最终实现已进一步改为读取可见 MathML（见上文“公式文本改取可见 MathML”）。展示公式、`\Acp` 转换占位符、作者邮箱与无题名文献不再进入模型。
- **译文质量硬门（双端逐字一致）**：最终成分的 `translation` 必须至少含一个 Unicode Han 字符，且不得在 NFKC + 大小写/空白折叠后等于英文原文 span——回显与只有大小写/空白差异的回显都拒绝，进现有至多两轮修复配额，最终失败不写缓存；旧缓存里的回显值在读取时按 miss 重取。专名不是省略中文的理由：`JSON 数据格式`、`Spring AI 框架`、`GWTC-5.0 引力波事件目录`、`哈勃常数 H0` 这类「保留英文 + 补中文类型」合法，纯 `JSON` / `Spring AI` 回显拒绝。共享边界 case 由 `shared-fixtures/translation-quality.json` 双端 replay（15 个 `hanScriptBoundary` case 钉住 TS `\p{Script=Han}` 与 JVM `\p{IsHan}` 的跨区块等价）。
- **页面级覆盖 E2E（`tests/e2e/page-coverage.spec.ts`）**：Spring AI 与 arXiv 两份 coverage fixture（HTML + 冻结 inventory）经生产 segmenter 得期望句集合，钉住「扫描发现 → 逐块滚动解析 → 请求集合全等且唯一 → 每卡译文含 Han → STOP 无损还原 → 重开缓存零请求」全链路；另有一例三轮非法脚本钉住失败可见、不写缓存与重新解析强制重发。

#### 修复

- **双端扫描覆盖短语义文档块**：Chrome 的语义标签免 20 字符门（loose 块保留）；IntelliJ Markdown 预览纳入 `dt/dd/caption/th/td/figcaption`、`.footnotes` 内段落与 `<HARD-GATE>` 一类连字符自定义元素，短语义标签有英文实词即可，表格与脚注不再整体排除（改由语义子单元 + 父子去重决定）。显式手势照旧不套自动扫描的取舍（无长度/正文容器门，英文占比仍适用）。
- **片段允许内嵌完整定语从句（fragment-relative 放行）**：`An API` + `that returns JSON responses` 这类「片段主体 + 完整定语从句」合法，`FRAGMENT_FORBIDDEN_ROLES` 只移出 `ATTRIBUTIVE_CLAUSE` 一类，其余从句门（最小长度、follower 门、尾介词豁免、主语从句首词闭集）照旧约束放行的从句。
- **页面句型提示词重写（`CORE_PROMPT_VERSION` 13）**：删除与黄金集 conventions 重复的旧条目，页面语料新句型（arXiv 冒号长标题四段口径、VP/NP 并列、finite/non-finite when、allow/force/let 宾语控制、零关系词定语从句、非限定补足成分整体 `COMPLEMENT`、PP 依附四类映射）按「正例 + 最接近反例」对偶教学；detail/sentence-details 修复轮补输出模板与完整中文角色词表（`DETAIL_PROMPT_VERSION` 7）。单句规则段预算实测 8207 → 10903 字符（+33%，预算测试钉住 ≤1.35×）。
- **评分器预测尾标点归一化**：评分前对预测成分做「纯标点成分丢弃 + 句尾终止标点尾巴裁剪」（与生产 validator `semanticComponents` 同口径；gold 不动，`fragment-portable-api` 尾标点例外保持可区分）。归一化把三次配对评测的记账差对称移除：core40 整句 exact mean 0.84167（35/33/33 of 40）、页面目标 corpus 0.46667（10/9/9 of 20）、finalFailures 3 → 0、correctToWrongOrFailure 两套口径均为 0、role accuracy 不降；仍非 exact 的合并才是真退化（系表合并、OBJECT 吞分词后置 ATTRIBUTE、图注双重合并），连同 `nonfinite-when-phrase` 教学空隙记为 v14 回归靶。

#### 历史验收记录

- 页面级覆盖功能落地时，Chrome 43 个测试文件 / 1169 个单测与 37 个 Playwright E2E（新增页面级覆盖 3 例）全部通过；lint 保持唯一既有基线错误。
- IntelliJ Web 测试、Kotlin 测试、插件构建与项目配置校验通过；动过 `shared-fixtures/` 时 Gradle 测试需 `--rerun-tasks`（配置缓存会把 fixture 变更标成 UP-TO-DATE）。
- 两套 corpus（固定 40 句 + 页面目标 20 句）各完成三次 `pipeline` 配对评测，`--compare-manifest` 机器校验 corpus 与全部运行配置一致；`shared-fixtures/visible-page-core-evaluation-corpus.json` 冻结页面目标语料（浮动 Spring 来源带内嵌 `sourceEvidence`）。

## 1.3.3 — 2026-09-02

这一版修复成分划分里三类会直接显示给用户的错误：定语从句只标引导词、名词后的介词短语误标状语、系表结构两种口径混用。三类都**完全通过**此前的全部本地校验，不进修复轮就写进缓存长期显示。

**升级后请重新加载扩展并刷新页面；IDEA 插件需要安装新版 zip。** `CORE_PROMPT_VERSION` 升为 `10`，已有 core 缓存会自动失效并按新规则重新分析；详解缓存不受影响。

### 修复

- 定语从句不再被切开。此前 `The Spring AI project aims to streamline the development of applications that incorporate…` 里 `that` 被单独标成定语从句，从句自己的谓语与宾语平铺成主句的同层成分，页面上出现两个同级「谓语」，而引导词底下挂着整个从句的译文。提示词现在写明从句从引导词一直延伸到从句自己的宾语与状语，省略引导词的从句同样整块标注。
- 紧跟名词短语的介词短语归 `ATTRIBUTE`，不再误标 `ADVERBIAL`。`the development` + `of applications` 现在是宾语 + 定语，译文也不再退化成单字「的」。此前 `PREPOSITIONAL_PHRASE_RULE` 把 `ATTRIBUTE` 限死成「名词短语内部的修饰语」并只给前置修饰的例子，与黄金集 conventions 的「可前置也可后置」矛盾，后置介词短语于是无处可归。量词与部分结构（`a lot of`、`some of`、`no amount of`）没有例外；已经嵌在另一个介词短语里的不再拆。
- 系表结构定死为「`PREDICATE` 只含系动词、补足部分标 `PREDICATIVE`」。此前 `PREDICATE_SCOPE_RULE` 举例 `"is independently deployable" is one PREDICATE`，而同一份规则清单里的 `PEER_COMPONENT_RULE` 禁止 `PREDICATE` 吸收 `PREDICATIVE`，同一句在两次调用之间会在两种切法之间跳。被动、完成、进行时的 be/have 仍留在动词组内。
- 成分译文必须覆盖整段内容而不是只译中心词：`incorporate artificial intelligence functionality` 要译成「整合人工智能功能」而不是「整合」。

### 校验

- 双端 validator 新增三条本地硬门（TS/Kotlin 逐条、逐文案一致，错误原样进入 repair prompt）：五类从句角色的成分不得只有 1 个 lexical word；`ATTRIBUTIVE_CLAUSE` 的下一个成分不得是 `OBJECT` / `PREDICATIVE` / `COMPLEMENT`；成分不得以「几乎不可能悬垂」的介词收尾（`of/into/onto/upon/within/among/between/despite/during/toward/towards`）。`for`/`with`/`at`/`from`/`to` 刻意不收——关系从句的介词悬垂让它们合法地出现在成分末尾。
- 主句谓语与主句状语跟在定语从句后面仍然合法（`I met the man who called yesterday in the park.`），三条新硬门在已保存的 49 句真模型预测上重放零误拒。

### 黄金集

- **更正 1.3.1 的说法**：当时并入的 32 句（`auto-gen-*` / `retry-*` / `improved-*`）不是「人工复核标注」，而是模型批量生成后只跑结构校验就收编的。这次逐句复核出 15 处错标并全部修正：`that` 单独当定语从句、`developers` / `you` 当主语从句、`near the frontier of` 与 `by adopting` 介词悬空、动名词短语被切成两个同级宾语、`write many fast unit tests` 整块当谓语、系表两种口径混用。
- 移除 `auto-gen-003`（`It's something you build in…`）：分词刻意不拆缩写，整个 `It's` 是一个 Token，主语与系动词无法分到两个成分里。
- 新增本次报告的真实文档句 `doc-of-phrase-clause-1`，它同时覆盖「名词 + of 短语后置定语」与「完整定语从句」。conventions 里「刻意排除名词后接介词短语」这条随之作废——那是技术文档里最高频的结构，排除等于测不到。
- conventions 新增 5 条口径（从句整块、系表拆开、of 短语归属、非限定动词短语、缩写句不纳入），并新增一条机器断言钉住 of 短语不得藏在名词短语成分里。

### 测试

- 黄金集真模型评测重建了基线（deepseek-chat，81 句，`temperature 0`，无失败句）：整句 exact 70.37%、span exact F1 0.8780、labeled span F1 0.8727、exact-span role accuracy 99.40%。在与 8-30 基线共有的 49 句上做同尺子对比，整句 exact 从 67.35% 升到 85.71%（+18.37 pp），labeled span F1 从 0.8058 升到 0.9343（+12.84 pp）——这段增益覆盖 `CORE_PROMPT_VERSION` 8 → 10 的累积改动（1.3.2 的两轮 repair 与本版的四条提示词修复）；1.3.2 发布时没有重跑评测，两者无法再拆分。
- 新并入黄金集的 32 句真实新闻与技术文章句明显更难（labeled span F1 0.7927 对教学句的 0.9343），81 句的整体数字才是可用的准确率参照。
- 把这 81 句的真模型输出重放过新硬门：`auto-gen-027` 的介词悬空与 `retry-008` 的定语从句被切开各命中一次，即这两类坏划分现在会进修复轮而不是直接渲染。
- Chrome 903 个单元测试与 34 个 Playwright E2E 全部通过；2 个商店截图用例按配置跳过，lint 保持唯一既有基线错误。
- IntelliJ Web 74 个测试与 Kotlin 269 个测试全部通过；插件构建与项目配置校验通过。

## 1.3.2 — 2026-09-02

这一版修复模型输出校验与修复链路中的误拒和失败回显问题，并让 IntelliJ IDEA Markdown 预览正确识别 `<HARD-GATE>` 等自定义标签中的英文内容。

**升级后请重新加载扩展并刷新页面；IDEA 插件需要安装新版 zip。** `CORE_PROMPT_VERSION` 升为 `9`，已有 core 缓存会自动失效并按新规则重新分析；详解缓存不受影响。

### 修复

- 从双端介词硬门白名单移除可独立作副词的 `throughout`，不再把 `uses tools throughout` 之类的合法分析误送进无意义的修复轮。
- core repair 从一轮扩展为至多两轮，并且每轮只携带仍失败的句子、最新非法 JSON 和对应错误；已经修好的同批句子不再回流。
- 修复提示明确要求在限定词前切开被谓语吞入的名词短语，并逐条自检校验错误，提高结构错误的修复成功率。
- IntelliJ 失败卡现在始终携带并保存原句 Token；即使没有收到任何流式分片，也能按源序显示原句、错误提示和重试入口。
- IntelliJ 自动扫描与悬停快捷键支持标签名含连字符的 Markdown 自定义容器。`<HARD-GATE>`、`<EXTREMELY-IMPORTANT>` 等元素即使被 Chromium 默认渲染为行内元素，也能作为明确内容边界解析；普通 `span` / `em` 与安全排除规则保持不变。

### 测试

- Chrome 894 个单元测试与 34 个 Playwright E2E 全部通过；2 个商店截图用例按配置跳过，lint 保持唯一既有基线错误。
- IntelliJ Web 74 个测试全部通过；Kotlin 测试、插件构建与项目配置校验通过。

## 1.3.1 — 2026-08-30

这一版修复 1.3.0 合并后暴露的构建与契约回归，并把新增的 32 条人工复核标注正式纳入黄金集。

**升级后请重新加载扩展并刷新页面。** `CORE_PROMPT_VERSION` 升为 `8`，已有 core 缓存会自动失效并按一致的新提示词重新分析；详解缓存不受影响。

### 修复

- 清理误提交到正式测试目录的联网评估、生成脚本和依赖本地 `test-output/` 的临时测试，恢复 CI 与 `npm run package`。
- 恢复黄金标注 fixture 的 `conventions` 与 `id` 契约，保留并验证新增 32 条标注；当前 81 条黄金标注全部通过生产 tokenizer、覆盖规则和 validator。
- 彻底删除双端 core/repair 提示词里要求输出已废弃 `COORDINATE_CLAUSE` 的残留旧指令。并列句现在与 validator 一致地按 `SUBJECT` / `PREDICATE` / `OBJECT` 等同层成分平铺，只把 FANBOYS 并列连词标为 `CONJUNCTION`。
- 更新并列句假模型与 E2E 契约，避免测试绕过生产 validator 后继续断言废弃结构。
- 为相邻谓语中的助动词/情态动词拆分提供更明确的修复提示，并在 core prompt 中明确完整动词组范围。

### 测试

- Chrome 单元测试、Playwright E2E、lint 基线、格式检查与扩展打包全部通过。
- IntelliJ Web 测试、Kotlin 测试、插件构建和项目配置校验全部纳入发布前门禁。

## 1.3.0 — 2026-08-30

这一版的核心改进是**废弃 COORDINATE_CLAUSE**，并列句从「几个巨大色块、每块挂一整句中文」改为**同层成分平铺**（subject/predicate/object 等），配合四条新增的本地硬门，大幅提升了真实散文的成分划分准确性与显示效果。

**升级后请重新加载扩展并刷新页面。** 成分划分方案这一版彻底改变（`CORE_SCHEMA_VERSION` 4 / `CORE_PROMPT_VERSION` 6），**已有的 core 缓存随之作废**，下次打开文档会重新分析一遍；详解缓存不受影响。

### 重大变更

- **废弃 COORDINATE_CLAUSE，并列句按同层成分平铺**。旧方案把并列句整体标成 2-3 个 `COORDINATE_CLAUSE`，每块挂一整句中文译文，在真实散文里退化为「巨大色块」而非成分标注。新方案要求：只有各分句自带主语、由 FANBOYS（for/and/nor/but/or/yet/so）或分号连接时才算并列句；其他情况（逗号串起的祈使句、共享主语的并列谓语）一律按同层成分平铺（各分句的 subject/predicate/object 等作为句子的顶层成分），并列连词单独标 `CONJUNCTION`。这样卡片才能显示成分划分而不是几整块译文。本地硬门（第 9 条）会拦截违反新约定的输出，不再只写在提示词里。参见验证报告的对比示例。

### 新增

- **四条本地语法硬门（两端）**：提示词里能本地判定的粒度规则，现在变成硬校验。只写在 prompt 里的约束等于没有约束：模型违反了没人拦，坏划分照样写进缓存并长期显示。这几条都只看「成分序列 + Token 文本」就能判，不需要句法分析器，而且判错的代价可控——失败只是走一次已有的修复轮。错误文案本身就是发给模型的修复指令，所以必须写成「该怎么做」而不只是「哪里错」。
  - **硬门 1：谓语不得以主格代词开头**（i/you/he/she/it/we/they）。英语的动词组绝不可能以它开头，命中即说明主语被吞进了谓语。实测 DeepSeek-chat 把 "She kept practicing until…" 整句标成 `PREDICATE` + `ADVERBIAL_CLAUSE`，一个主语都没有，而旧的四条硬门一条都拦不住。用「谓语开头」而不是「整句缺主语」判定，是因为祈使句本来就没有主语。
  - **硬门 2：谓语不得以限定词开头**（the/a/an/this/these/those 等）。限定词是名词短语的左边界，命中即说明主语被吞了进来。
  - **硬门 3：谓语内部不得含限定词**。动词组内部出现它，说明宾语/表语/补语被吞了进来（`PEER_COMPONENT_RULE` 要挡的正是这个，但此前只写在提示词里）。
  - **硬门 4：从属连词引导的是从句，不是并列分句**（because/although/if/when/while 等）。`COORDINATE_CLAUSE` 的首个实词命中从属连词，且整句没有 `CONJUNCTION` 时触发——有 CONJUNCTION 不判是因为 "Because A, B, and C" 里第一个并列分句本来就以从属连词开头。
- **新增黄金标注测试集（1368 行）**：`shared-fixtures/core-gold-annotations.json` 收录了基础句型、从句、被动、祈使、并列等各类句型的标准答案，其中带 `doc-` 前缀的句子逐字取自真实技术文档（code.claude.com/docs 的 Claude Code 概览页），用来测真实输入分布。精选教学句的句长与句式都比实际网页窄，单靠它无法判断线上准确率。
- **核心评估框架**：`chrome-plugin/scripts/core-evaluation.mjs` 与 `core-evaluation-runner.mjs` 提供离线评估能力，可用黄金标注批量测试分词与覆盖不变量，而不必每次都跑真模型（耗时且不稳定）。评估 validator 改动时用离线重放即可。

### 修复

- **单成分包住整句不再放行**。一个成分覆盖整句全部实词 = 没有划分。旧规则只认 `COORDINATE_CLAUSE`，换成 `SUBJECT` 或 `PREDICATE` 就一路通过。现在单成分包住整句（≥3 个实词）时触发硬门，强制拆分。
- **相邻 PREDICATE 必须合并**。并排的动词属于同一个谓语，两个 `PREDICATE` 不得相邻（除非中间有其他成分）。
- **介词不得独立成分**。介词与它管辖的一切是一个成分（`PREPOSITIONAL_PHRASE_RULE`），介词不得单独标一个成分。

### 变更

- **收紧并列分句判据**（第 9 条硬门，见上）：逗号、冒号、破折号本身不构成并列句，共享主语的并列谓语也不是并列句。
- **契约版本更新**：`CORE_SCHEMA_VERSION` → `4`（成分划分方案已彻底改变），`CORE_PROMPT_VERSION` → `6`（废弃 COORDINATE_CLAUSE 及新增硬门规则）。**本次升级会作废已有 core 缓存**，下次打开文档会重新分析一遍。
- **两端提示词与验证器同步**：IntelliJ 插件的 Kotlin 实现已同步废弃 COORDINATE_CLAUSE 及新增四条硬门，与 Chrome 扩展行为完全一致。

### 测试

- 新增 452+ 行分析验证器测试（`analysis-validator.test.ts`）
- 新增 128+ 行分句器测试（`segmenter.test.ts`）
- 全量测试通过率：896/896（41 个测试文件）
- 真实文档验证：Claude Code 文档页面分句准确率 100%

## 1.2.0 — 2026-08-27

这一版有两件大事：仓库多了**第二个运行时**——IntelliJ IDEA Markdown 预览插件，与 Chrome 扩展共用同一套契约与缓存，同一批文档两端阅读零重复请求；以及一轮真机验收（真 Chrome + 真 DeepSeek）把一批只在真环境里才显形的缺陷逼了出来，连同两端提示词口径一起收口。

**升级后请重新加载扩展并刷新页面。** 成分粒度口径这一版改了（`CORE_SCHEMA_VERSION` 3 / `CORE_PROMPT_VERSION` 5），**已有的 core 缓存随之作废**，下次打开文档会重新翻译一遍；详解缓存不受影响。

**本版 Release 附两个包**：Chrome 扩展 `english-syntax-extension-v1.2.0.zip`（解压后加载）与 IDEA 插件 `intellij-plugin-1.2.0.zip`（不解压，`Settings → Plugins → ⚙ → Install Plugin from Disk…`，需 IDEA 2025.1+ 与自带 JCEF 的 JetBrains Runtime）。两端从此同版本号发布。

### 新增

- **IntelliJ IDEA Markdown 预览插件（`intellij-plugin/`）**：本仓库第二个运行时。在 IDEA 自带的 Markdown 预览里做与 Chrome 扩展一致的句法拆解——`Tools → 句法学习` 开始后，预览中可见及附近的英文段落替换为三层对齐卡片，点击成分看详解，停止即完整恢复原文。要点：
  - **不自建预览**：复用 IDEA 官方 JCEF 预览（`MarkdownJCEFHtmlPanel`），不注册 provider、不反射访问其内部，用户无需切换任何设置；
  - **API Key 存 PasswordSafe**：不进插件状态文件、预览页脚本、桥消息、缓存或日志；发往预览页的消息在入口做键白名单过滤，含 `apiKey`/`headers`/`baseUrl` 的消息整体拒绝（`SecretIsolationTest` 钉住）；
  - **SQLite 缓存与 Chrome 扩展互通**：缓存键与交换格式跨端一致（`shared-fixtures/` 契约向量双端测试钉住），两端阅读同一批文档零重复请求；
  - **模型链路同骨架重实现**（Kotlin）：prompt 序列化、输出校验、一次修复、能力降级（JSON Schema / 流式 / 思考控制只持久化否定态）、五档优先级调度、按句缓存，与 Chrome 端行为对齐；
  - Markdown 预览重渲染（编辑保存后）自动换代重扫，旧响应不污染新 DOM（Kotlin/JS 双端 generation 守卫）；
  - **快捷键按段翻译**（默认 `Alt+T`，可在 IDEA Keymap 改键）：鼠标停在预览的某一段上按下即只解析那一段，会话未启动时自动轻量启动——不再只有「整篇翻译」一种模式，长文档不必为了看一段付出上百次模型请求。焦点在 JCEF 预览里时 IDEA 的按键可能不上交 IDE，预览页自带 keydown 兼底通道且键位跟随 keymap；鼠标不在正文上、或停在已翻译的卡片上，右下角浮层会给出明确提示（快捷键没有菜单反馈，静默失败会让用户以为键坏了）。
  - **设置页显示缓存用量并支持一键清空**（与 Chrome 端设置页对齐）：显示已缓存条目数与估算占用，清空前弹确认对话框，清完把清掉的条目数回报在状态行上。缓存实例从 `AnalysisServiceService` 单独暴露，设置页不必为了查用量把整条分析链路拉起来。

### 修复（IntelliJ 插件）

- **点成分后详解面板先落在整句末尾、等内容回来才跳到成分所在行；且短句会「本来一行、点一下变两行」**。两个症状同一处成因：加载占位面板走的是 `sentence.after(panel)` 并**无条件**给句子加 `english-syntax-has-detail`，最终面板却走按点击行定位的 `#placeDetailPanel`——占位与终态两套落点，内容一到必然跳一次（这条行判定曾修好过，占位那条路径是后来加的，没跟着走同一套判据，于是老 bug 以「先在句尾、后跳回来」的形式复发）。而 `has-detail` 会让句子变块级、撑满整栏，本来与它共行的邻句被挤到面板下方，看着就是「一行变两行」。现两条路径共用同一个 `#anchorDetail`：**句内还有位于点击行下方的成分**时（长句折行、点的不是最后一行）才插在该行最后一个成分之后并加 `has-detail`；否则插到**与点击行共行的最后一句之后**，且绝不加 `has-detail`（与 Chrome 端 `.sentence:has(.detail)` 只在面板真在句内时命中的语义一致）；`#closeAllDetailPanels` 顺带清掉残留的 `has-detail`。`render.test.ts` 新增两条用例（模拟 `getBoundingClientRect` 造出行布局）钉住「占位与终态同一落点」和「共行短句不被顶下去」。
- **同一段按第二次快捷键后永远停在「解析中」，且已翻好的句子点不动**。三处成因叠在一起：① 隐藏原文的 CSS 规则（`[data-english-syntax-hidden]{display:none!important}`）整条缺失，一段翻完屏上有两份文字，鼠标本来就停在那份可见原文上；② 原文是卡片的**兄弟**节点，页面侧「已解析」判据只查了 `closest([data-english-syntax-card])`，拦不住停在原文上的第二次按键，于是对同一段重复下发 `PARSE_BLOCK`；③ Kotlin 侧 `parseExplicitBlock` 遇到「这段已全部 READY、没有新句可派」时静默返回——而页面在按下的那一刻就自己打上了「解析中」竖条与浮层，撤掉它的唯一信号是该块的 `CORE_RESULT`/`CORE_ERROR`，于是标记永不消失。重复下发还顺带让 `renderer.registerBlock` 清空该块的句子映射，卡片仍在 DOM 上、监听器也在，但点成分查不到句子，表现为「原来翻译出来的句子也点击不了」。现补上 CSS 规则、页面侧按 `data-english-syntax-hidden` 也提示「该段已解析」、Kotlin 侧改为把已存结果经同一个 `applyOutcome` 原样重发（不调模型、不构成重扫环）。`preview.css` 规则、页面双判据、Kotlin 重发三处各有守护测试。
- **点「停止并恢复原文」后再点开始，整页不再翻译**（无卡片、无报错）。渲染器的 `#sentences` 是全局 sentenceId 映射，`restoreAll()` 与 `registerBlock()` 都没清它；而「停止 → 再开始」这条路径上 blockId 由元素上的 `data-english-syntax-block` 沿用、sentenceId（`s-{blockId}-{index}`）也照旧复用，新旧条目精确相撞：`#ensureSentence` 判「这句已存在」提前返回，新 `BlockRecord.sentences` 永远拿不到这一句，`#repaintBlock` 于是算出 `hasContent=false` 并走 `#restoreBlock`——卡片一张都画不出来。现 `registerBlock()` 换记录时连带删除旧记录名下的 sentenceId。官方 `updateDom` 重渲染不会踩（整个 body 被换掉，blockId 全部重新分配），所以此前只有停止→再开始这一条路径失效。`render.test.ts` 与 `PreviewSessionTest` 双侧钉住。
- **翻译卡片的英文行顺序与原文不一致**。卡片句子排列此前按「消息到达顺序」累积（`#blockSentenceOrder`），流式分片按模型输出到达、可能先吐后半句，final 卡片就按乱序排。现渲染前按 `sentenceId` 末尾的 `index`（源序）数值升序重排，无论分片/结果乱序与否都恢复原文顺序。新增 `render.test.ts` 用例钉住。
- **点「停止并恢复原文」后，预览页右下角又亮起「正在解析」进度浮层**。清卡（`RESTORE_ALL` → `renderer.restoreAll()`）也是 DOM 变更，会被 MutationObserver 的「卡片从有到无」边沿误判成官方 `updateDom` 重渲染，上报 `PREVIEW_RENDERED` → Kotlin 换代重扫 → `rescan()` 又 `setStatus("正在解析…")`。现于 `RESTORE_ALL` 分支同步把「有卡片」基线复位为 false，让我方清卡不构成重渲染边沿。新增 `bootstrap-lifecycle.test.ts` 钉住。
- **点「开始句法学习」后预览毫无变化、也无报错**。「移除自建预览面板」重构时把 JS→Kotlin 的消息接线整体丢掉了：`VISIBLE_BLOCKS`/`DETAIL_REQUEST`/`RETRY_SENTENCE` 无任何消费者，每层单测全绿但端到端无一条页面消息到达会话。现由 `PreviewSessionConnector` 统一收口接线（先接线后启动会话，顺序不可拆），并新增 `PageMessageWiringTest` 走 Panel 桥接入口钉住这条链路。
- **卡片永不渲染**：`CORE_*` 消息携带 `blockId`，JS 侧按消息惰性注册句子（此前生产路径从不注册，渲染器查不到句子直接 return）。
- 设置页保存异常不再冒泡成 IDE 错误弹窗；SQLite 驱动未注册导致的 Action 静默失败；预览面板定位改为经 `MarkdownPreviewFileEditor.PREVIEW_BROWSER` UserData（面板不是 FileEditor 本身，直接强转永远 null）。

### 修复（Chrome 扩展）

- **模型少吐一个收尾括号，整批句子不再全军覆没**。同一条 `ANALYZE_CORE` 覆盖最多 6 句，而 `JSON.parse` 失败此前直接抛 `INVALID_MODEL_OUTPUT`：正文里前几句往往是完整的，也照样被判死，且**修复轮压根不会跑**（异常在它之前就冒出去了）。撞上 `max_tokens` 断在半句上更是常态。现按截断先救一遍（`lenient-json.ts`：补齐未闭合的字符串/数组/对象，丢掉不完整的最后一项），救出来的对象交给既有的逐句校验；连救都救不回来时也不再判死整块，而是当成「这一批全无效」交给修复轮再要一次。网络 / 鉴权 / 超时 / 取消照旧上抛——那类失败重发一次也是白发，且 `AUTH_FAILED` 必须原样传到 SW 去暂停 profile。救援向量落进 `shared-fixtures/truncated-json-salvage.json`，两端共用。
- **一句同时只在飞一趟**。实测一句失败要付**三次**上游调用：首轮、视口重复回调补发的一趟、SW 回收后重连补发的一趟；后两趟还会 `++operationVersion` 把先到的响应整条作废，用户反倒从头再等一轮。现以块为哨兵（块是下发单位，每句只属于一个块）：`BlockRecord.inFlight` 记着在飞那趟，`analyzeBlocks` 只下发没有在飞的块，其余改挂等待链，落地后重走终态闸门决定还要不要补发；同批重复出现的块只算一份；重连计划也不再重入（一次 SW 回收常连着来好几个断开事件，每跑一遍都会补发一次）。
- **SW 被回收后账本要么被覆盖、要么忘不掉**。两个方向的错都出在「读 `activeTabs` 时回填还没落地」：① 页面重连时 `onConnect` 抢在回填前写账本，把「进行中」覆盖成 `stopped`——页面上卡片一张没少，弹窗却回落成「开始学习」；② 陈旧端口的断开事件会取消刚用新端口接上的那条会话；③ 标签页关闭 / 导航时账本还空着，清理无从下手，紧接着回填又把陈旧记录塞回内存，这个标签页**再也忘不掉**（旧 `documentId` 一直顶着，页面新会话的状态中继全被判成过期文档）。现读账本做决定的地方一律先 `await hydrated`；而「忘掉一个标签页」反过来必须**同步**做完（推到回填之后的话，紧随导航而来的状态中继会先看到旧 id 而被拒，新会话再也登记不上——SPA 导航正是这个次序），回填未落地时另立墓碑让回填跳过它，SPA 那一路还用存下来的 `documentId` 补发 `STOP_SESSION`。
- **从弹窗触发「解析选中文本」/「解析悬停段落」会让同一个标签页跑两套会话**。扩展页面不知道页面真实的 `documentId`，一律送占位值 `popup-tab-${tabId}`；这两条分支照它原样转发，而页面路由按 `documentId` 认 controller——于是又建一套：卡片与上游调用都翻倍，新那套的状态中继还因与账本不符被判 `REQUEST_CANCELLED`。同时它们此前完全不记账，SW 眼里这个标签页始终是停止：弹窗回落成「开始学习」，「解析此区域」与「重新解析可见段落」一律按停止态拒掉。现与其他会话分支一致：解析出真实 id 再转发，并把这次手势记进 `activeTabs`（只把 `stopped` 翻成 `running`，已在跑 / 已暂停的原样保留）。
- **进度胶囊在开始的瞬间闪一下「✓ 解析完成」**。完成口径是「当前没有在飞的工作」（屏外句子要滚到可见才入队，按全覆盖要求长页面会永远停在「解析中…」），但它挡不住派发**之前**：扫描登记完、视口回调还没回来时 `queued` 与 `inFlight` 都是 0。而 `cache-check` 相位不在任何计数里，`transition()` 每换一次相位就上报状态，于是又多一条假空闲状态。现完成还要求「至少落地一句」（ready + failed + skipped > 0），且状态里的 `inFlight` 与块级在飞判据共用同一张相位表。
- **没有 doctype 的页面上快捷键全线失灵**（报「未找到可解析的段落」，同一份内容加上 doctype 就正常）。这类页面 `document.compatMode === "BackCompat"`，Chrome 保留旧的 [hover/active 怪癖](https://quirks.spec.whatwg.org/#the-active-and-hover-quirk)：裸 `:hover` 只让链接匹配，`querySelectorAll(":hover")` **整页恒为空集**。而这条怪癖只在「复合选择器里除伪类之外别无他物」时生效，把它塞进 `:is()` 就落进子选择器语境、不再适用——现两端一律查 `:is(:hover)`（实测同一 quirks 页面同一位置：`:hover` → 空集，`:is(:hover)` → `html > body > main > p#safe`；标准模式下两者恒等，不必先探文档模式）。IntelliJ 预览页同改：那份 HTML 由 IDEA 生成，doctype 有无不由插件说了算。内容脚本另记最后的指针坐标（capture + passive，页面 `stopPropagation` 挡不住），`elementFromPoint` 只作末位兜底——它救不了这条缺陷：快捷键常常是**冷启动**，内容脚本正是被这一按注入的，此后指针不动就永远等不到第一个 pointer 事件。
- **选中一段已翻好的文字再「解析选中文本」，同一段出现两张卡片，停止后原文回不来**。选区路径此前无条件新造一条 `selection-N` 记录，而元素的块 id 由 `WeakMap` 认定、始终是同一个：同一个宿主于是被两条记录各渲染一张卡，两张卡还各自把它 `display:none`，谁 `restore()` 都还不回原样。现一个元素只许有一条块记录——已登记就复用那一条（按它自己的整段文本重来，不改写在飞记录的句子），只有跨段选区或落在没有安全块的位置才另造临时锚点。顺带把「解析选中文本」「解析此区域」的失败也接到页面胶囊上：SW 会丢弃页面命令的响应，右键菜单只反馈「已触发」，此前这两个手势的「该段已解析」「未找到可解析的段落」全是静默的。
- **详解标注把同一片段重复上屏**（英文重复、区间嵌套，圈号解释列表也重复描述同一批词）。`structures` 只是自由数组，JSON Schema 约束不了跨项区间关系，模型会同时返回「整段」和它内部的每个词组。现双端 `validateDetail` 要求每项完全位于点击 focus 内、按 Token ID 升序且互不重叠，流式预览用同一套过滤规则，提示词也明确禁止「先返回整段再重复拆内部」。core 流式分片同时补上「纯标点不成为成分」的判据——按源 Token 的 `punctuation` 标记判定，不信模型给它的角色。
- **面向用户的错误文案全部改中文**，并把「消息不合协议」从 `INVALID_MODEL_OUTPUT` 里分出去（新错误码 `MALFORMED_MESSAGE`）。此前扩展内部消息形状不对时报的是「模型输出无效」，把人引向「换个模型试试」，而真正的原因与模型无关。
- **同一段再按快捷键：不再误报「未找到可解析的段落」，也不再把同一段解析两遍**。段落被卡片替换后原文已隐藏，鼠标停在的其实是卡片，而卡片文字在 Shadow DOM 里——段落定位一路向上找不到候选，于是第二次按 `Alt+T` 报的是与事实相反的「未找到可解析的段落」。现在分情形明说：已解析完的提示「该段已解析」（有失败句时带上句数，可点卡片里每句的「重新解析」），仍在解析的提示「该段正在解析中…」。同时补上「在飞不重复下发」与同段 400ms 去抖：此前趁第一次解析还没回来连按两次，会为同一批句子再发一条模型请求，且让先到的那条结果整条作废——白付一次调用，用户还得从头多等一轮；连按恰好落在算 sentenceId 的异步窗口里时更会重复注册段落，卡片留在页面上却没人认领（点成分无反应）。快捷键没有右键菜单那样的「已触发」反馈，所以「这一按没有下发」的每一种情形都必须回一句提示，静默返回会让用户以为键坏了。

### 变更

- **成分粒度修正（两端）**：一句话被切成一串「谓语」的问题。core 提示词此前只有「谓语不许吞掉宾语」这类**下界**规则、没有上界，指令型文本因此被切到词级——实测 `Help turn ideas into fully formed designs and specs through natural collaborative dialogue.` 得到 8–9 个成分（`Help`/`turn` 两个谓语、介词与其宾语拆开、宾语短语误标定语），6 个祈使动词逗号串成的一句得到 16 个成分 / 6 个谓语。现补三条边界并写死判定顺序：**先定分句层级**（各带谓语、能独立成句的分句一律整块 `COORDINATE_CLAUSE`）、`PREDICATE` 只覆盖动词组本身（`Help turn` 是**一个**谓语，两个谓语不得相邻）、介词短语连同并列宾语是**一个**成分（动词或介词管辖的名词短语永不是定语）；`PEER_COMPONENT_RULE` 同时收窄为「在单个分句之内」，两条规则不再互相打架（平列时实测同一句会在两种切法之间跳）。同一模型同一句实测结果：前者 4 个成分 / 1 个谓语，后者 12 个成分 / 0 个谓语（整串按并列分句），输出 token 顺带降 15%–30%。
- **修复轮不再丢规则**：`buildRepairPrompt` 此前只带 peer + supplement 两条，覆盖率、角色枚举、并列/复合/简单句与译文要求全丢——一句进了修复轮，剩下的唯一语法指导就是「把成分拆开」，实测越修越碎。现与首轮共享同一份 `CORE_ANALYSIS_RULES`。
- **提示词版本进缓存键**：`CORE_PROMPT_VERSION` 升为 `5`，且 core 键带 `CORE_PROMPT_VERSION`、detail 键带 `DETAIL_PROMPT_VERSION`（两条提示词各自演进，改 core 规则不作废已有详解）。改提示词不再把旧粒度的结果永久钉在缓存里与新结果混着显示。**本次升级会作废已有 core 缓存**，下次打开文档会重新翻译一遍。同批调整的契约版本号：`DETAIL_PROMPT_VERSION` → `4`（详解 focus/重叠规则）、`CORE_SCHEMA_VERSION` → `3`（成分粒度口径已变，旧结果一律作废）；交换格式的字段形状未变，两端与 `shared-fixtures/` 向量同步。
- **两端提示词逐字对齐上门禁**：整段 core 提示词落进 `shared-fixtures/core-prompt-parity.json`，TS 与 Kotlin 双端断言逐字相等——此前只靠人肉同步，一边改了另一边没改不会有任何测试红。
- **仓库重组为双子模块结构**：Chrome 扩展的全部源码、测试、脚本与配置迁入 `chrome-plugin/`（完整自治 npm 工程），与 `intellij-plugin/` 平级；仓库根只保留双端共享的东西——`shared-fixtures/` 契约向量、`docs/architecture/` 架构文档、`CHANGELOG.md` 与各根文档。对使用者无任何影响（构建产物、功能、发布流程均不变），源码路径全部前移一层。开发者注意：Chrome 侧 npm 命令现在在 `chrome-plugin/` 里跑；`intellij-plugin/` 有了自己的 `package.json`，web 桥测试改在子目录里独立运行。
- **隐私政策与安全策略覆盖 IntelliJ 插件**：`PRIVACY.md` / `SECURITY.md` 原本只描述 Chrome 扩展，现补充 IntelliJ 侧的数据流（API Key 存 PasswordSafe、SQLite 缓存、与 Chrome 扩展的缓存互通）。不改变任何实际行为，只是把已存在的实现如实写进文档。

## 1.1.0 — 2026-08-01

这一版围绕「该翻的都翻到、翻得更快、状态看得懂」三件事。**升级后请重新加载扩展并刷新页面。**

### 新增

- **正在解析的段落会自己亮出来**。此前只有右下角进度胶囊给一个全局计数，段落本身从按下快捷键到首个成分出现（可能数秒）没有任何变化，进度对不上具体哪一段。现在解析中的段落显示一根左侧竖条与极淡底色，流式渲染换成卡片后标记跟着走，成功、失败、停止、断连——任何一种收尾都立即撤掉。标记用 `inset box-shadow` 实现，不参与布局计算，文字不会因此位移；系统开启「减弱动态效果」时不做呼吸动画。

### 修复

- **大片正文没有译文**。判断「这是不是一段」此前只看标签名，而 Mintlify 一类文档站（包括 Claude Code 自己的文档）整篇正文是 `<span data-as="p">` 靠 CSS 渲染成块。实测某文档页自动扫描覆盖率只有 10%——22 个候选里全是标题和列表项，一个正文段落都没有。现在按渲染盒子认段落，同一页覆盖率升到 96%。放宽的只是「什么可以当段落」，最短长度、英文占比、边栏排除、正文容器限制一条没松。

- **鼠标停在段落上按快捷键，却报「未找到可解析的段落」**。快捷键、右键、选中这类显式手势此前套用整页自动扫描那套取舍，而那套取舍是为了扫描时躲开边栏与样板文字，用在用户已经用鼠标指明的段落上只会误伤。四类页面因此整片失灵：多 `<article>` 的博客列表与论坛、SPA 换内容后（正文容器被缓存且从不失效，此后每次按键都失败，直到重新加载标签页）、短于 20 个字符的段落、段内夹了插图的段落。

- **解析极慢甚至整页没有译文**。思考模型会为一句话先生成上万 token 的推理：实测 `deepseek-v4-flash` 解析单句默认 153 秒 / 14789 token，超过 120 秒超时上限。而 DeepSeek 现存的两个模型都是思考模型，原先却要用户自己去选项页勾选「关闭模型思考」。现在默认要求模型不做思考，端点不接受该参数时自动去掉并重发，无需任何设置——同一句降到 1.41 秒 / 135 token。

- **点击成分看详解报「REQUEST_CANCELLED」，点「重新解析」毫无反应**。service worker 空闲约 30 秒即被终止，而标签页与文档的对应关系记在内存里，重启后会另生成一个 documentId，页面上已渲染卡片却还攥着旧的——于是详解、重试、纠正全被判成过期文档拒掉。改为记入 session 存储，熬过重启。

- **加粗标题解析后塌成正文字号**，整篇文章的层级消失。卡片插在原元素之后，继承的是父容器字体而不是被替换的那个元素。现在把原元素的字号与字重搬到卡片上，按层级等比缩放；普通段落不写死尺寸，继续跟随页面。

- **长页面主按钮永远停在「解析中…」**，不会变成「恢复网页原文」。完成判定此前要求所有已发现的句子都出结果，而屏外句子要滚动到可见才解析，长页面永远覆盖不满。改判定为「当前没有在飞的工作」。

- **切换页面后新页面被自动整篇翻译**。SPA 站点点链接走 `history.pushState`，不重载文档，会话于是活到下一个页面。现在地址变化即结束会话并通知页面停止。

- **弹窗开着时解析跑完，主按钮不刷新**。此前只在打开弹窗那一刻取一次状态，现在会话进行中每秒跟随刷新，弹窗关闭即停。

### 改进

- **解析明显变快**。实测耗时几乎只由模型输出的 token 数决定（首字节时间恒定约 0.65 秒，与输入大小无关）。此前模型吐的是带缩进的 JSON 还包在代码围栏里，一句话 466 字符中真正的信息不到三分之一；现在要求紧凑输出，输出 token 省 47%。同时按端点区分合批粒度：云端 API 拆小批并行（同样 6 句从 8.0 秒降到 3.1 秒），本地模型仍合并成大块——它串行处理请求，取舍相反。

- **首次解析不再拿用户等待的那次请求试错**。保存配置时就探明端点能力（是否接受 json_schema 等），此前要等第一次真实解析去撞一次 4xx 再降级。

## 1.0.6 — 2026-07-31

一项修复、一项新功能，都关于「指哪解析哪」这件事本身。

### 修复

- **鼠标停在段落上按快捷键，却报「未找到可解析的段落」**。快捷键、右键、选中这类用户显式手势，此前套用的是整页自动扫描那套取舍——而那套取舍是为了在扫描时躲开边栏与样板文字，用在用户已经用鼠标指明的段落上只会误伤。四类页面因此整片失灵：多 `<article>` 的博客列表与论坛、SPA 换内容后（正文容器被缓存且从不失效，此后每次按键都失败，直到重新加载标签页）、短于 20 个字符的段落、段内夹了插图的段落。

  另外，判断「这是不是一段」现在按渲染盒子而不是标签名。Mintlify 一类文档站（包括 Claude Code 自己的文档）整篇正文是 `<span data-as="p">` 靠 CSS 渲染成块，只认 `<p>` 会把这类站点整页判成「没有段落」。段内插图也不再否掉整段——卡片替换只是把原节点藏起来、退出时原样恢复，插图从来不妨碍可逆渲染。

  自动扫描的候选判定没有改变。

### 新增

- **正在解析的段落会自己亮出来**。此前只有右下角进度胶囊给一个全局计数，段落本身从按下快捷键到首个成分出现（可能数秒）没有任何变化，进度对不上具体哪一段。现在解析中的段落显示一根左侧竖条与极淡底色，流式渲染换成卡片后标记跟着走，成功、失败、停止、断连——任何一种收尾都立即撤掉。

  标记用 `inset box-shadow` 实现，不参与布局计算，所以文字不会因此位移。系统开启「减弱动态效果」时不做呼吸动画。

## 1.0.5 — 2026-07-27

一项性能改进。

### 改进

- **模型偶发把纯标点切成单独成分时，不再多跑一轮请求**。此前这类输出会让校验失败并触发一次完整的修复请求（本地模型上每轮 6–23 秒）；实测四句样本里会中一句。现在在校验前就地丢弃这类成分——语法规则本就允许标点不被覆盖，页面显示完全不受影响。

## 1.0.4 — 2026-07-27

两项性能改进，行为没有变化。

### 改进

- **同屏多个段落合并成一次请求**。此前每个段落单发一条，而一个段落常常只有 1–2 句，固定指令要在每条里重付一遍（单句请求里它占 82%）。实测一页 6 个段落从 6 条请求降到 1 条，输入长度省 69%。段落多的文档页整体明显变快，本地模型上尤其明显——它通常串行处理请求，减少请求数是最直接的杠杆。
- **详解面板改为流式**。点击成分后不再整段干等：结构逐条出现。实测本地 9B 上首个结构从 10.9 秒提前到 5.4 秒。端点不支持流式时自动改回整段返回。

### 已知限制补充

- 本地 Ollama 对 `qwen3.5` 架构强制串行处理请求（Ollama 侧的已知缺口），设置 `OLLAMA_NUM_PARALLEL` 无效。需要并发请换 `qwen3` / `qwen3moe` 架构的模型。

## 1.0.3 — 2026-07-26

修复 1.0.2 引入的一处回归。建议从 1.0.2 升级。

### 修复

- **长句折行时，详解面板重新出现在被点成分那一行的下方**。1.0.2 为了让面板不再挤动同行的邻句，把面板移到了句子外层，副作用是丢掉了句内按行定位——长句无论点第几行，面板都落到整句最后。现在按「被点成分所在行是否是整句最后一行」分流：长句折行时插在句内该行之后，短句共行时仍插在句子外层，两种场景各自正确。

## 1.0.2 — 2026-07-26

两处体验修复，无新增功能。

### 修复

- **没配模型时的进度提示不再说「解析中」**。纯缓存模式下这一趟根本没有模型请求，现在显示「查询缓存中 N/M」，结束时报「✓ 缓存命中 1/4」。同时修正了进度计数——此前未命中的句子（计为 skipped）没被算进已完成数，计数会一直停在 0，看着像卡死。
- **点开成分详解不再挤动同一行的其他句子**。此前打开详解会让所在句子变为块级独占一行，把与它共行的短句挤到下一行，看起来像"点一下上面的排版全变了"。现在详解面板作为句子的兄弟节点插在整行下方，行内文字一个字都不移动，面板照样以栏宽展示。

## 1.0.1 — 2026-07-26

只有图标与安装包的变化，功能与行为完全没有改动。1.0.0 已发布的产物保持原样不动。

### 变更

- **换用新图标**。原先是自制的成分色条图形，现在是句法树 + 放大镜 + 「语法」标签，主题更清楚。四个尺寸均为裁去白边、带透明圆角的 RGBA。
- **安装包瘦身**：排除 source map，未压缩体积从 693 KB 降到 188 KB。源码在 GitHub 上公开，需要调试的可以自行构建。

### 新增（面向维护者，不影响使用）

- 隐私政策 [PRIVACY.md](PRIVACY.md) 与应用商店上架资料 [chrome-plugin/docs/chrome-web-store.md](chrome-plugin/docs/chrome-web-store.md)。
- `npm run screenshots`：用本机真实模型生成商店截图。

## 1.0.0 — 2026-07-26

第一个正式版。

### 功能

- **按成分对齐的学习卡片**：把英文段落就地替换为「英文成分 + 角色标签 + 中文译文」三层对齐的卡片，点击任一成分展开详解。
- **模型配置**：支持任意 OpenAI 兼容端点（本地 Ollama、DeepSeek 等），多套配置可切换，连接可自测。
- **多种解析入口**：点击图标解析整页可视区域、右键解析选区或指定区域、`Alt+T` 解析鼠标悬停的段落（可作为页面冷启动入口）。
- **流式渐进渲染**：段落边生成边显示，成分逐个出现，不必等整段解析完。端点不支持流式时自动改回整段返回。
- **解析缓存**：按句文本缓存，跨页面与跨会话复用；可导出/导入，可设容量上限。无模型配置时进入纯缓存模式，只回显已缓存的解析。
- **纠错重解析**：对某句的解析不满意可提交说明重新解析，结果按反馈文本单独缓存。
- **成分详解预载**（可选）：每句解析完成后自动生成全部成分详解并入缓存。

### 隐私与权限

- 不申请常驻 host 权限；模型端点的访问权限在配置时按需申请，仅限所填 origin。
- 页面访问走 `activeTab`，只在用户主动触发时生效。
- 发给模型的只有待解析的句子文本与其 Token；API Key 与自定义请求头只存在本地 `chrome.storage.local`，且从不进入日志或渲染结果（响应中若混入凭据会被脱敏）。
- 内容脚本读不到扩展的受信存储。

### 已知限制

- **思考模型必须关闭思考**。Qwen3 一类模型默认会为单句生成上万字符推理（实测 246 秒），远超本扩展 120 秒的超时上限，表现为整页没有译文。请在选项页勾选「关闭模型思考」（实测同句降到 7.4 秒）。
- 本地模型空闲卸载后，第一次请求需要冷加载权重，可能超时一次，卡片会给重试按钮；可用 `OLLAMA_KEEP_ALIVE` 拉长驻留避免。
- 表单、可编辑区域、密码框所在的段落不会被解析。
- 单句规范化后超过 2,000 字符会被跳过。
- 仅通过 GitHub Release 分发，需要开发者模式加载，Chrome 会周期性提示「禁用开发者模式扩展」。
