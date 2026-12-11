# 编辑器悬停 QuickDoc 句法学习卡片设计

**日期：** 2026-12-11
**状态：** 已批准（2026-12-11 用户批准；开放问题 Q1–Q5 同日裁决并入决策表）
**取代：** [2026-08-28-java-documentation-translation-design.md](2026-08-28-java-documentation-translation-design.md)（已批准未实现，方向被本设计推翻）
**目标平台：** IntelliJ IDEA Community / Ultimate 2025.1 及以上（实际以 Gradle 平台版本为准）

## 1. 背景与裁决

2026-08-28 批准的 Java 文档翻译设计采用「保留 IDEA 原生英文文档、下方追加纯文本中文翻译区」，并在决策表中明确「不搬用 Markdown 三层句法卡片」。该设计在同日 A0 平台探针中判定 `UNSUPPORTED_NO_NATIVE_TARGET_ACCESS`（公开 API 无法取得原生 DocumentationTarget/Result，透明装饰不可行）；8-29 修订为「provider 重建路线」后整体搁置，从未合入 main，从未发布。

本次用户裁决：**编辑器悬停类/方法/字段弹出的文档注释，要有与 Markdown 预览一模一样的用法**——英文注释变中文卡片、点句子看成分划分与详解、可追问、可朗读，而非贴一行译文。

技术事实决定了路线：

1. Markdown 预览面板是 JCEF（嵌入式 Chromium），卡片前端跑在真浏览器里；
2. IDEA 原生 QuickDoc 悬停弹框是 Swing 组件渲染静态 HTML 子集，无 JavaScript、无 DOM、无事件系统，卡片前端没有宿主；
3. 「装饰原生弹框」已被 A0 探针判死（拿不到原生内容，且违反项目「不绑定内部 API」的不变量精神）。

因此本设计走**自建 JCEF 悬浮弹框**：悬停命中符号时，弹出插件自己的 JCEF 卡片弹框，复用整套 web 前端与分析链路。旧 A0 结论（原生内容不可装饰）不再是障碍——本路线不碰原生文档链路。

## 2. 已确认决策

| 问题 | 决策 |
| --- | --- |
| 展示形态 | 与 Markdown 预览同款句法学习卡片：块级译文卡片、点句子成分划分、详解、追问、TTS（推翻 8-28 的「不搬用卡片」） |
| 弹框载体 | 插件自建 JCEF 悬浮弹框；不接管、不装饰原生 QuickDoc（A0 已判死） |
| 模型配置 | 复用现有活动 `ModelProfile` 与 PasswordSafe 凭据，不新增配置 |
| 缓存 | 复用现有 core/detail SQLite 缓存（键与来源场景无关，见第 8 节） |
| prompt 零改动 | `contextLabel` 只作弹框内展示标签（如「参数：timeout」），**不进模型请求**——core/detail prompt 结构不动、版本不升，现存缓存（含 Markdown 侧）零作废，「跨场景互命中」完整成立 |
| 初始化传输层 | `QUICKDOC_OPEN` 走 executeJavaScript 全局初始化入口（同 `__englishSyntaxInitialize` 先例），generation 豁免同 `PREVIEW_READY`；不进 `parseHostMessage` 等值门 |
| 会话粒度 | 每次弹框打开新建会话（`previewId` 唯一，符号签名进元数据不进 id）；同弹框内切换悬停符号 = 换代；同符号重开 = 新会话 + 缓存 replay 秒开（需 replay 通路，见第 7 节） |
| Java 依赖 | 硬依赖 `com.intellij.modules.java`（`build.gradle.kts` bundledPlugin + plugin.xml depends 同步声明，与 markdown 依赖同款策略）；`PsiDocComment` 提取器是唯一 Java PSI 依赖面 |
| 签名行 | 默认显示：弹框顶部一行自排版等宽签名（名称 + 参数类型 + 返回类型），从 PSI 取，不模仿原生 HTML |
| 悬浮弹框焦点 | 不抢编辑器焦点（hover 型弹出）；**点入转聚焦**（同原生 QuickDoc pin 语义）：点击弹框获得焦点，追问/纠正可打字，Esc 或点编辑器归还焦点且弹框保持；关闭手势（移开且未聚焦/换符号/editor 失活）不变 |
| 触发手势 | **悬停自动 + Alt+T 兜底**：鼠标停留约 500ms 自动弹（防抖、移动中不触发）；编辑器侧 Alt+T 显式触发与预览侧 `ParseHoveredBlockAction` 对称。首次检测到与 IDE 原生悬停文档 hint 双框并存时弹一次性通知引导关闭原生项，不代改用户设置 |
| 输入交互 | 点入转聚焦（见上）；hover 形态下点击类交互（点句子、切成分视图、看详解）始终可用，仅文本输入依赖聚焦态 |
| 功能开关 | **默认关，知情开启**：设置页新增独立开关（说明悬停会把英文注释原文发送给活动模型、可能产生费用）；未开启时悬停/快捷键完全静默，不查缓存、不读凭据。与「开始句法学习」显式会话惯例一致 |
| 语言范围 | **Java + Kotlin**：`PsiDocComment` 与 `KDoc` 两套提取器，`editor/` 包内各自唯一依赖面（Kotlin 插件 bundled 依赖同 markdown 策略声明） |

> 2026-12-11 用户已裁决全部开放问题（原 Q1–Q5）：悬停自动 + Alt+T 兜底、点入转聚焦、默认关知情开启、Java + Kotlin、签名行默认显示——均已并入上表。

## 3. 范围与非目标

### 4.1 包含（第一版）

- 编辑器内命中**有源码的** Java 符号（类、方法、字段、构造器）的文档注释：主说明段落与 `@param` / `@return` / `@throws` / `@deprecated` 标签后的自然语言；Kotlin 符号（KDoc）同款；
- 注释段落 → 块 → 句 → 卡片的完整同款链路：译文卡片、成分划分、详解、追问对话、（若已配置）TTS 朗读；
- 悬浮弹框的定位、跟手、失焦/移开关闭、同一符号重复悬停缓存秒开；
- 与 Markdown 预览会话并存：两条会话互不干扰，共享调度并发槽与缓存。

### 4.2 非目标（第一版）

- 无源码的外部 Javadoc（PSI 无 docComment 可取；不自行下载，与 8-28 的降级判断一致）；
- 接管 Ctrl+Q 大 QuickDoc 弹框与 Documentation Tool Window；
- Python docstring 等其它语言；
- 源码编辑器 Inlay、Code Vision、行内翻译；
- 修改任何源文件；
- Chrome 扩展侧的任何对应功能（无编辑器场景）。

## 4. 触发与原生 hint 冲突

编辑器悬停监听采用公开 `EditorMouseMotionListener`（平台 API，随 project 级插件服务注册/注销）。悬停目标解析经 `PsiDocumentManager` → `elementAt(offset)` 上溯到带 docComment 的声明元素（类/方法/字段），全程 read action，无反射、无内部包。

两种触发手势并存（均已裁决）：

- **悬停自动（主路径）**：鼠标停留约 500ms 弹出（防抖，移动中不触发）。若用户开启了 IDE「Editor > General > Code Editing > Show quick documentation on hover」，原生 hint 与本插件弹框会同时出现——首次检测到双框并存时弹一次性通知引导关闭原生项（不代改用户设置）；未开启原生项的用户无感知。功能开关（默认关）未开启时悬停完全静默。
- **Alt+T 显式（兜底）**（编辑器侧新 Action，与预览侧 `ParseHoveredBlockAction` 对称）：无冲突面，靠快捷键弹出；显式手势语义与预览侧一致（「用户指到哪解析哪」），Alt+T 悬停语义与悬停自动共用同一弹框与换代机制。

无论哪种手势：鼠标移出弹框与锚定符号、或切换悬停目标，都按第 7 节的换代/关闭流程收口，迟到模型结果不得污染下一个符号的卡片。

## 5. 符号解析与注释提取

提取层输入 PSI 声明元素，输出与 Markdown 扫描同构的**块清单**：

```kotlin
data class CommentBlock(
  val blockId: String,          // 稳定 id：符号身份 + 段落序号
  val sentences: List<SentenceInput>, // 复用现有 segmentBlock 分句产物
  val contextLabel: String?,     // 如 "param: timeout"、null = 主说明；仅弹框内展示，不进模型请求
)
```

- Java：`PsiDocComment`（`com.intellij.psi`，公开 API）。主说明（description section）每段一块；`@param`/`@return`/`@throws`/`@deprecated` 每条标签说明一块，标签名与参数名只进 `contextLabel` 不进正文；
- Kotlin：`KDoc`（Kotlin 插件 bundled API，与 markdown 包同款「唯一依赖包」策略）；
- 内联 `{@code ...}`、`{@link ...}` 与 `<code>`/`<pre>` 片段替换为本地占位符（`⟪CODE_0⟫`），沿用 8-28 设计第 8.2 节规则——占位符对模型可见且必须逐字保留，渲染时还原为等宽文本；
- `@since`/`@author`/`@version`/`@see` 及未知标签不进块清单（与 8-28 决策一致）；
- 分句、分词、token 化复用现有 `language/` 包（`segmentBlock`/`tokenize`），**双端确定性一致的既有不变量直接适用**；
- 签名行：从 PSI 元素自排版一行等宽签名（名称 + 参数类型 + 返回类型），不模仿原生 QuickDoc 的 HTML。

提取在 BGT 线程完成（read action 内），目标耗时 < 10ms；超过 50,000 字符或 50 块的注释整篇跳过（防超大生成文档打爆 token 预算），提示「注释过长，未解析」。

## 6. JCEF 悬浮弹框与 web 前端复用

弹框 Swing 壳承载 `JBCefBrowser`，页面加载插件自带 quickdoc entry（复用现有 web bundle 构建产物，新增一个入口文件）：

- **卡片渲染、成分点击、详解面板、追问浮层、TTS 高亮全部复用现有 web 侧组件**——这是「一模一样」的落实点，卡片视觉与交互行为不再另写一套；
- 与 Markdown 预览页的差异仅在**块来源**：Markdown 模式由 JS 扫 DOM（`scanDocument`），quickdoc 模式块清单由 Kotlin 侧直接下发（新初始化消息，见第 7 节），页面无扫描逻辑；
- web 侧 entry 不依赖 `chrome.storage` 等 Chrome 专有 API（现有 IntelliJ web bundle 已满足）；
- 弹框尺寸初值约 480×400，可拖拽缩放（Swing 层处理），位置默认锚定悬停符号行的右上方，随 editor 滚动移出视口时自动关闭。

性能关键点：**JBCefBrowser 实例复用**。每次悬停新建 Chromium browser 不可接受（秒级成本），设计为每 editor（或每 project）持一个复用实例 + 复用 Swing 壳，悬停切换时 load 新内容并换代。该可行性是 A1 前的阻断验证项（第 11 节）。JCEF 不可用环境（`JBCefApp.isSupported() == false`，如远程无 JCEF 的运行环境）不弹卡片弹框，退化为通知提示「当前环境不支持 JCEF 弹框」，功能整体禁用不报错。

## 7. 会话、桥协议与换代

会话模型沿用 `PreviewSession`：quickdoc 弹框是一个新的宿主类型，`previewId` 每次打开唯一（符号签名存元数据不进 id），与 Markdown 预览会话（`PreviewSessionManager` 管理）并存，互不合并、互不取消对方。**会话粒度**：弹框打开 = 新会话；同弹框内悬停切换符号 = 会话内换代（`cancelDocument` + generation 自增）；弹框关闭 = `stop()` + 追问停靠按句落册（sentenceId 稳定，同符号重开新会话 replay 恢复）；同符号重开 = 新会话 + 对已 READY 句子走**缓存 replay**（现 `registerFresh` 对 READY 相位不放行，需补一条 replay 通路，与 Markdown 侧轻量重连的 replay 机制同构）。

**桥协议增量（按 IntelliJ 桥现状，不引 Chrome 协议概念）**：

- 初始化走 executeJavaScript 全局入口（同 `__englishSyntaxInitialize` 先例，新增 `__englishSyntaxQuickdocOpen`），携带块清单（`CommentBlock` 序列化）+ generation；generation 豁免同 `PREVIEW_READY` 的初始化先例（新代次在 `parseHostMessage` 等值门放行前到达），两端豁免逻辑进契约测试钉死。Kotlin 侧消息构造进 `BridgeProtocol`，与既有消息同层校验；
- 与 Markdown 模式的唯一流程差异 = **块来源**：Markdown 模式 JS 扫 DOM（`VISIBLE_BLOCKS` 上报），quickdoc 模式块清单由 Kotlin 直接给定，页面无扫描逻辑；后续 `CORE_STREAM`/`CORE_RESULT`/`DETAIL_*`/`CHAT_*`/`TTS_*` 消息**复用既有桥消息**（`DETAIL_REQUEST`/`PARSE_BLOCK`/`RETRY_SENTENCE`/`CHAT_ASK`/`FEEDBACK_REQUEST` 等，按现有 `parsePageMessage` 白名单路由），仅 documentId 换 quickdoc 命名空间；
- **两处已知非零改动**：① web 入口 `initialize()` 现每次清空 chat 停靠并 dispose 追问面板（`bootstrap-entry.ts`）——quickdoc 入口的换代语义要区分「换符号」（清空）与「同符号重开」（停靠保留），恢复机制复用 2026-11-25 的按句停靠 `Map`；② `PREVIEW_READY` 类初始化握手要适配 quickdoc 入口（页面 load 完成信号）。

**generation 双端校验照旧**：悬停切换符号 = 弹框 load 新内容 + generation 自增 + `cancelDocument`（含 `quickdoc:<...>:chat` 旁路命名空间，与 Markdown 侧 chat 取消闭环同款——`cancelDocument` 精确匹配，漏回收占并发槽）；JS 侧 `parseHostMessage` 丢弃非当前 generation 回调。

暂停（AUTH_FAILED `ProfilePauseRegistry`）、重试、并发去重等会话行为与 Markdown 侧同构，不另起一套。

## 8. 缓存与调度

**缓存零新增**：core 缓存键 = 规范化句文本 + `CORE_SCHEMA_VERSION` + `CORE_PROMPT_VERSION`（focus 位 null），detail 键同构——键里没有来源场景。同一句 Javadoc 文本与同一句 Markdown 文本命中同一条缓存：Markdown 里学过的句子悬停秒开；反过来 QuickDoc 里翻过的句子回 Markdown 预览同样命中。不新增 `translation` store（8-28 设计的独立翻译缓存随其方案一并废弃）。prompt 零改动（contextLabel 不进模型），缓存与契约零作废。

**调度新增一档优先级**（按 IntelliJ 端现有 `SchedulerPriority` 枚举）：

```text
USER_RETRY
> DETAIL_CLICK            （点击详解、追问、纠正——主动手势）
> QUICKDOC_HOVER          （悬停解析——被动交互，新档）
> ACTIVE_VISIBLE_CORE
> OTHER_VISIBLE_CORE
> ACTIVE_PREFETCH_CORE
```

`QUICKDOC_HOVER` 排在主动点击手势（`DETAIL_CLICK`）之后、可见预取之前：悬停是被动触发，不该压过用户主动点击的追问/详解；但弹框开着 = 用户视线在等，必须高于一切预取。不抢占已运行请求（1 请求 = 1 槽位照旧），`backgroundConcurrency` 留活口机制自然生效。无 `batchKey`、无跨请求合并——quickdoc 块的合批沿用 `MAX_SENTENCES_PER_REQUEST = 6` 切块。Markdown 会话与 quickdoc 会话共享同一调度器与并发上限。

## 9. 注释内容外发与隐私

发送给模型的仍是：句子原文（含占位符）+ core/detail prompt 结构（`contextLabel` 不进模型，仅弹框展示）。不发：完整源文件、方法体、项目路径、PSI offset、签名以外的 owner 身份。Javadoc 注释属于用户项目内容，与 Markdown 预览把页面正文发模型同级；`PRIVACY.md` 需同步补一段「编辑器悬停解析会把悬停符号的文档注释英文原文发送给活动模型」。功能级开关默认关闭、知情开启（见决策表）。

## 10. 安全不变量（在既有三条硬不变量之上新增）

1. **密钥不进 JCEF 弹框**：quickdoc 弹框与 Markdown 预览同门——API key 只存 PasswordSafe，经 `CredentialStore` 读取，永不进弹框加载的页面、bridge 消息、缓存或日志。`SecretIsolationTest` 扩展覆盖 quickdoc 宿主。
2. **generation 在 Kotlin/JS 双端校验**：悬停切换、弹框关闭、editor 换文件全部触发换代 + `cancelDocument`（含 chat 旁路命名空间）；JS 侧丢非当前 generation 消息。
3. **`org.intellij.plugins.markdown` 类型零接触**：quickdoc 链路不 import markdown 插件类型；Kotlin KDoc（若收入）的依赖只出现在 `editor/` 包的提取器文件，与 markdown 包「唯一依赖面」策略同构。
4. **悬停监听不进 EDT 热路径**：mouse-motion 回调只做 cheap 命中测试（防抖 + 目标缓存），PSI 解析与提取走 BGT。
5. **弹框资源回收**：editor 关闭 / project 关闭 / 插件卸载时 JCEF browser 与 Swing 壳必须释放（`Disposer` 树挂 project scope），防 Chromium 进程泄漏。

## 11. A1 前阻断验证（spike）

动工实现前先做一次性 spike（`feature/` 分支，产出决策记录不产正式代码）：

| # | 验证项 | 达标线 |
| --- | --- | --- |
| S1 | JBCefBrowser 实例复用下的弹框二次弹出延迟 | 命中同符号 ≤ 200ms（缓存秒开路径）；新符号首开原文骨架 ≤ 300ms |
| S2 | 弹框定位/遮挡/多显示器/失焦关闭/不抢焦点/滚出视口关闭 | 真机手动矩阵全过 |
| S3 | 悬停 → PSI 符号解析正确率（类/方法/字段/内部类/重载） | 真机抽样无错命中 |
| S4 | 与原生 documentation hint 双框并存的实际观感 | 不闪不叠不抖，或确认必须引导关闭原生 |
| S5 | mouse-motion 监听对编辑器输入性能的影响 | 打字无可感知延迟 |
| S6 | 验证（点入转聚焦）弹框内 JCEF 文本输入（追问/纠正打字、输入法、Esc/焦点回收） | 真机手动可正常输入与退出 |

任一项不达标：悬停自动触发降级为 Alt+T 显式（S4），或弹框改常驻 dock 工具窗（S1/S2 失败时回用户重新裁决形态）。

## 12. 测试策略

- **Kotlin 单测**：提取器（PsiDocComment fixture：主说明/标签/占位符/超限）、块清单序列化、quickdoc 会话生命周期（换代/取消/停靠恢复）、桥消息路由与白名单、调度优先级与槽位；
- **web 单测**（intellij-plugin 的 npm 工程）：quickdoc entry 初始化消息解析、块注册、generation 丢弃、卡片渲染复用组件的回归；
- **contracts 钉死**：`QUICKDOC_OPEN` 进协议契约测试（消息结构、必填字段、拒绝列表），与既有桥协议测试同层；
- **密钥隔离**：`SecretIsolationTest` 扩 quickdoc 宿主路径；
- **真机验收**：`.superpowers/acceptance/` 脚本（不提交），真模型验证悬停解析、缓存命中（与 Markdown 侧互命中）、切换不串页、追问对话。

## 13. 文档同步清单

实现时同步：`modules.md`（editor 包新文件）、`protocol.md`（QUICKDOC_OPEN 与宿主类型）、`model-pipeline.md`（无 prompt 变化，优先级新档）、`rendering.md`（弹框形态与生命周期）、`build-test-release.md`（spike 与验收矩阵）、`invariants.md`（第 10 节）、`PRIVACY.md`、`AGENTS.md`（编辑器侧触发与包边界约定）。

## 14. 实施顺序（批准后走 writing-plans 细化）

1. A1 前置：完成第 11 节 spike 并记录决策；
2. 提取层 + quickdoc 会话宿主 + 桥消息（TDD）；
3. web quickdoc entry（复用卡片组件，TDD）;
4. 悬停自动触发 + Alt+T 兜底触发层+ 弹框定位；
5. 调度优先级档位接入；
6. 真机验收 + 文档同步 + 双端门禁。
