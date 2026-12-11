# 编辑器悬停 QuickDoc 句法学习卡片 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 编辑器内悬停（或 Alt+T）命中带英文文档注释的 Java/Kotlin 符号时，弹出插件自建的 JCEF 卡片弹框，提供与 Markdown 预览一模一样的句法学习体验（译文卡片、成分划分、详解、追问、TTS）。

**Architecture:** 新增 `editor/` 包承载编辑器侧链路（悬停监听 → PSI 符号解析 → 注释提取 → JCEF 悬浮弹框），复用既有 `PreviewSession`/`AnalysisService`/`AnalysisCache`/调度器与 web 卡片前端；桥协议只增一条 Kotlin→JS 初始化载荷（`__englishSyntaxQuickdocOpen` 全局入口），既有桥消息零改动。prompt 与缓存键零改动（`contextLabel` 不进模型请求）。

**Tech Stack:** Kotlin + IntelliJ Platform 2025.1（Gradle IntelliJ Platform 2.x）、JCEF（JBCefBrowser/JBCefJSQuery）、TypeScript（rolldown IIFE bundle，vitest）、SQLite 既有缓存。

**Spec:** `docs/superpowers/specs/2026-12-11-editor-hover-syntax-card-design.md`（本计划从 spec 论证；执行者必须先读 spec）

## Global Constraints

- 实现工作在**独立 worktree**（`superpowers:using-git-worktrees`）里做，绝不直接在 main 写实现。
- API key 只存 PasswordSafe（`CredentialStore`），永不进弹框页面、bridge 消息、缓存、日志；QUICKDOC 载荷与全部新代码路径受 `SecretIsolationTest` 扩展覆盖。
- generation 在 Kotlin/JS 双端校验：换符号、弹框关闭、editor 换文件全部触发换代 + `cancelDocument`（必须含 `quickdoc:<previewId>-doc:chat` 旁路命名空间，`cancelDocument` 精确匹配）。
- `org.intellij.plugins.markdown` 类型零接触 quickdoc 链路；Java PSI（`com.intellij.java`）与 Kotlin KDoc（`org.jetbrains.kotlin`）的类型只允许出现在 `editor/` 包与 `actions/` 的 quickdoc action 文件里。
- **prompt 零改动**：不改 `Prompts.kt`，不升 `CORE_PROMPT_VERSION`/`DETAIL_PROMPT_VERSION`/`CORE_SCHEMA_VERSION`；`contextLabel` 只是弹框展示标签，不进任何模型请求。
- 调度不变量照旧：1 请求 = 1 槽位、不抢占运行中请求、`MAX_SENTENCES_PER_REQUEST = 6`、新档 `QUICKDOC_HOVER` 不进 `BACKGROUND_PRIORITIES`。
- quickdoc 功能开关默认关（`ProfileState.Data` 新字段默认 false）；未开启时悬停监听完全静默（不查缓存、不读凭据、不弹框）。
- 占位符形态固定为 `⟪CODE_<n>⟫`（U+27EA/U+27EB + CODE_ + 数字 + ⟫），模型可见且必须逐字保留；数量上限 `MAX_QUICKDOC_BLOCKS = 50`，整篇超限（合格文本 > 50,000 字符）跳过并提示。
- 注释提取只用公开 PSI API（`PsiDocCommentOwner` / `KDoc`），不反射、不依赖 `.ide.impl.` 内部包；生产代码静态守卫沿用 A0 探针模式。
- 提交信息用中文主题；每任务一次提交。
- 门禁（动了 intellij-plugin 后提交前必须全绿）：

```bash
(cd intellij-plugin && npm ci && npm test) \
  && ./gradlew :intellij-plugin:test :intellij-plugin:buildPlugin :intellij-plugin:verifyPluginProjectConfiguration
```

- 分词/分句复用 `language/` 包（`segmentBlock`/`tokenize`），不得在 quickdoc 链路自写切分逻辑。

## Review Focus

（spec 未明说、但最容易坑用户的五类输入/失败模式；每条已把测试归属到任务）

1. **换符号时迟到的模型响应污染新符号的卡片**——悬停 A 符号、响应回来时用户已悬停 B，B 的卡片不得闪现 A 的译文。测试：Task 8（host 换代后旧 generation 消息被丢弃、`cancelDocument` 被调用）+ Task 7（quickdoc-entry 对旧 generation host 消息丢弃）。
2. **非聚焦弹框里打不了字**（平台已知限制）——点入转聚焦后追问/纠正必须可输入、Esc 归还焦点、焦点在编辑器时弹框保持。测试：Task 9 聚焦状态机（fake）+ Task 1 spike S6 真机矩阵。
3. **JBCefBrowser 每次悬停新建 → 卡顿与 Chromium 进程泄漏**——弹框复用单实例、editor/project 关闭时 Disposer 释放。测试：Task 9（复用断言：二次 open 不新建 browser、dispose 后 browser 释放）。
4. **注释里的非自然语言进模型**——`@param` 的参数名、`{@code ...}`/`<pre>` 片段、`@since` 等标签不得成为待翻译句子。测试：Task 2（提取器：占位符替换、标签白名单、`@since` 排除）。
5. **无 docComment 的符号悬停与 Alt+T 误触发**——悬停无注释符号不弹框不请求；编辑器侧 Alt+T 在 `.md` 文件不得触发 quickdoc（预览侧 action 才管 .md）。测试：Task 10（update 文件门）+ Task 3/4（reader 对无 docComment 返回 null）。

## File Structure

新增（`intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/`，除非注明）：

| 文件 | 职责 |
| --- | --- |
| `DocCommentModel.kt` | 领域类型（`DocCommentSource`/`CommentBlock`/`CommentExtraction`）+ `JavaDocTextExtractor` 纯函数提取器 |
| `JavaPsiDocCommentReader.kt` | `PsiDocCommentOwner` → `DocCommentSource` 薄壳（唯一 Java PSI 依赖面） |
| `KotlinDocCommentReader.kt` | `KDoc` owner → `DocCommentSource` 薄壳（唯一 Kotlin KDoc 依赖面） |
| `QuickdocCardPopup.kt` | Swing 弹框 + JBCefBrowser 复用 + 焦点状态机 + 生命周期 |
| `QuickdocSessionHost.kt` | quickdoc 会话宿主：dispatcher 接线、块下发、换代/关闭回收 |
| `QuickdocHoverController.kt` | EditorMouseMotionListener + 防抖 + PSI 上溯 + 开关静默 + 双框检测 |

新增其它：

| 文件 | 职责 |
| --- | --- |
| `actions/ParseQuickdocSymbolAction.kt` | 编辑器侧 Alt+T 显式触发 |
| `web/quickdoc-entry.ts`（resources/web） | quickdoc 页面入口：`__englishSyntaxQuickdocOpen` 全局函数、块渲染、停靠语义 |
| `web/quickdoc.html`（resources/web） | 弹框页面壳 |
| `web/quickdoc-entry.test.ts` | web 入口单测 |

修改既有：

| 文件 | 改动 |
| --- | --- |
| `scheduler/RequestScheduler.kt` | `SchedulerPriority` + `QUICKDOC_HOVER`（rank 在 `DETAIL_CLICK` 之后） |
| `session/PreviewSession.kt` | 构造参数 `fixedPriority: SchedulerPriority? = null`，`priorityFor` 先取它 |
| `session/PreviewSessionConnector.kt` | 把 `connect()` 里的消息路由 `when` 抽成可复用函数 |
| `bridge/BridgeProtocol.kt` | `quickdocPayload(...)` 构造器 + `MAX_QUICKDOC_BLOCKS` |
| `resources/web/bridge.ts` | `parseQuickdocPayload` + `QuickdocPayload` 类型（键白名单） |
| `scripts/bundle-web.mjs` | 双 entry（bootstrap-entry / quickdoc-entry） |
| `settings/ProfileState.kt` | `quickdocHoverEnabled by property(false)` |
| `settings/EnglishSyntaxConfigurable.kt` | 开关 UI + 隐私说明 |
| `build.gradle.kts` | `bundledPlugin("com.intellij.java")` + `TestFrameworkType.Plugin.Java` + Kotlin 插件依赖 |
| `resources/META-INF/plugin.xml` | `<depends>` 两条 + quickdoc action 注册 |
| `src/test/.../integration/SecretIsolationTest.kt` | quickdoc 路径覆盖 |

---

### Task 1: Spike——JCEF 弹框与悬停可行性探针

**Files:**
- Create: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocPopupSpikeTest.kt`（探针，不合入 main）
- Create: `docs/superpowers/specs/2026-12-11-quickdoc-spike-decision.md`（决策记录，合入 main）

**Interfaces:**
- Produces: 决策记录，记录 S1–S6 每项「过/不过 + 载体结论」；后续 Task 9 的弹框载体（JBPopup vs JWindow）与防抖参数以它为准。

> 这是探索性任务：探针代码进 feature 分支（`feature/quickdoc-spike`），**只有决策记录合回 main**。不写正式测试、不 TDD、允许粗粝实现。

- [ ] **Step 1: 建 spike 分支与探针**

从 main 切 `feature/quickdoc-spike`。探针做成一个注册了 editor mouse-motion listener 的临时插件组件 + 复用单例 JBCefBrowser 的弹窗：悬停 Java 符号 500ms 后弹框加载一个空白 quickdoc.html，弹框非聚焦（`requestFocusEnabled=false`），点击后转聚焦。用 `./gradlew :intellij-plugin:runIde2025_1` 真机验证。

- [ ] **Step 2: 手动过 S1–S6 矩阵**

S1 二次弹出 ≤ 200ms / 首开原文骨架 ≤ 300ms；S2 定位/遮挡/多显示器/失焦关闭/不抢焦点/滚出视口关闭；S3 悬停 → PSI 符号解析（类/方法/字段/内部类/重载）无错命中；S4 与原生 documentation hint 双框并存观感；S5 打字无可感知延迟；S6 点入转聚焦后 JCEF 内可打字（追问输入框、中文输入法、Esc 归还焦点）。

- [ ] **Step 3: 写决策记录并合回 main**

`docs/superpowers/specs/2026-12-11-quickdoc-spike-decision.md`：逐项结论 + 弹框载体裁决（JBPopup/JWindow 二选一，写明理由）+ 发现的坑。仅将该文档 cherry-pick / 合并回 main，提交主题「docs: quickdoc 弹框 spike 决策记录」。

- [ ] **Step 4: 依结论回改 spec（如有偏差）**

若某项不达标触发了 spec 第 11 节的降级路径（悬停自动降级为 Alt+T、或弹框改工具窗），先改 spec 再继续后续任务；全部达标则本步为空操作。

---

### Task 2: 注释提取器纯函数（DocCommentModel + JavaDocTextExtractor）

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/DocCommentModel.kt`
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/JavaDocTextExtractorTest.kt`

**Interfaces:**
- Produces（后续 Task 3/4/6/8 都依赖，签名逐字）:

```kotlin
data class DocCommentSource(val sections: List<DocSection>)

sealed interface DocSection {
  data class Description(val paragraphs: List<String>) : DocSection
  data class Tag(val name: String, val label: String?, val paragraphs: List<String>) : DocSection
}

data class CommentBlock(val blockId: String, val text: String, val contextLabel: String?)

data class CommentExtraction(val blocks: List<CommentBlock>, val skipped: Boolean, val skipReason: String?)

object JavaDocTextExtractor {
  const val MAX_QUICKDOC_BLOCKS = 50
  const val MAX_QUICKDOC_TOTAL_CHARACTERS = 50_000
  fun extract(source: DocCommentSource, symbolKey: String): CommentExtraction
}
```

- 规则（spec 第 5 节）：`Description` 每段一块（`contextLabel = null`）；`Tag` 仅白名单 `param`/`return`/`throws`/`exception`/`deprecated`，`label` 只进 `contextLabel`（`param: timeout` / `throws: IOException` / `return` / `deprecated`）不进正文；`@since`/`@author`/`@version`/`@see`/未知标签丢弃；无正文段落的标签不产块；`⟪CODE_<n>⟫` 占位符在段文本内原样保留（占位符替换发生在 Task 3/4 的 reader 层——reader 把 `{@code x}`/`<code>` 内容替换为占位符后装进 `DocCommentSource`）；块总数 > 50 或合格文本 > 50,000 字符 → `skipped=true` + `skipReason`（「注释过长，未解析」），`blocks` 为空。
- **blockId = `<symbolKey>-b<序号>`，用 symbolKey（跨弹框稳定）而非 previewId（每次弹框唯一）**——chat 停靠按 sentenceId 键（blockId 派生），前缀不稳定会让「同符号重开恢复历史」失效。`symbolKey` 的生成形态在 Task 10（controller 上溯 PSI 时产出）。

- [ ] **Step 1: 写失败测试**

`JavaDocTextExtractorTest`（纯 JVM JUnit5，无平台依赖）。覆盖：主说明多段 → 多块且 blockId 前缀为传入 symbolKey；`@param` 标签 → `contextLabel="param: timeout"` 且正文不含 "timeout"；`@since` 丢弃；`@param` 无正文不产块；51 块 → skipped；占位符 `⟪CODE_0⟫` 原样保留在块文本中。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.JavaDocTextExtractorTest"`
Expected: 编译失败（类型不存在）。

- [ ] **Step 3: 实现 `DocCommentModel.kt`**

纯数据 + 纯函数，无 IntelliJ 平台 import。`extract` 是一次折叠遍历：按 `sections` 顺序累计块、字符数、超限即整体短路。

- [ ] **Step 4: 跑测试确认通过**

Run: 同 Step 2。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/DocCommentModel.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/JavaDocTextExtractorTest.kt
git commit -m "feat(editor): 注释提取器纯函数(块清单/标签白名单/超限门)"
```

---

### Task 3: Java PsiDocComment reader

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/JavaPsiDocCommentReader.kt`
- Modify: `intellij-plugin/build.gradle.kts`（依赖声明）
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/JavaPsiDocCommentReaderTest.kt`

**Interfaces:**
- Consumes: Task 2 的 `DocCommentSource`/`DocSection`。
- Produces:

```kotlin
data class ReadDocComment(val source: DocCommentSource, val signature: String)

object JavaPsiDocCommentReader {
  fun read(owner: com.intellij.psi.PsiDocCommentOwner): ReadDocComment?
  // 内部：{@code x} / <code>x</code> / <pre>..</pre> → ⟪CODE_n⟫ 占位符（n 按出现序）
  //       description section 每个顶层段落一个字符串；tag 段落合并为 List<String>
  //       signature：owner 自排版等宽签名一行（名称 + 参数类型列表 + 返回类型；字段只名称 + 类型）
}
```

- 依赖声明（与 A0 探针分支验证过的组合一致）：`build.gradle.kts` 的 `intellijPlatform { ... }` 加 `bundledPlugin("com.intellij.java")` 与 `testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Plugin.Java)`。

- [ ] **Step 1: 加 gradle 依赖并写失败测试**

测试基类 `LightJavaCodeInsightFixtureTestCase`（JUnit3 vintage，A0 探针先例）。fixture：`myFixture.addClass(...)` 建 Java 源，`@Language("JAVA")` 文本含 Javadoc（主说明两段、`@param`、`@return`、`{@code}`、`@since`）。断言：`read(owner)` 输出段落切分正确、`{@code Foo}` 被替换成 `⟪CODE_0⟫`、`@param timeout` 的 label 提取、`signature` 为「方法名(参数类型列表)返回类型」形态、无 docComment 的类返回 null。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.JavaPsiDocCommentReaderTest"`
Expected: 编译失败（Reader 不存在）。

- [ ] **Step 3: 实现 `JavaPsiDocCommentReader.kt`**

`owner.docComment?.descriptionElements`（`PsiDocTag` 与 description 节点遍历）；HTML 片段替换用轻量正则处理 `{@code …}`/`{@link …}`/`<code>`/`<pre>`（reader 输入已是注释文本片段，不引 HTML parser——YAGNI，注释内联标记集合封闭）。本文件是**唯一**允许 import `com.intellij.psi.*` Java 类型的提取器（KDoc/Java PSI 边界不变量）。

- [ ] **Step 4: 跑测试确认通过 + 跑全量 intellij 测试防回归**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS（含既有全部测试）。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/build.gradle.kts intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/JavaPsiDocCommentReader.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/JavaPsiDocCommentReaderTest.kt
git commit -m "feat(editor): Java PsiDocComment reader(占位符替换/段落切分)"
```

---

### Task 4: Kotlin KDoc reader

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/KotlinDocCommentReader.kt`
- Modify: `intellij-plugin/build.gradle.kts`（Kotlin 插件依赖）、`intellij-plugin/src/main/resources/META-INF/plugin.xml`（`<depends>org.jetbrains.kotlin</depends>`）
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/KotlinDocCommentReaderTest.kt`

**Interfaces:**
- Produces:

```kotlin
object KotlinDocCommentReader {
  fun read(owner: org.jetbrains.kotlin.psi.KtDeclaration): ReadDocComment?
  // docComment?.kdoc → KDocSection：默认段段落 → Description；KDocTag(name, subject?) → Tag
  // signature 同 Java reader 形态（Kotlin 语法：fun 名(参数: 类型): 返回类型）
}
```

- 依赖：`bundledPlugin("org.jetbrains.kotlin")`；plugin.xml 加 `<depends>org.jetbrains.kotlin</depends>`（与 markdown 依赖同款硬声明策略）。Kotlin fixture 测试若 `TestFrameworkType.Plugin.Java` 路线不可用，退化方案：测试内用 `KtPsiFactory` 手工构造 KDoc PSI 再调 `read`（纯 JVM + Kotlin 插件 classpath）。

- [ ] **Step 1: 写失败测试**

KDoc fixture（KDoc 解析树：`KDocSection.getDefaultTags`/`getTags`，`KDocTag.getName`/`getSubject`）。断言与 Task 3 同构：默认段两段 → Description 两段；`@param timeout` → Tag(name="param", label="timeout")；`@since` 丢弃交给提取器；无 KDoc 返回 null；`` ``` 代码块`` 与 `` `code` `` 替换占位符。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.KotlinDocCommentReaderTest"`
Expected: 编译失败。

- [ ] **Step 3: 实现 `KotlinDocCommentReader.kt`**

KDoc 文本经 `KDocSection` 结构化读取；markdown 内联 code（`` `x` ``）与围栏块替换为占位符（n 延续全局序）。

- [ ] **Step 4: 跑测试确认通过**

Run: 同 Step 2。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/build.gradle.kts intellij-plugin/src/main/resources/META-INF/plugin.xml \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/KotlinDocCommentReader.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/KotlinDocCommentReaderTest.kt
git commit -m "feat(editor): Kotlin KDoc reader(与 Java reader 同构)"
```

---

### Task 5: 调度优先级新档 QUICKDOC_HOVER + PreviewSession fixedPriority

**Files:**
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/scheduler/RequestScheduler.kt:17-41`
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/PreviewSession.kt`（构造参数与 `priorityFor`）
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/scheduler/RequestSchedulerTest.kt`（补断言）

**Interfaces:**
- Produces: `SchedulerPriority.QUICKDOC_HOVER`（枚举序在 `DETAIL_CLICK` 之后、`ACTIVE_VISIBLE_CORE` 之前；`PRIORITY_RANK` 值 0..5 顺延）；`PreviewSession` 构造新增 `private val fixedPriority: SchedulerPriority? = null`（默认 null = 现行为不变）。Task 8 将以 `fixedPriority = SchedulerPriority.QUICKDOC_HOVER` 创建 quickdoc 会话。
- `BACKGROUND_PRIORITIES` 不变（`QUICKDOC_HOVER` 非后台档——`backgroundConcurrency` 活口机制照旧只看 `ACTIVE_PREFETCH_CORE`）。

- [ ] **Step 1: 写失败测试**

`RequestSchedulerTest` 补：①`QUICKDOC_HOVER` 请求与 `ACTIVE_VISIBLE_CORE` 同队时先出队；与 `DETAIL_CLICK` 同队时后出队；②`QUICKDOC_HOVER` 不在后台并发限制集合内（后台满、前台有空时照常运行）。`PreviewSession` 侧（既有 session 测试文件补一条）：`fixedPriority` 非空时 enqueue 的请求优先级为该值。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.scheduler.RequestSchedulerTest"`
Expected: 编译失败（`QUICKDOC_HOVER` 不存在）。

- [ ] **Step 3: 实现**

枚举加值 + `PRIORITY_RANK` 全量重排（`USER_RETRY=0, DETAIL_CLICK=1, QUICKDOC_HOVER=2, ACTIVE_VISIBLE_CORE=3, OTHER_VISIBLE_CORE=4, ACTIVE_PREFETCH_CORE=5`）+ `PreviewSession.priorityFor` 首行 `fixedPriority ?: when {...}`。既有测试若钉了旧 rank 数值，同步改断言（行为不变，仅档位插入）。

- [ ] **Step 4: 跑全量测试确认通过**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/scheduler/RequestScheduler.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/PreviewSession.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/scheduler/RequestSchedulerTest.kt
git commit -m "feat(scheduler): QUICKDOC_HOVER 档位(点击手势后/预取前)+会话固定优先级"
```

---

### Task 6: 桥载荷双端（quickdocPayload 序列化/解析）

**Files:**
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/bridge/BridgeProtocol.kt`
- Modify: `intellij-plugin/src/main/resources/web/bridge.ts`
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/bridge/BridgeProtocolTest.kt` + `intellij-plugin/src/main/resources/web/bridge.test.ts`

**Interfaces:**
- Consumes: Task 2 的 `CommentBlock`、Task 3/4 的 `signature`。
- Produces:

```kotlin
// BridgeProtocol.kt
fun quickdocPayload(symbolKey: String, signature: String, blocks: List<CommentBlock>): JsonObject
// 顶层恰三键：symbolKey(非空 string)、signature(非空 string)、blocks(JsonArray)
// 每块 JsonObject 恰三键：blockId(非空 string)、text(非空 string, ≤ MAX_BLOCK_TEXT)、
// contextLabel(string | 缺席 = null)；块数 ≤ MAX_QUICKDOC_BLOCKS；违规抛 IllegalArgumentException
```

```ts
// bridge.ts
export interface QuickdocPayload {
  symbolKey: string
  signature: string
  blocks: Array<{ blockId: string; text: string; contextLabel: string | null }>
}
export function parseQuickdocPayload(value: unknown): QuickdocPayload | null
// 键白名单 + 同上限同规则；任何多余键/非法值/超限返回 null（与 parsePageMessage 同款防线）
```

- 载荷不进 `parseHostMessage`/`parsePageMessage`——它经 executeJavaScript 全局函数实参传递（Task 7 的 `__englishSyntaxQuickdocOpen`），但**形状校验两端同构**，`forbiddenKeys`（apiKey/headers/baseUrl）沿用：载荷构造侧同样拒绝这些键。

- [ ] **Step 1: 写双端失败测试**

Kotlin `BridgeProtocolTest`：合法载荷序列化往返（symbolKey/signature/blocks 三键）；`contextLabel = null` 时键缺席；多余键/空 blockId/空 symbolKey/超长 text/51 块 → 拒绝。web `bridge.test.ts`：同组向量（与 Kotlin 侧逐字段镜像——两侧各放同一份 fixture 值）；`parseQuickdocPayload` 对 `null`/非对象/坏块返回 null。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.bridge.BridgeProtocolTest"` 与 `cd intellij-plugin && npm test -- bridge.test`
Expected: 双双编译失败/用例红。

- [ ] **Step 3: 双端实现**

Kotlin `buildJsonObject`（顶层键序 symbolKey/signature/blocks；块键序 blockId/text/contextLabel，null 省键）；web 侧 `parseQuickdocPayload` 与 `PAGE_KEYS_BY_TYPE` 风格一致的白名单解析。共享向量建议放 `shared-fixtures/quickdoc-payload.json`（双端消费，参照 `segmenter-vectors.json` 先例）——若判断不值得引入新 fixture 文件，允许两侧各自内联同值向量，但值必须逐字节一致并在两侧注释互指。

- [ ] **Step 4: 双端跑测试确认通过**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.bridge.BridgeProtocolTest"` 与 `cd intellij-plugin && npm test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/bridge/BridgeProtocol.kt \
  intellij-plugin/src/main/resources/web/bridge.ts \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/bridge/BridgeProtocolTest.kt \
  intellij-plugin/src/main/resources/web/bridge.test.ts
git commit -m "feat(bridge): quickdoc 块载荷双端构造/解析(键白名单同构)"
```

---

### Task 7: web quickdoc 入口（quickdoc-entry.ts + 页面 + 双 entry 打包）

**Files:**
- Create: `intellij-plugin/src/main/resources/web/quickdoc-entry.ts`
- Create: `intellij-plugin/src/main/resources/web/quickdoc.html`
- Create: `intellij-plugin/src/main/resources/web/quickdoc-entry.test.ts`
- Modify: `intellij-plugin/scripts/bundle-web.mjs`

**Interfaces:**
- Consumes: Task 6 的 `parseQuickdocPayload`；既有 `render.ts`/`bridge.ts` 的卡片渲染与 `postToHost`。
- Produces（全局入口，Kotlin 侧 Task 8/9 调用）:

```ts
function quickdocOpen(previewId: string, generation: number, payloadJson: string): void
window.__englishSyntaxQuickdocOpen = quickdocOpen
```

- 行为（spec 第 6/7 节）：①更新页面 state（previewId/generation——`parseHostMessage` 等值门因此生效）；②`parseQuickdocPayload` 解析失败 → 停止（保持空白页 + 控制台错误）；③成功 → 顶部渲染一行等宽**签名行**（payload.signature，textContent 路线）+ 在容器渲染块卡片（复用 markdown 卡片渲染组件；若 `render.ts` 与「替换正文 DOM」耦合过紧，允许在 quickdoc-entry 里写薄适配层组装卡片容器，但卡片视觉与成分点击/详解交互不得分叉）；④payload.symbolKey 与上次不同 → 清空 chat 停靠 `Map`（换符号）；相同 → 保留（同符号重开恢复，`conversationId` 按既有机制新铸）；⑤渲染完成后 `postToHost({ version: BRIDGE_VERSION, type: "PREVIEW_READY", previewId, generation })`——Task 8 在收到它后才下发块给会话；⑥占位符 `⟪CODE_n⟫` 渲染为 `<code>` 等宽文本（原样文本替换，无 HTML 注入——textContent 路线）。
- 卡片交互（成分点击 → `DETAIL_REQUEST`、重试 → `RETRY_SENTENCE`、追问 → `CHAT_ASK`、纠正 → `FEEDBACK_REQUEST`、朗读 → `TTS_*`）全部复用既有页面消息通道与 `parseHostMessage` generation 等值门。
- `quickdoc.html`：空容器 + `<script src="quickdoc-bundle.js">`（bundle 产物名由 bundle-web.mjs 定：`quickdoc-bundle.js`，IIFE name `EnglishSyntaxQuickdoc`）。
- `bundle-web.mjs`：改为 `await build({...bootstrap-entry})` + `await build({...quickdoc-entry})` 两次构建（或一次多 input，输出两个 IIFE——按 rolldown API 取顺手的形态，产出两文件）。

- [ ] **Step 1: 写失败测试（vitest）**

`quickdoc-entry.test.ts`：合法载荷 → 签名行 + 块容器渲染出卡片骨架（句文本在场）+ `PREVIEW_READY` 已 post；坏载荷 → 不渲染不 post；换 `symbolKey` → 停靠 Map 清空；同 `symbolKey` 重开 → 保留；旧 `generation` 的 host 消息被 `parseHostMessage` 丢弃（直接测 state 等值行为）；占位符渲染为 `<code>`。测试环境沿既有 web 测试基建（happy-dom + fake postToHost——参照 `bootstrap-lifecycle.test.ts`/`preview.test.ts` 的 fake 模式）。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd intellij-plugin && npm test -- quickdoc-entry`
Expected: 模块不存在/用例红。

- [ ] **Step 3: 实现 quickdoc-entry.ts + quickdoc.html + bundle 双 entry**

- [ ] **Step 4: 跑测试确认通过 + 打包验证**

Run: `cd intellij-plugin && npm test` 再 `node scripts/bundle-web.mjs`（或 npm script 先例）确认产出 `bundle.js` 与 `quickdoc-bundle.js` 两文件且 HTML 引用正确。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/resources/web/quickdoc-entry.ts intellij-plugin/src/main/resources/web/quickdoc.html \
  intellij-plugin/src/main/resources/web/quickdoc-entry.test.ts intellij-plugin/scripts/bundle-web.mjs
git commit -m "feat(web): quickdoc 弹框页面入口(块渲染/停靠语义/占位符还原)"
```

---

### Task 8: QuickdocSessionHost（会话宿主 + 路由复用抽取）

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocSessionHost.kt`
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/PreviewSessionConnector.kt`（抽公共路由）
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocSessionHostTest.kt`

**Interfaces:**
- Consumes: `PreviewSessionManager`（ob/start/disposePreview/onGenerationChanged/setActive）、Task 2 `CommentBlock`、Task 5 `fixedPriority`、Task 6 `quickdocPayload`、markdown connector 的 `when(message)` 路由。
- Produces:

```kotlin
class QuickdocSessionHost(private val manager: PreviewSessionManager) {
  /** 弹框打开（新 previewId）+ dispatcher 接线。返回当前会话句柄。 */
  fun open(
    previewId: String,
    symbolKey: String,
    blocks: List<CommentBlock>,
    send: HostSender,
    onPageMessage: (JsonObject) -> Unit,
  ): QuickdocHandle

  interface QuickdocHandle {
    /** JS 页面就绪（收到 PREVIEW_READY）后由宿主调用：把块交给会话（onVisibleBlocks）。 */
    fun onPageReady()
    /** 弹框内悬停换符号：generation+1 + cancelDocument(含 :chat) + 新载荷下发给页面。 */
    fun switchSymbol(symbolKey: String, signature: String, blocks: List<CommentBlock>)
    /** 弹框关闭：stop 会话 + disposePreview（chat 命名空间取消走 manager 长命 scope 既有路径）。 */
    fun close()
  }
}
```

- 流程（时序硬约束）：`open()` 内先 `manager.start(previewId, sender, blockRequester = { /* quickdoc 无扫描，恒空操作 */ })`，再接线 dispatcher；块**不**立刻进会话——页面 load 完、JS `quickdocOpen` 执行、`PREVIEW_READY` 回来触发 `onPageReady()` 时才 `session.onVisibleBlocks(blocks.map { it.blockId to it.text }, offscreen = false)`。会话创建必须带 `fixedPriority = SchedulerPriority.QUICKDOC_HOVER`（`PreviewSessionManager` 加 `obtainQuickdoc(previewId, sender, blockRequester)` 重载，内部传 `fixedPriority`，markdown 路径零改动）。
- **同符号重开为何无需 replay 通路**：spec 第 7 节「`registerFresh` 对 READY 不放行、需补 replay」的顾虑只适用于**同会话内重扫**；本设计会话粒度 = 每次弹框打开新建会话，句子全新注册（无 READY 历史），core 缓存命中即秒回 READY——「缓存秒开」由既有缓存查询自然成立，不新增 replay 机制。
- 路由抽取：`PreviewSessionConnector.connect()` 里的 `when (message) { ... }` 大段抽成 `internal fun routePageMessage(session: PreviewSession, message: PageMessage)`（同包或 session 包内新文件 `SessionMessageRouter.kt`），markdown connector 与 quickdoc host 共用；markdown 侧行为零变化（既有 connector 测试是回归防线）。
- `switchSymbol`：调 `manager.onGenerationChanged(previewId, generation+1)`（会话内做 STALE/取消），并经 `send` 通道让弹框页面执行 `__englishSyntaxQuickdocOpen(previewId, newGeneration, payload)` 新代次载荷（页面侧旧代次 host 消息被等值门丢弃）。

- [ ] **Step 1: 写失败测试**

`QuickdocSessionHostTest`（fake manager/analysis/sender——参照 `integration/TtsStubAnalysisHolder` 与 connector 测试先例）。覆盖：①open 后块不进会话，onPageReady 后进（`onVisibleBlocks` 收到 `(blockId, text)` 对）；②switchSymbol 后旧 generation 的 host 消息被页面丢弃（sender 收到的 quickdocOpen 载荷 generation=+1）且 `cancelDocument("$previewId-doc")` 与 `"$previewId-doc:chat"` 被调用；③close 走 `disposePreview`（manager 层 fake 断言）；④dispatcher 收到坏 JSON（parse 失败）静默丢弃；⑤路由复用：`PARSE_BLOCK`/`CHAT_ASK` 等消息从 dispatcher 到 session 方法调用（经抽出的 router）。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.QuickdocSessionHostTest"`
Expected: 编译失败。

- [ ] **Step 3: 实现**

先抽 `SessionMessageRouter`（纯移动代码，markdown connector 测试保持绿），再实现 host。`PreviewSessionManager` 加 `obtainQuickdoc` 重载（构造 PreviewSession 传 `fixedPriority = SchedulerPriority.QUICKDOC_HOVER`）。

- [ ] **Step 4: 跑全量测试确认通过（markdown 侧零回归）**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocSessionHost.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/PreviewSessionConnector.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/SessionMessageRouter.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/session/PreviewSessionManager.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocSessionHostTest.kt
git commit -m "feat(editor): quickdoc 会话宿主(块下发时序/换代回收/路由复用)"
```

---

### Task 9: QuickdocCardPopup（Swing 弹框 + JCEF 复用 + 焦点状态机）

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocCardPopup.kt`
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocCardPopupTest.kt`

**Interfaces:**
- Consumes: Task 7 的 `__englishSyntaxQuickdocOpen` 页面入口（经 executeJavaScript 调用）、Task 8 的 `QuickdocHandle`、`JBCefApp.isSupported()`、Task 1 spike 决策记录的载体裁决。
- Produces:

```kotlin
class QuickdocCardPopup(
  private val editor: Editor,
  private val onOpen: (previewId: String, symbolKey: String) -> Unit,   // host.open / switchSymbol 接线
  private val onClose: (previewId: String) -> Unit,                      // host.close 接线
) {
  fun show(symbolKey: String, payloadJson: String, anchor: VisualPosition)  // 复用实例换内容
  fun hide()
  fun dispose()  // editor/project 关闭回收（Disposer 树）
}
```

- 弹框载体依 Task 1 决策记录（默认假设：非模态 `JBPopup` 或 `JWindow`，`requestFocusEnabled=false`）；尺寸初值 480×400、Swing 层支持拖拽缩放（spec 第 6 节）。`JBCefBrowser` **每 editor 单例复用**（首建后 `loadURL(quickdoc.html)` 常驻，换符号不重建 browser 只重跑 `quickdocOpen`）；JS→Kotlin 通道 `JBCefJSQuery`（markdown 面板同款公开 API，无反射）。
- 焦点状态机（spec 决策表）：初始非聚焦；点击弹框内容区 → 转聚焦（JCEF 可打字）；`Esc` 或点编辑器 → 归还焦点且弹框保持；关闭手势 = 鼠标移出弹框与锚定符号（未聚焦时）或 editor 失活。
- 传输抽象沿 `HostMessageTransport` 先例：`executeJavaScript` 走 `transport.post(...)`，测试注入 fake。

- [ ] **Step 1: 写失败测试（fake browser/transport）**

`QuickdocCardPopupTest`：①`show` 两次（同符号不同符号）只创建一次 browser 实例（fake 计数）；②第二次 `show` 触发 `quickdocOpen` 载荷执行（fake transport 记录 executeJavaScript 调用，含新 generation）；③`hide()` 不销毁 browser、`dispose()` 销毁（fake 生命周期断言）；④JCEF 不可用（注入 `jcefSupported=false`）→ `show` 静默 + 通知一次。Swing 组件构建在测试环境不可行时，把「实例复用/载荷时序/生命周期」抽成可注入的纯逻辑类测（UI 壳薄到不测，真机行为归 spike/验收）。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.QuickdocCardPopupTest"`
Expected: 编译失败。

- [ ] **Step 3: 实现**

browser 池（editor → popup 实例）、Disposer 挂 editor（`Disposer.register(editor, popup)` 或 project scope）、onLoadEnd 后执行 `window.__englishSyntaxQuickdocOpen(...)`（幂等守卫 `__englishSyntaxLoaded` 同 markdown 先例）。

- [ ] **Step 4: 跑测试确认通过**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocCardPopup.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocCardPopupTest.kt
git commit -m "feat(editor): quickdoc JCEF 弹框(browser 复用/焦点状态机/生命周期)"
```

---

### Task 10: 悬停触发层 + Alt+T Action + plugin.xml 注册

**Files:**
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocHoverController.kt`
- Create: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/actions/ParseQuickdocSymbolAction.kt`
- Modify: `intellij-plugin/src/main/resources/META-INF/plugin.xml`
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocHoverControllerTest.kt`

**Interfaces:**
- Consumes: Task 3/4 的 reader、Task 2 提取器、Task 8 host、Task 9 popup、`ProfileState.quickdocHoverEnabled`（Task 11 落设置，本任务先经注入的 `enabled: () -> Boolean` 读，Task 11 接线真实现）。
- Produces:

```kotlin
class QuickdocHoverController(
  private val manager: PreviewSessionManager,
  private val enabled: () -> Boolean,
  private val hoverDelayMillis: Long = 500,
) {
  fun install(project: Project)      // EditorFactory.eventMulticaster 加 EditorMouseMotionListener
  fun dispose()                       // 注销
  /** 悬停目标解析（纯函数,可测）：offset → PsiDocCommentOwner/KtDeclaration or null */
  internal fun resolveTarget(psiFile: PsiFile, offset: Int): Any?
}
```

- 悬停路径：mouse-move → cheap 命中（offset 与上次相同即返回，防抖）→ `PsiDocumentManager` commit → `resolveTarget`（BGT/`invokeAndWait` read action）→ reader+extractor 出块 → popup.show。PSI 解析**不在 EDT 热路径**（motion 回调只排防抖任务）。
- **symbolKey 生成形态**（blockId 稳定性的根源）：`SHA-256(virtualFile.url + owner 限定名 + 参数类型列表).take(16)`（字段无参数类型段；重载方法因此 symbolKey 不同、不互相串停靠）。controller 里 `symbolKeyOf(owner)` 实现，产出后传给 extractor（blockId 前缀）与 `quickdocPayload`。
- 悬停解析产物流：`resolveTarget` → `read(owner): ReadDocComment` → `extract(source, symbolKey): CommentExtraction`（skipped 时通知「注释过长，未解析」不弹框）→ `quickdocPayload(symbolKey, signature, blocks)` → popup.show。
- 开关未开启：install 时不挂 listener（或 listener 首查开关即返回——取前者，零开销）；Alt+T action `update()` 直接 `enabled=false`。
- 双框检测：首次悬停弹出时检测原生 documentation hint 可见（`HintsConfiguration` 公开 API 读「Show quick documentation on hover」设置项）→ 若两者同时开，弹一次性通知引导关闭原生项（不代改设置）。
- `ParseQuickdocSymbolAction`：`update()` 门 = `file.fileType` 是 Java 或 Kotlin（**`.md` 归预览侧 `ParseHoveredBlockAction`，文件类型不重叠所以快捷键不真冲突**）+ `enabled()` 开关；`actionPerformed` 取 caret 偏移（非鼠标位置）走同一 `resolveTarget` → 弹框。plugin.xml 注册 `alt T` keymap 与 group「句法学习」内。

- [ ] **Step 1: 写失败测试**

`QuickdocHoverControllerTest`：①防抖（同 offset 重复 mouse-move 只解析一次——fake 时钟）；②`resolveTarget`（用 Task 3 的 Java fixture：悬停方法名内 → 该方法 owner；悬停无注释声明 → null；悬停普通语句 → null）；③`enabled=false` 时 install 后无任何解析发生；④目标切换（A→B offset）触发 `switchSymbol`（host fake 断言）而非新弹框；⑤同符号重复悬停 → 不换代会话（popup 复用路径）。action 的 update 门写成纯函数测（fileType 集合断言）。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.editor.QuickdocHoverControllerTest"`
Expected: 编译失败。

- [ ] **Step 3: 实现 + plugin.xml 注册**

- [ ] **Step 4: 跑全量测试确认通过**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/editor/QuickdocHoverController.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/actions/ParseQuickdocSymbolAction.kt \
  intellij-plugin/src/main/resources/META-INF/plugin.xml \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/editor/QuickdocHoverControllerTest.kt
git commit -m "feat(editor): 悬停自动+Alt+T 触发层(防抖/开关静默/文件门)"
```

---

### Task 11: 设置开关 + 依赖收口

**Files:**
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/settings/ProfileState.kt`
- Modify: `intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/settings/EnglishSyntaxConfigurable.kt`
- Modify: `intellij-plugin/src/main/resources/META-INF/plugin.xml`（`<depends>com.intellij.modules.java</depends>` 补漏则补——Task 3/4 若已声明则跳过）
- Test: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/settings/EnglishSyntaxConfigurableQuickdocTest.kt`

**Interfaces:**
- Produces: `ProfileState.Data.quickdocHoverEnabled by property(false)`；设置页「编辑器悬停文档注释翻译」开关 + 说明文案（「开启后，鼠标悬停带英文 Javadoc/KDoc 的符号会把注释英文原文发送给活动模型并显示句法学习卡片，可能产生模型调用费用；悬停、快捷键仅在开启后生效」）；`QuickdocHoverController` 的 `enabled` 接线真实现（`ProfileState` service 读取）。

- [ ] **Step 1: 写失败测试**

参照 `EnglishSyntaxConfigurableTtsTest` 先例：开关默认关；勾选 → state 持久化字段翻转；说明文案含「发送给活动模型」字样（隐私知情文案钉死）。

- [ ] **Step 2: 跑测试确认失败**

Run: `./gradlew :intellij-plugin:test --tests "dev.codetui.englishsyntax.settings.EnglishSyntaxConfigurableQuickdocTest"`
Expected: 编译失败。

- [ ] **Step 3: 实现 state 字段 + UI + controller 接线**

- [ ] **Step 4: 跑全量测试确认通过**

Run: `./gradlew :intellij-plugin:test`。Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/settings/ProfileState.kt \
  intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/settings/EnglishSyntaxConfigurable.kt \
  intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/settings/EnglishSyntaxConfigurableQuickdocTest.kt
git commit -m "feat(settings): quickdoc 悬停翻译开关(默认关/知情文案)"
```

---

### Task 12: 密钥隔离扩展 + 真机验收 + 文档同步

**Files:**
- Modify: `intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/integration/SecretIsolationTest.kt`
- Modify: `docs/architecture/modules.md`、`docs/architecture/protocol.md`、`docs/architecture/model-pipeline.md`、`docs/architecture/rendering.md`、`docs/architecture/build-test-release.md`、`docs/architecture/invariants.md`、`PRIVACY.md`、`CHANGELOG.md`、根 `AGENTS.md`（编辑器侧触发与包边界约定一节）

**Interfaces:**
- Consumes: 全部前序任务的产物。

- [ ] **Step 1: 扩展 SecretIsolationTest**

quickdoc 路径全链路（host.open/switchSymbol 的 send 载荷、quickdocPayload 序列化产物、popup 的 executeJavaScript 脚本串）断言不含 apiKey/headers/baseUrl（fake profile 注入真密钥后跑断言——沿既有 SecretIsolationTest 模式）。

- [ ] **Step 2: 跑门禁**

```bash
(cd intellij-plugin && npm ci && npm test) \
  && ./gradlew :intellij-plugin:test :intellij-plugin:buildPlugin :intellij-plugin:verifyPluginProjectConfiguration
```

Expected: 全绿（Plugin Verifier 重点看 `com.intellij.java`/`org.jetbrains.kotlin` 依赖与内部 API 零告警）。

- [ ] **Step 3: 真机验收（.superpowers/acceptance/，不提交）**

`source ~/.secrets && node .superpowers/acceptance/quickdoc-hover-acceptance.mjs` 或真 IDE 手动矩阵：悬停解析（Java/Kotlin 类、方法、字段、`@param` 块、占位符）、缓存互命中（Markdown 学过的句子悬停秒开）、换符号不串页（迟到响应丢弃）、追问对话（点入聚焦打字）、同符号重开恢复历史、开关关闭全静默、无注释符号不弹、JCEF 不可用提示。

- [ ] **Step 4: 文档同步**

按 spec 第 13 节清单逐份改：`modules.md`（editor 包 + web 新文件 + 修改文件）、`protocol.md`（quickdoc 载荷与全局入口、不进 parseHostMessage 的豁免理由）、`model-pipeline.md`（优先级新档、prompt 零改动声明）、`rendering.md`（弹框形态/焦点状态机/生命周期）、`build-test-release.md`（spike 与验收矩阵、依赖声明）、`invariants.md`（spec 第 10 节五条 + 本计划 Global Constraints 的包边界）、`PRIVACY.md`（注释外发范围/费用/默认关）、`CHANGELOG.md`（新增功能，未发布条目）。跑 `cd chrome-plugin && npm run docs:drift` 按提示核对（docs:drift 按 intellij 改动反查）。

- [ ] **Step 5: Commit**

```bash
git add intellij-plugin/src/test/kotlin/dev/codetui/englishsyntax/integration/SecretIsolationTest.kt \
  docs/architecture/ PRIVACY.md CHANGELOG.md AGENTS.md
git commit -m "test(docs): quickdoc 密钥隔离扩展+架构文档同步"
```

---

## 执行提示（对执行者）

- Task 1 的 spike 是唯一非 TDD 任务；其余任务严格「红→绿→提交」。
- Task 3/4 的 PSI fixture 基类若遇 classpath 问题，先看 `feature/a0-java-doc-probe` 分支 `DocumentationApiFeasibilityTest.kt` 的 vintage JUnit3 组合（已验证可跑）。
- markdown 侧零回归是硬门：Task 5/8 动了 `RequestScheduler`/`PreviewSession`/`PreviewSessionConnector`/`PreviewSessionManager` 四个既有文件，每个任务收尾必须跑全量 `:intellij-plugin:test`。
- 真机验收的探针断言用请求计数/fake 服务器，不用墙钟（AGENTS.md 门禁纪律）。
