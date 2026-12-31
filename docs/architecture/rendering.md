# 页面渲染链路

IDEA 悬停快捷键：预览脚本已注入时在手势发生时捕获目标，异步绑定结束后只消费一次，已脱离文档的目标作废。冷启动尚无脚本时仍延迟定位。停止或销毁预览使该预览待绑定动作失效，不影响其他预览。

IDEA 设置 → 工具 → English Syntax Learning：配套构建按状态显示登录、示例、复查或重新授权。账号与用量 `/account`、示例 `/sample` 用系统浏览器打开，不带设备令牌；就绪时示例明确可选，直接在自己的 Markdown 预览悬停英文段按 Alt+T，或用工具菜单手动开始整篇解析。账号不显示 UUID。已有自配或主动选自配才展示模型与云语音设置。默认无官方源的构建仅提供自配入口，不主动覆盖已有官方选择。预览只放行固定官方错误文案，不接受供应商原文。

支持官方服务的 Chrome 构建：弹窗按账号、服务快照和页面支持情况给出登录、开始学习、打开示例、重新授权或查看缓存之一；进行中保留暂停和恢复。登录前提示返回原网页手动开始；授权后若弹窗仍在，只提供刷新状态，关闭后重开按当前标签重新读取。设置页自动读取额度，账号显示登录态而非 UUID，退出和可选清理收在账号详情里。已有自配或明确切换自配才展示模型与云朗读表单。示例 `/sample`、用量与设备 `/account` 固定指向构建源。content 拒绝带弹窗专用代次或只读字段的启动消息。

官方流式入口演练用合成 SSE：客户端读到首片后才允许上游结束，再请求必须看到新序号。代理禁缓冲、缓存和压缩，读取静默超时示例 180 秒。该测试只覆盖传输，不替代双端授权及真实渲染冒烟。

IDEA 的 Start 与悬停快捷键等待异步绑定成功后才安装页面分发器，再分别请求扫描或定位悬停块。等待期间关闭面板则丢弃回调；绑定失败只提示，不启动扫描。

IDEA 切换先 RESTORE_ALL，再以 autoScan=false 换代初始化，清掉停靠追问和延迟悬停；旧页面消息按会话身份和 generation 拒绝。官方只接本地朗读，错误行只放行预定义官方提示，不透传 HTTP 错误原文。

官方账号操作不作为页面命令，不触发扫描。切换服务或账号、退出时后台取消已登记会话并通知页面停止；设置页显示账号状态、积分和本地重置时间，说明预载消耗及云朗读、模型诊断不可用。官方 documentId 以 `official:` 开头，断线仅重连端口、不重发未完成块，提示可能扣费。

content script 世界里发生的一切:怎么认出段落、怎么切句、什么时候发请求、卡片长什么样、怎么可逆地换回去。涉及文件都在 `chrome-plugin/src/content/` 与 `chrome-plugin/src/language/`(文件名不再逐个带前缀)。

## 1. 认段落(`page-inventory.ts` + `document-scanner.ts`)

**两条路径,取舍刻意不同。** 把自动扫描的克制套到显式手势上,是本仓库出过的真实回归。

自动扫描现在是**页面语义清单的投影**:`page-inventory.ts` 先枚举页面里每个安全、可读、有语义的英文单元并给每个单元一个明确结局(自动分析,或带稳定排除原因——14 种 reason 供测试与 acceptance 审计,不进 SW/JCEF 协议),`document-scanner.ts` 的 `scanDocument()` 只取 `automatic === true` 的那部分。文本提取由 `readable-dom-text.ts` 统一负责:普通可见文本按 DOM 顺序、`<math>` 只取一个稳定表示(`alttext` 优先,否则剔除辅助子树后的可见 MathML 文本)、annotation 与 assistive fallback 不与可见公式重复、Unicode 空白折叠;不解析 TeX、不翻译公式、不按 URL 分支。

### `scanDocument(root)` —— 自动扫描 = inventory 投影

```
selectPrincipalRoot(root)                  先选出"正文容器"
  ├─ semanticRoot():  article / main / [role=main] 里挑得分最高的
  │     得分 = Σ(块文本长度 - 2 × 块内链接文本长度)
  │     并列时取作用域更小的、再取文档序更前的
  └─ fallbackRoot():  没有语义根时,给每个祖先累加后代块的分数,取最高
       │
       ▼
enumerateUnitElements(root)                枚举语义单元
  ├─ 语义标签: h1-h6, p, li, blockquote, dt, dd, caption, th, td, figcaption
  ├─ 语义类:   .ltx_bib_title(文献题名)、callout/note/warning/abstract、
  │            参考文献元数据(.ltx_bib_authors/.ltx_bib_year/.ltx_authors/邮箱)
  ├─ loose 叶子: div/section/span 中「渲染为块」「无块级子元素」「未被语义块包含」
  └─ data-audit-id 锚点(仅 fixture 诊断分母;生产页面不凭空多导航噪声)
       │
       ▼
每个单元判「自动资格」(分类型门槛,不再是统一 20 字符)
  ├─ 科学语义排除前置: \Acp 转换占位符 / MathML 辅助与 assistive /
  │    文献元数据 / 独立公式(math[display=block]/.ltx_equation/公式单元格)/
  │    无题名边界的整条文献 —— 文本再"英文"也不进模型
  ├─ isSafeElement:  是块候选 / 不在排除区 / 不含危险后代 / 布局可见
  ├─ 必须落在 principal root 内(导航/页脚由此挡住)
  ├─ 英文占优:  英文单词占全部字母词 ≥ 60%
  └─ 长度 ≥ 20 字符 —— 仅对 loose div/section/span 与非语义类保留;
     标题/dt/th/caption 只要有可读英文实词;p/li/dd/td/figcaption/callout/
     .ltx_bib_title 靠语义标签 + principal root + 英文占比把关
       │
       ▼
父子去重(自动资格阶段):文本有可分析语义子单元的父不当自动单元
  —— li>p / blockquote>p / td>p / figcaption>p / 嵌套 li 只进子;
     table/tr/thead/tbody/figure 永不整体成块
```

排除单元的 14 种 reason:`outside-principal-content`、`excluded-region`、`unsafe-interactive`、`hidden`、`non-english`、`no-readable-words`、`loose-block-too-short`、`display-math`、`math-auxiliary`、`conversion-placeholder`、`reference-metadata`、`unsupported-reference-layout`、`covered-by-child`、`unsafe-partial-replacement`。**covered-by-child 的方向是"父被子吸收"**:内联单元(如 `<math>`)躺在自动分析的段落里 → 记在子节点上;父容器文本完全由子单元组成 → 记在父容器上。父带不可安全分离的直接文本 → `unsafe-partial-replacement`(整体替换会把这段文本连坐,优先显式路径)。契约由 `tests/fixtures/page-inventory/*.json` 全等钉住。

- **排除区** `EXCLUDED_REGION_SELECTOR`:`nav, aside, footer, form, pre, code, script, style, noscript, template, svg, canvas, iframe`。`header` 不在此列,由**横幅位置判定**条件排除:header 不被 `article, main, section, [role=main]` 包住时才算站点横幅(arXiv 站点工具条照旧排除);正文容器内的 header 是页面自己的标题区——Mintlify 把 h1 与页面引导段落渲染在里面,无条件排除会让页首段落永远进不了清单。判定收敛在 `excludedRegionAncestor()`,四处调用(安全块 / principal root 评分 / fallback 评分 / 排除分类)统一走它。隐藏判据 `[hidden], [aria-hidden=true], [contenteditable=true|" "|plaintext-only]` 另列——`contenteditable="false"` 是只读展示区(X Articles、各类富文本预览),不触发隐藏排除,判据收敛在 `EDITABLE_CONTENT_SELECTOR`。
- **危险后代** `UNSAFE_DESCENDANT_SELECTOR`:`button, input, textarea, select, video, audio, canvas, iframe` + `EDITABLE_CONTENT_SELECTOR`(可编辑状态,只读 `contenteditable=false` 不算)。**图片不在此列**——替换只是把原节点 `display:none`,退出时原样恢复,段落里夹插图不妨碍可逆性;而按钮 / 输入控件会连交互状态一起被藏掉。
- **为什么要收 loose 叶子**:只按标签名找会漏掉整类站点。Mintlify 一类文档站(含 Claude Code 自己的文档)整篇正文都是 `<span data-as="p">` 靠 CSS 渲染成块——真实页面实测覆盖率仅 10%。躲开边栏靠的是排除区与正文容器限制,不是标签名。

### `nearestSafeBlock(target)` —— 显式手势(选中 / 悬停 / 右键)

从光标处的元素往上逐级找第一个安全块(判据在 `page-inventory.ts` 的 `explicitCandidateText`)。**不套用自动扫描的取舍**:

| 取舍                         | 自动扫描 | 显式手势 | 为什么                                                                                                        |
| ---------------------------- | -------- | -------- | ------------------------------------------------------------------------------------------------------------- |
| 必须落在得分最高的正文容器内 | ✅       | ❌       | 多 `<article>` 页面、SPA 换内容后缓存失效都会误伤,表现为"鼠标明明停在段落上,快捷键却报『未找到可解析的段落』" |
| 最短 20 字符(loose)         | ✅       | ❌       | 用户指哪解析哪,歧义已由鼠标消解                                                                               |
| 英文占比 ≥ 60%               | ✅       | ✅       | 显式手势只豁免 principal root 与最短长度;非英文内容照旧拒绝                                                                            |
| 按渲染盒子认块               | ✅       | ✅       | `isRenderedBlock()` 看 computed display,`LOOSE_BLOCK_SELECTOR` 只作兜底                                       |
| 只认叶子块                   | ✅       | ✅       | 否则往上找会撞到包着整篇正文的外层容器                                                                        |

额外:密码框 / textarea / 可编辑区(`contenteditable=true|""|plaintext-only`,只读 `false` 不算)一律拒绝。

> **happy-dom 里内联元素的 computed display 是空串而非 `"inline"`**,所以 `INLINE_DISPLAY` 正则把空串也算作非块。
>
> 给 `nearestSafeBlock` 加回任何"正文容器 / 最短长度"限制之前,先想清楚它只有显式调用方。
>
> 它也**认不出我方卡片**:卡片宿主的文本都在影子根里,浅 DOM 无文本 → 候选判定失败 → 一路向上返回 `null`。所以「这一段是不是已经解析过了」必须在调用方判,见 §3 的显式按段解析守卫。

## 2. 切句与分词(`language/segmenter.ts`)

```
块文本 → segmentBlock()  句末标点串 + 收尾引号/括号 + 空白 → 候选边界
                         撤销白名单点号缩写 / 单字母 initial 误断
                         链式 initials 与编号列表片段持续合并
                         无实词前片向后、尾片向前；仅整块仍无实词时丢弃
       → tokenize()      URL / 邮箱 → 白名单点号缩写 → 小数/千分位/语义版本号
                         → 普通词 → 单个非空白字符（`J. R. R.` 不合成一个 Token）
                         每个 token 带 id / text / start / end / leadingWhitespace / punctuation
       → createSentenceId()  SHA-256(sessionId ␀ blockId ␀ order ␀ 规范化文本).slice(0,24)
```

分句与分词规则由 TS/Kotlin 独立实现但共同消费 `shared-fixtures/segmenter-vectors.json`；禁止各自从 `Intl.Segmenter` / JVM `BreakIterator` 的不同平台边界后处理。`rebuildTokens()` 能无损还原原文——`learning-block` 渲染前会用它校验"句子与 token 对得上",对不上直接抛错。

注册候选时每 8ms 让一次事件循环(`yieldNow`),长页面不会卡住主线程。

## 3. 何时发请求

```
ViewportObserver(rootMargin: "100% 0px 100% 0px")
   │ 进入(含上下各一屏的)视野 → queueVisibleBlock(blockId)
   ▼
queueVisibleBlock(blockId, force?, immediate = force)
   ├─ 会话 stopped → 丢弃
   ├─ 会话 paused 且非 force → 记进 pausedBlocks,resume 时重放
   ├─ 全部句子已是 ready/failed/skipped → 跳过
   ├─ immediate → 立刻 analyzeBlocks([block])
   └─ 否则 → enqueueForBatch(block)
              桶 key = `${是否屏外}:${是否跳缓存}`
              攒满 MAX_SENTENCES_PER_REQUEST(6) 句,或 batchWindowMs(120ms) 到期 → flush
```

**为什么要合批**:视口一次放出十几个段落,而一个段落常常只有 1–2 句。逐段发的话,2210 字符的固定指令要在每条请求里重付一遍——单句请求里它占 **82%**。

**为什么按两个维度分桶**:`offscreen` 决定调度优先级,`bypassCache` 是请求级标记——混进同一条请求会波及别的块。

**哪些不进窗口**:

- 用户显式发起的单块解析(选中 / 悬停 / 右键)——用户正在等,不该为省 token 让他多等;
- 「重新解析可见段落」虽然也是用户发起,但它是**整屏批量操作**,合批更快,所以 `force = true, immediate = false`。

`enqueueForBatch` 里有一处顺序敏感:**先把条目写进 `pendingBatches` 再起定时器**。反过来的话,同步触发的定时器会在条目写入前就跑 `flushBatch`,找不到东西直接返回,这一批就永远发不出去。

### 显式按段解析的守卫(`parseHoveredBlock`)

快捷键只有一个反馈通道:返回 `ExtensionError` → content script 把它交给 `pill.notice()`(SW 会丢弃页面命令的响应,快捷键也没有右键菜单那样的「已触发」反馈)。所以**每一种「这一按没有下发」都必须回一句话**,静默返回等于让用户以为键坏了——唯一的例外是开关循环本身的动作(原文复现/卡片复现就是反馈)。

**悬停快捷键带开关循环(2026-11-28 spec,IntelliJ 端同款)**:解析 settle 后再按 =「关」(恢复原文);卡片被收起后再按 =「开」(按内存里的既有渲染重显卡片,不重新下发)。卡片是否在页上(`replacement.active` / renderer 的 `record.card`)就是开关状态,块记录、句子相位、缓存全不动,没有新状态字段。**只有悬停快捷键有开关语义**——选区与右键路径仍走 `explicitBlockNotice` 提示「该段已解析」。追问面板(documentElement 上的 fixed 浮层)在关卡时若其锚定句属于该块则随停停靠收走(`dispose` 先触发 `onClose` 停靠再摘 host),锚定别的块不误收——双端同款判块。

| 情形                    | 判据                                                                | 回给页面                  |
| ----------------------- | ------------------------------------------------------------------- | ------------------------- |
| 鼠标停在我方卡片上,全终态 | `replacement.active` 且 `currentElement()` 命中悬停元素,句子全 settle | 关:恢复原文,返回 `undefined` |
| 停在已隐藏原文上,全终态 | hover 链 quirks 指向 `display:none` 的原文兄弟,等价「停在卡片上」    | 关:恢复原文,返回 `undefined` |
| 卡片已收起,全终态且有 ready/failed 句 | `replacement.active === false`                                      | 开:重显卡片,返回 `undefined` |
| 整块 `skipped`          | 纯缓存未命中,卡片从未上页,无物可关可显                              | `该段已解析`              |
| 该块正在飞              | 任一句处于 `cache-check`/`requesting`/`validating`                  | `该段正在解析中…`         |
| 同块 400ms 内的重复触发 | `PARSE_DEBOUNCE_MS`,与 IntelliJ 侧同值同语义;**开关动作共用此窗口,窗口内静默忽略**(返回 `undefined` 且不动作,防翻译/原文闪回) | 静默(不闪回) |
| 候选被静默丢掉          | `registerCandidates` 的两条 `continue`(非 HTMLElement / 切不出句子) | `这一段没有可解析的句子…` |

- **卡片判据必须排在最前**:替换后原文是 `display:none` 的兄弟节点,`isLayoutVisible` 会跳过它,所以第二次按键落在的一定是卡片;而卡片宿主在浅 DOM 里没有文本(内容都在影子根),`nearestSafeBlock` 一路向上只会返回 `null`——不先认卡片,用户拿到的是与事实相反的「未找到可解析的段落」(IntelliJ 侧判据同源,见本文档末尾的预览页小节)。
- **在飞也要挡**:`immediate` 路径不进合批窗口、直接 `analyzeBlocks`,而在飞相位**不在** `queueVisibleBlock` 的终态闸门里。放行第二按就是为同一批句子再发一条 `ANALYZE_CORE`,且 `++operationVersion` 让第一条的响应整条作废——白付一次模型调用,用户从头多等一轮。
- **为什么在飞判据之外还要去抖**:注册句子要 `await`(SHA-256 算 sentenceId)。连按两次会各自跑一遍 `registerCandidates`,后一遍**整条换掉**前一遍的 `BlockRecord`(与 `performScan` 过滤已注册 id 防的是同一件事):卡片留在 DOM 上却没人认领,句子还被发两遍。相位此时尚未翻到在飞,只有去抖挡得住。
- `queued` / `discovered` / `stale` 一律放行——显式手势的本意就是把合批里排队的那段**提前**发走,块被失效(内容变动)后也要能再按。失败句不在这里重发:终态闸门对视口路径同样生效,放开会招来重发环,卡片里每个失败句自带「重新解析」。
- 最后一行是安全网:今天两条 `continue` 都到不了显式手势路径(候选文本非空即至少切出一句),但一旦到得了,冷启动刚亮起的胶囊会**永远**停在「句法解析中…」——一个块都没有,此后再没有任何 `emitStatus` 来收尾。

## 4. 相位与版本守卫(`session-controller.ts`)

每次 `analyzeBlocks` 会 `++operationVersion` 并把它写进每个参与块的 `block.operationVersion`。响应回来后**逐块校验版本**——合批期间某个块被失效(内容变动 / 重新解析)时只跳过它,不连累同批。

`send()` 另有一层请求级守卫:响应的 `version` / `requestId` 必须匹配,且 `pendingRequestIds` 里记的版本号没变。

相位流转全部经 `transition()`,它会顺手刷新块级标记并上报状态。

## 5. 卡片(`learning-block.ts`)

### 为什么不是 custom element

content script 跑在隔离世界,`window.customElements` 是 `null`。所以 `SyntaxLearningBlock` **不是**自定义元素,而是一个普通类:它自己造一个 `<div data-syntax-learning-block>` 宿主、`attachShadow({mode:"open"})`,通过组合持有影子根。需要真实 DOM 节点的地方一律用 `.host`。

样式是文件顶部的 `STYLES` 常量,注入影子根内——不污染页面,也不受页面样式影响。

### 结构

```
#shadow-root
  <style>…</style>
  <div class="sentences">
    <section class="sentence" data-sentence-id="…" aria-label="原句">
      <button class="component" data-start-token data-end-token style="--syntax-role-color: …">
        <span class="role">主语</span>              ← 第 1 行
        <span class="english">The engineer</span>   ← 第 2 行(下划线用角色色)
        <span class="translation">工程师</span>      ← 第 3 行(可省)
      </button>
      …
    </section>
    <div class="detail" data-sentence-id data-start-token data-end-token>…</div>
  </div>
```

设计要点:

| 点                          | 说明                                                                                                                                                                                             |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **基线对齐**                | `.sentence` 用 `align-items: baseline`,按首行(角色标签)对齐。不能用 `end`——译文折行的高卡会把英文行顶上去                                                                                        |
| **成分首 token 去前导空格** | 否则下划线会伸进成分之间的间隙,模糊边界                                                                                                                                                          |
| **未覆盖的标点**            | 挂到**前一个成分的英文行**里(没有前置成分时挂句容器),不单独成卡                                                                                                                                  |
| **句首独立标点**            | `align-self: end` 沉到行底,不参与三行基线组                                                                                                                                                      |
| **片段主体**                | `FRAGMENT_HEAD`(标签「片段主体」)与其它结构角色一样走三行卡片:专属色浅色主题 `#0284c7`、IDEA 深色主题提亮 `#38bdf8`,IntelliJ 侧 `roles.ts` 的色板/标签与 Chrome 端逐值同源(`roles.test.ts` 钉住)。fragment-relative 放行后,`FRAGMENT_HEAD + ATTRIBUTIVE_CLAUSE` 的两成分片段句同样按各自角色正常渲染,渲染层对该组合没有任何特殊分支;并列片段(`FRAGMENT_HEAD` + `CONJUNCTION` + `FRAGMENT_HEAD`,2026-10-11 起 validator 放行)同理,`CONJUNCTION` 走自己的连词卡片,不合并、不编号 |
| **并列分句编号**            | 有 ≥2 个 `COORDINATE_CLAUSE` 时,可见标签加圈码 ①②,`aria-label` 用普通数字(屏幕阅读器念得准);`COORDINATE_CLAUSE` 输出已被提示词与 validator 双侧废弃,这条编号路径实际不会再触发                   |
| **宽译文**                  | 超过 16 个字符的译文加 `.translation-wide`(`inline-size:0; min-inline-size:max(100%,16em)`),铺满卡宽而不是以 16em 窄列折行。Chrome 在内涵尺寸阶段解析不了含百分比的 `max()`,只能按长度分流       |
| **回显译文**                | 小参数本地模型偶尔把英文原文回填进 `translation`;`isEchoTranslation()` 判等即视为无译文,退回两行。完整 core 在渲染前还会被 validator 拦截；名词性成分吞入非首位 `of` 后置短语同样不会进入最终卡片，而会先走 repair 拆成中心名词 + `ATTRIBUTE`；流式暂定成分仍只保证可安全绘制，完整结果到齐后覆盖                                                                                                 |
| **句子按源序就位**          | `#placeSentenceSection()` 保证重渲染 / 失败句不会被追加到末尾,把自己和它下面的详解面板挤到后面去                                                                                                 |

### 详解面板的锚定

面板要落在**被点成分所在视觉行**的正下方,分两种插法:

- **那一行不是整句的最后一行**(长句折行):插在**句内**、该行最后一个成分之后。这种句子已占满栏宽,让它变块级(CSS `.sentence:has(.detail)`)没有视觉代价。
- **是最后一行**:插到**句子外面**、该视觉行最后一句之后。短句常与邻句共行,放句内会逼句子变块级,把邻居挤到下一行。

行判定依赖真实布局(`getBoundingClientRect`)。零尺寸环境(happy-dom 单测)所有矩形都是 0,所以要**显式判断有没有真实布局**(`height > 0`),否则数值比较会误判成"下面还有成分"而选错分支。

详解标注不是任意嵌套语法树:渲染前的双端 `validateDetail` 要求 structure 完全位于点击 focus 内、按 Token ID 有序且互不重叠;流式预览也用同一过滤规则。因此同一英文片段不会因“整段 + 内部词组”同时返回而重复上屏。

全页同时只开一个面板。再点同一个成分则关闭(toggle),不重新请求。

### 面板内下钻(drill-down)

完整渲染的详解标注是**可点按钮**(`button.annotation`):点击以该子结构的 token 区间为新 `focus` 派发带 `drillDown: true` 的 `syntax-detail-request`,复用成分点击的同一条 `ANALYZE_DETAIL` 链路(子结构区间独立进详解缓存,预载不覆盖它,首次下钻是冷请求)。协议、提示词、缓存键构造均无改动——任意 token 区间本来就是合法 focus。

- **原地升级**:`requestDetail` 看到 `drillDown` 跳过当前块的面板关闭(其余块照旧全关),`setDetailLoading` 检测到同句已有面板时不走「关闭 + 重建」,而是把面板 DOM 节点**原地**转为 loading——位置不动,dataset 区间改写为子结构区间。晚到的旧响应因 focus 不匹配被既有守卫丢弃。
- **返回栈**:下钻时父级 `DetailAnalysis` 压入 learning-block 的 `#detailStack`;面板顶部出现「← 返回上级」,点击弹栈**纯前端重画**(零网络依赖),逐级回退。`closeDetails()` 与 `#placeSentenceSection()` 移除面板时清栈——面板没了栈就是孤儿。
- **错误态**:下钻失败的面板保留返回按钮(可退回已核实的父级),其「重新解析」事件也带 `drillDown`(controller 的重试链路把事件 detail 原样转给 `requestDetail`),重试原地重载、栈不增长。「重新解析」是**纯重试**(直接重发 detail 请求)——曾经的「重试前弹 `window.prompt` 收集纠正描述」已在 2026-11-16 移除:格式错误场景用户没见过任何解析结果,无从描述纠正,且纠正通道(`REANALYZE_WITH_FEEDBACK`)修的是 core 划分、与详解失败错位;显式纠正入口只属于预留的 `syntax-correction-request` 事件(IntelliJ 侧的「纠正」按钮 + 内联输入行即该形态)。
- **流式预览的标注是纯 span,不可点**:流式 structures 是未校验输出,下钻栈只存通过完整校验的 `DetailAnalysis`。
- 单 token 子结构(单词)同样可下钻——词级讲解(词性/时态/搭配)有教学价值,且模型对单词区间只给词级结构,下钻自然收敛,无需深度限制。

### 朗读(`speech.ts`,发音查证)

句头与详解面板条目各配小喇叭,点击经 content script 本地 `speechSynthesis` 朗读——**零协议/零权限/零设置**,不发任何消息给 SW。`speech.ts` 是窄封装门面(依赖注入供测试):`utterance.lang` 固定 `en-US` 保底发声,`pickEnglishVoice` 按音质分档挑选(`Google ` 前缀 > 白名单现代语音 > 名单外网络 > 名单外本地 > novelty/老式黑名单垫底;名单只看名字——macOS 首次 `getVoices()` 的 `localService` 全是 false 占位,不可信;质量档压过语言档,清晰 en-GB 优于嘶哑 en-US);`speak` 先 `cancel` 旧朗读再起新的,`stop` **同步**回调 `onEnd`,被打断 utterance 晚到的 onend/onerror 被守卫丢弃(只有「当前」朗读的结束事件才清态)。宿主无 `speechSynthesis`(happy-dom 等)时 `createSpeaker` 返回 null,所有朗读按钮不渲染(不留死按钮)。

- **句头**:core 成功句才有,紧跟「问」按钮(`data-syntax-speak` 定位,`.chat-ask` 同款图标按钮族:半透明、悬停句区/面板显现、reduced-motion 关过渡);朗读文本 = `annotationEnglish` 全区间口径(尾标点省略)。
- **面板条目**:标注外套 `.annotation-item` wrapper——标注本身是可下钻的 `<button>`,嵌套 button 非法,朗读按钮只能是**兄弟**;点击朗读该条目的 `annotationEnglish` 文本,下钻到词级即单词发音。流式预览的 wrapper 内只有 span 标注、**不挂**朗读按钮(未校验内容不朗读,与流式不下钻同原则)。
- **面板焦点朗读**:面板顶部另有 `data-syntax-detail-speak` 喇叭(`renderDetail` 挂载,「朗读所选成分」),读当前详解 focus 区间文本——下钻/返回随重画自动换层级;流式与错误态不挂。
- **打断/toggle 语义**:按下态走 `aria-pressed`——朗读中再点同一按钮 = 停止;点新按钮 = 复位其余按下态、立即接管(**跨块同样成立**:每块一个 Speaker 共享同一 `speechSynthesis`,`speak` 无条件 `cancel`,别的块的朗读被立即打断而非排队)。结束回调按 DOM 现查复位(`#resetSpeakButtons`),不缓存节点引用,面板下钻重画后旧节点残留无害。
- **面板关闭/下钻返回/STOP 还原时不停读**(刻意):发音查证是几秒短音频,按下态随 DOM 销毁自然消失,音频播完即止;`closeDetails()` 里停读反而会误伤句头整句朗读。

### IntelliJ 预览页的同款下钻(`intellij-plugin/.../web/render.ts`)

桥 `DETAIL_REQUEST` 的 Kotlin 校验只要求区间合法(`start ≥ 0 && end ≥ start`),任意 token 区间天然放行——**桥协议与 Kotlin 侧零改动**,`launchDetailRequest`/提示词/双端同构缓存键/流式 `DETAIL_STREAM` 全复用。web 侧与 Chrome 端的差异:

- **整卡重画模式**:render.ts 的面板每次都随 `#repaintBlock` 重建,下钻 loading 直接复用 `#showDetailLoading`(锚定 fallback:子结构区间找不到 component 时按既有规则落到句子后),没有 Chrome 的「DOM 节点原地保留」。
- **返回栈** `#detailStack`(存 `DetailPayload`)+「← 返回上级」纯前端弹栈重画,语义与 Chrome 端一致;清栈点是句级 `closeDetail()`(点同句成分 toggle)、`renderCoreError`(失败行)、`#repaintBlock` 不携带详解的重画(兄弟句 CORE_*/换代——整卡重建即面板销毁)与 `restoreAll()`,统一不变式「面板不在 = 栈必空」。下钻压栈只发生在**同句** loading(跨句新开视为全新面板,栈清空而非变成跨句历史)。
- **失败呈现走既有失败行**:详解失败经 `CORE_ERROR` 把句子打成失败行(A9 quirk 既有语义),不为下钻单开面板内错误通道;面板消失时栈一并清空。
- **focus 匹配守卫**:`#showDetailPanel` 按 `#currentDetail`(当前等待/展示区间)比对 sentenceId+区间,失配即丢弃——晚到的 DETAIL_RESULT(关闭后/返回后/跨句切换后)不再重开面板或覆盖当前内容;这是下钻高频切换下补的既有缺口守卫。
- 平台约束:官方 Markdown 预览页的全局 cursor 规则连 `!important` 的 stylesheet 都压过,按钮的 `cursor:pointer` 必须 JS 内联(component/annotation/返回按钮同款)。

## 6. 可逆替换(`block-replacement.ts`)

```
show(original, block)
  ├─ 闸门: block.isReadyToReplace()      整块所有句子都已渲染
  ├─ inheritTypography()                 把原元素与父容器不同的 font-size/weight 搬到卡片宿主
  ├─ 保留 一个唯一 hide class + 注入 `.<class>{display:none!important}` 样式
  ├─ original.after(block.host)
  └─ 记下 original 原本有没有 class 属性

showPreview(original, block)              流式用:闸门放宽到 hasRenderedSentence()
restore()                                 移除 class(原本没有 class 属性就连空的一起删)、删样式、删卡片
currentElement(original)                  当前呈现的元素:替换中返回卡片,否则返回原元素
```

- **为什么要搬字号**:卡片插在原元素之后,继承的是**父容器**的字体。h2 换成卡片会掉到正文字号,整篇文章的层级在解析后全部消失。卡片内部用 `em` 相对单位,所以把字号字重搬到宿主即可等比缩放。只搬"与父容器不同"的值,普通段落照旧跟随页面。
- **为什么用唯一 class 而不是共享 class**:避免与页面已有类名冲突;`#reserveHiddenClass` 最多试 100 次,同时查全局 `reservedHiddenClasses` 与文档里是否已存在。
- 内部还挂一个 `MutationObserver`:原元素被页面从 DOM 里摘掉时自动 `restore()`,不留孤儿卡片。

## 7. 段落"解析中"标记(`block-activity-marker.ts`)

只绑 `requesting` 相位,由 `transition()` → `refreshBlockActivity()` 统一收口。挂载点取 `replacement.currentElement()`,**流式换成卡片后标记自动跟过去**。

三条硬约束:

1. **必须用 data 属性,不能用 class。** `BlockReplacement` 靠"原文本来有没有 class 属性"决定还原时删不删空 `class`;标记先一步加 class 会让它误判,在页面上留下 `<p class="">`(而此时标记已迁到卡片上,清理不到原文)。曾一次弄红三条 E2E。
2. **竖条必须用 `inset box-shadow` 而非 `border-left`。** 后者参与布局计算会让文字位移,推翻折行布局 E2E。
3. **重连彻底失败时要单独清标记。** `reconnectAndResume()` 用尽重试后直接返回,相位停在 `requesting`,不清的话竖条会一直亮着。

## 8. 进度胶囊(`progress-pill.ts`)

页面右下角,Shadow DOM(`:host{all:initial}`),`pointer-events:none`,纯展示。

文案分支:

| 状态            | 文案                                                    |
| --------------- | ------------------------------------------------------- |
| `stopped`       | 移除                                                    |
| `paused`        | `⏸ 已暂停 done/discovered`                              |
| 完成 + 预载未完 | `详解预载中 settled/total`                              |
| 完成(纯缓存)    | `✓ 缓存命中 ready/discovered`                           |
| 完成 + 有失败   | `✓ 完成,N 句失败` / `✓ 解析完成（N 个详解失败）`        |
| 完成            | `✓ 解析完成`,2.5 秒后淡出                               |
| 进行中          | `句法解析中 done/discovered`,纯缓存时动词换成`查询缓存` |

`done = ready + failed + skipped`。**必须计入 `skipped`**——纯缓存模式下未命中句都是 skipped,漏掉计数会一直不动。

另有 `notice(text)`:与会话无关的一次性提示。快捷键没有右键菜单那样的"已触发"反馈,且 SW 会丢弃页面命令的响应,所以"未找到可解析的段落"只能在页面里就地提示。

## 9. 详解预载(`detail-prefetcher.ts`)

每句 core 就绪即 `enqueue(sentence, core)`,并发 2,一次请求覆盖该句**所有缺失成分**。

计数是**成分级**的:`total += core.components.length`,`ready` / `failed` 按响应里的 `succeeded` / `failed` 累加。

| 结果        | 处理                                                                                                                                         |
| ----------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| `ok`        | 累加计数。**调用方契约:`succeeded + failed` 必须等于该句成分数**,否则计数永远对不上 total                                                    |
| `cancelled` | 回滚到队首、**不立即 pump**。等 `resume()` 或后续 `enqueue()` 再触发,避免未 pause 时(如 stop 触发的 cancelDocument)立即重发形成取消—重发循环 |
| `failed`    | 整句成分数计入 failed                                                                                                                        |

`discard(sentenceId)`(块失效时调用):还在排队的立即丢弃并扣 total;已完成或在飞的只释放 `trackedIds`(计数不动,在飞的跑完照常计数),使句子重新就绪后能再次 enqueue。

## 10. 段落诊断面板(`diagnosis-panel.ts`)

host + open shadow root,结构照 progress-pill,但**面板本身可交互**(刻意不写 `pointer-events:none`)。定位 `position:fixed; right:16px; bottom:64px; z-index:2147483647`,挂在 `documentElement` 上,`close()` 移除。

- `show(diagnosis)` 本地证据立即渲染(逐门 ✅/❌ 表格 + 第一个失败门摘要);`trackRequest` 记最新请求并回到等待态。
- **requestId 即 generation**:`updateModel` 对不匹配 `trackRequest` 最新记录的响应直接忽略——晚到的旧解释不能覆盖新一轮结果。`show()` 的重置**连 `requestId` 一起作废**(`trackRequest` 因此必须先重置再登记),「show 后、track 前」的陈旧响应接受窗口就此关闭。
- 面板实例由 `ContentScriptRouter` 内部**惰性单例**持有:首次 `DIAGNOSE_BLOCK` 才建 host,不占内容脚本冷启动预算;`installContentScript()` 处不需要额外装配。
- 诊断落点由 `installContentScript()` 装配的 `contextmenu` **捕获**监听记录(`recordDiagnosisTarget`),与会话的 `contextTarget` 无关——后者只在会话运行时记录,而「识别不出段落」的用户多半没启动会话。
- `report()` 点击复制时才组装(经 `block-diagnosis.ts` 的 `formatDiagnosisReport`,含 `generatedAt`);`navigator.clipboard.writeText` 成功则按钮变「已复制」,失败(非安全上下文 / 权限拒绝)降级为 shadow root 内**已全选的只读 textarea**(在面板根上、不在 button 内,因此可聚焦可手动复制),重复点击替换旧兜底。
- 隐私两句常驻:报告含页面 URL 与截断 HTML 的自查提示,以及模型解释只外发判定证据(不含 URL 与 HTML)的说明。

## 11. 动态内容与断线重连

### MutationObserver

监听 `documentElement` 的 `childList` / `characterData` / `subtree`,100ms 防抖后 `flushMutations()`:

- 命中已注册块 → 失效它、删掉句记录与块记录;
- 从变动根重新扫描发现新块。

**轻量会话(快捷键冷启动、未做全页扫描)不做第二步**——它只该解析用户指到的那一段,不该被页面变动带着自动发现新内容。

### 断线重连

端口断开 → `reconnectAndResume()`:按 `[0, 250, 500, 1000]` ms 重试连接;成功后把所有未达终态的块重新入队(paused 时放进 `pausedBlocks`)。全部失败则清掉所有块的活动标记。

## 12. 追问对话浮层与接线(`chat-panel.ts` + `session-controller.ts`)

- **打开**:`SessionController` 在 document 级监听 `syntax-chat-request`(句头聊天气泡图标按钮(无文字,20px 圆形,默认半透明、悬停句区显现,悬停提示「追问这句」)派发,`syntax-detail-request` 同款挂法)→ `openChat(sentenceId)`。句子没有 `core` 直接返回(没有已核实的划分可作上下文,按钮本应禁用)。面板是控制器持有的**惰性单例**,首次点「问」才建 host(挂 `documentElement`);`conversationId = ${documentId}:chat:${++实例计数}`,detail 带 anchor(点击坐标;键盘激活回落按钮 rect 右下角),面板弹在锚点右下 14px(视口钳制照旧)——跟着句子走而不是总在右下角。**重开恢复(2026-11-25)**:面板只持有活跃会话,控制器另持按句停靠的 `Map<sentenceId, ChatTurn[]>`(快照取面板未裁剪原始历史,空会话不入册;LRU 上限 8,超出逐出最久未停靠句)——点「关闭」(`dispose` 清态前触发 `onClose` 钩子快照)或换句时停靠,同句再点「问」经 `restoreHistory` 恢复气泡与历史、换句则开新会话。**conversationId 每次打开新铸**——恢复的是内容不是 id,旧轮的迟到流/结果照旧被面板按 id 把关丢弃(同 id 恢复会让「重开续问」与「旧轮迟到结果」竞态串答案)。头部「新对话」按钮派发 `onNewConversation`:控制器删掉该句停靠条目(显式丢弃,重开不复活)后换新 id 并 `open` 复位(不带 anchor,位置保持)——重开恢复上线后「重按同句」不再重置,重置入口由它承担。
- **提问**:面板 Enter 提交 → `askChat(sentenceId, question)`:面板先落用户轮与 pending 回答轮,再发 `CHAT_ASK`(history 取 `currentConversation()`——已按 SW 兜底同单位裁剪且**不含本轮的悬空用户轮**;context = 句子 input + 已核实 core + **段落级上下文 `surroundings`**,2026-11-28)。两 turn 的落账由面板自身完成(`appendUserTurn` / `completeAssistantTurn` 直接写面板历史)。`CHAT_RESULT` 以缓冲答案校平气泡;ERROR 渲染 `${code}：${message}` 并撤销悬空用户轮(失败轮不入历史)。**原句中途失效**(锚定句的 core 被清,如块被还原重扫)后再提交:错误气泡提示「原句已失效：请重新解析后再提问」——不发 `CHAT_ASK`、用户轮不落历史(此时还没 `appendUserTurn`,`failAssistantTurn` 在无 pending 轮时只画气泡)。
- **段落级上下文**(`#chatSurroundingsFor` → `chat-surroundings.ts` 纯函数,2026-11-28):current 恒取本句所在块(`BlockRecord.candidate.text`),before/after 取**文档序**前后各一段——candidates(常规会话 = `this.blocks` 全量,`performScan` 即全量注册;轻量会话未做全页扫描时,首次追问一次性只读扫描 `chatScanCandidates` 缓存,**不注册块、不观察视口、不触发解析**,`stop()` 作废)∪ 本块元素按 `compareDocumentPosition` 排序取 ±1。**不用 Map 插入序**——轻量→全量升级(悬停块先注册)与突变刷新(失效块删后重插尾部)都会让插入序错位,静默喂错「上一段」正是该特性要修的失败模式;本块元素脱 DOM 时两项邻段不置,块记录缺失时返回空对象(宁可被 SW 守卫拒收也不猜段)。封顶 1200/4000/800 常量 import 自 `shared/protocol.ts`,`…` 计入封顶、截断产出恒 ≤ cap(与 SW 守卫一致);邻段缺省不置键,prompt 侧占位 `none`。IntelliJ web 侧 `resources/web/chat-surroundings.ts` 逐函数镜像本模块。
- **流式**:`CHAT_STREAM` 经既有端口推送,`handleStreamPush` 的 `CHAT_STREAM` 分支转发 `onChatStreamPush` → 面板 `renderStreamedText` **全量替换**当前气泡。**无进行中轮次的迟到分片直接忽略**(`completeAssistantTurn` 已清当前气泡,再建泡会画出重复气泡);`beginAssistantTurn` 恒先于请求发出,正常时序不存在「先流后 begin」。
- **受限 markdown 渲染(2026-11-27)**:assistant 气泡(流式分片、落定答案、`restoreHistory` 恢复的历史轮)统一经 `chat-markdown.ts` 的 `renderMarkdown` 重建——模型默认输出 markdown 标记,纯文本显示会满屏 `**`。子集:空行分段 / `#`~`######` 标题(统一紧凑 h4)/ 无序+有序列表 / ``` 围栏代码块(内部不做行内解析)/ `>` 引用 / `**粗体**` / `*斜体*` / `` `行内代码` `` / 段内单换行(→ `br`);强调按**星号游程**整体配对——侧翼规则拦掉 `2 * 3` 的乘号,两侧游程等长才配对(`** 空格 **`、`***重要**` 这类残缺组合整段字面,不产出吞标记的畸形节点),三星 = 斜体套粗体;链接、嵌套列表、表格、`_` 强调原样显示,跨行(软换行)的强调与行内代码也原样(行内解析按行进行)。**XSS 面与纯文本持平**:只经 `createElement`/`textContent`,绝无 innerHTML,模型输出的 `<script>` 等天然变字面文本;user/error 气泡保持 `textContent` + `pre-wrap`。流式中途未闭合的 `**` 字面显示、未闭合 ``` 围栏按代码块渲染到当前结尾(与闭合后的最终渲染一致)。`ChatTurn.content` 与协议存**原始文本**——渲染纯在显示层,重开恢复/请求历史不受影响。元素样式活在面板 STYLES 的 `.message.assistant` 后代选择器(标题不放大字号,气泡宽 400 内排版)。
- **拖动**:标题栏(pointerdown/move/up,move/up 挂 document)是拖动把手——位置写在 shadow 内 `.panel`(真正 fixed 的元素;host 是 0×0 壳,写 host 不动面板)的内联 left/top 上并清掉默认右下锚定,钳制在视口内(至少留 120×80 的可抓取角)。拖动是**当前会话内微调**:换句追问带新 anchor,面板跟着新锚点跳;不带 anchor 的重开沿用落点。从标题栏按钮起手不触发拖(收起/关闭照常)。
- **收摊**:`stop()` 时 `panel.dispose()` 移除 host 并作废会话,停靠的追问会话一并清空(会话死了恢复无意义);在飞 `CHAT_ASK` 不主动取消——SW 侧端口回收(`${documentId}:chat` 命名空间)负责。
- **锚点**:`bottom: 84px`,与 diagnosis-panel(同右下 `bottom: 64px`)**上下错开**,两浮层不同位精确重叠(刻意不做互斥,错位即可)。

## IntelliJ 插件的渲染链路(预览页)

Chrome 端在真实网页里替换 DOM;IntelliJ 端在 **IDEA 默认的官方 Markdown 预览**(`MarkdownJCEFHtmlPanel`,官方 JCEF 渲染)里做同样的事,但取舍不同:

- **不自建预览**:插件**不注册** `html.panel.provider`,不创建自己的浏览器——渲染、滚动、缩放全是官方的。`EnglishSyntaxPreviewPanel` 只是官方 JCEF 面板的**能力层包装**:`MarkdownJCEFHtmlPanel` 继承 `JCEFHtmlPanel` → `JBCefBrowser`,`executeJavaScript` 与 `JBCefJSQuery.create` 都是公开 API,不反射、无需用户切换 provider。
- **注入**:包装在页面 load 完成(立即或 `onLoadEnd`)后经 `executeJavaScript` 注入 web 资源,分两步:① bootstrap 脚本(样式 + `EnglishSyntaxHost.post` 绑定到 `JBCefJSQuery`);② `web/bundle.js` **原样**作为独立的 `executeJavaScript` 调用执行。**不能**把 bundle 塞进页面上下文的 `eval()`/`new Function`/动态 `<script>`——官方预览页 CSP 无 `unsafe-eval`,`script-src` 只允许官方静态资源,字符串求值会被静默拦截;`executeJavaScript` 是浏览器 API 级注入,不受页面 CSP 约束(见 [invariants.md](./invariants.md))。bundle 由 `scripts/bundle-web.mjs` 用 rolldown 从 `bootstrap-entry.ts` 打包成单文件 IIFE。Kotlin→JS 走一组固定全局入口(`__englishSyntaxInitialize(previewId, generation, autoScan)`/`__englishSyntaxReload`/`__englishSyntaxScrollTo`/`__englishSyntaxMessage`/`__englishSyntaxSetTheme`/`__englishSyntaxParseHoveredBlock`/`__englishSyntaxSetHotkey`,参数一律 JSON 序列化,绝不拼接模型文本;逐条说明见 [protocol.md](./protocol.md));JS→Kotlin 走 `EnglishSyntaxHost.post(jsonText)`(JBCefJSQuery 注入的回调)。
- **渲染换代**:官方每次 `updateDom` 会重写整个 body、清掉插件卡片。JS 侧 MutationObserver 检测「卡片从有到无」的边沿,上报 `PREVIEW_RENDERED`;Kotlin 侧递增 generation、经 `onGenerationChanged` 清空会话旧记录,再重发 `__englishSyntaxInitialize(新 generation)` 重新扫描——旧响应不会污染新 DOM。**但「从有到无」的边沿必须排除「我方主动清卡」**:`RESTORE_ALL`(点「停止并恢复原文」)会触发 `renderer.restoreAll()` 删卡,而**单块开关循环的「关」(`toggleBlockOff` → `renderer.restoreBlock`)同样删卡**——按段解析是轻量模式,页上常只有这一张卡,Alt+T 关它是最主流用法,恰好制造边沿。两处都必须**同步把「有卡片」基线 `previewHadCards` 复位为 false**(赶在 MutationObserver 微任务回调之前,同一 JS task 内即可满足),否则误报 `PREVIEW_RENDERED` 会让 Kotlin 换代重扫(取消在飞请求、清追问停靠),「开」退化成重新下发 + `registerBlock`(见 [invariants.md](./invariants.md))。
- **消息接线**:JS→Kotlin 的页面消息(`VISIBLE_BLOCKS`/`DETAIL_REQUEST`/`RETRY_SENTENCE`/`PARSE_BLOCK`)由 `PreviewSessionConnector` 统一派发进会话——Start Action 调 `PreviewSessionConnector.start(panel, manager)`,顺序固定「先接线、后启动会话」(会话初始 `STOPPED`,先到的 `VISIBLE_BLOCKS` 会被丢弃);按段解析走同文件的 `parseHovered(panel, manager)`,同样先接线,但**不置 `autoScan`**、也不启动整篇会话(轻量启动由 `PreviewSession.parseExplicitBlock` 自己完成)。驱动 JS 重扫必须执行 `window.__englishSyntaxInitialize`(`panel.requestScan()`),向 `onPageMessage` 合成 `PREVIEW_READY` 只是 Kotlin 侧自言自语、JS 收不到。曾因「移除自建预览面板」重构把接线整体丢掉:每层单测全绿,端到端却无一条页面消息到达会话,表现为点了开始后毫无变化也无报错(见 [invariants.md](./invariants.md))。
- **面板定位**:Action 拿面板**不能**对 `selectedEditor` 做 `as? EnglishSyntaxPreviewPanel`——面板不是 `FileEditor` 本身,那样永远 null。`EnglishSyntaxPreviewPanel.findPanel` 从 `FileEditorManager` 取当前文件的所有 editor(展开 `TextEditorWithPreview` 的 `previewEditor`),找 `MarkdownPreviewFileEditor`,经其公开的 `PREVIEW_BROWSER` UserData(`Key<WeakReference<MarkdownHtmlPanel>>`)取回**官方** `MarkdownJCEFHtmlPanel` 并包装(包装缓存挂在面板 UserData 上,previewId 稳定)。
- **扫描**:`preview.ts` 的 `scanMarkdownBlocks` 只认 Markdown 渲染产物——候选为 `h1-h6/p/li/blockquote/dt/dd/caption/th/td/figcaption`(blockquote 只取安全叶子),以及标签名含连字符的自定义容器(例如 Markdown 原文里的 `<HARD-GATE>`、`<EXTREMELY-IMPORTANT>`);后者在 HTML DOM 中会被规范成小写自定义元素,其直接文本不会自动包进 `<p>`,所以必须显式纳入。自动扫描的排除区只保留 `pre/code/.math/.katex/.mermaid/交互控件`与插件自己的卡片——表格与脚注不再整体排除,改由语义子单元(caption/th/td/figcaption/.footnotes 内 p)与叶子块父子去重决定(`td>p`/`figcaption>p` 只进 p,纯公式单元格/纯符号/非英文 cell 仍排除)。英文占比 ≥ 60%;短语义标签(h1-h6/dt/caption/th)有英文实词即可,其余候选维持最短 20 字符。Chrome 端"正文容器得分"那套在这里不适用。
- **显式手势的块定位**:快捷键按段解析不走 `scanMarkdownBlocks`,而是 `nearestPreviewBlock(target)` 从悬停元素逐级向上找最近的可解析块,判据只有四条——不在排除区(与自动扫描不同,显式路径的排除区仍含 `table`/`.footnotes`/`[role='doc-endnotes']`,表格/脚注照旧拒绝)、是渲染盒子(通常要求 computed display 非空串且非 `inline*`;标签名含连字符的 Markdown 自定义元素例外)、是叶子块、文本非空。`<HARD-GATE>` 等自定义元素在 Chromium 中默认 `display:inline`,但元素本身就是作者声明的内容边界;显式悬停必须直接返回它,不能继续向上撞到包住全文的非叶子容器。**不套用 `scanMarkdownBlocks` 的 20 字符下限与英文占比 60% 门槛**,也不把普通 `span/em` 当块(取舍与 Chrome 端 `nearestSafeBlock` 同源:用户已经用鼠标指明目标,再拿统计门槛去否决就是纯粹误判——见 [invariants.md](./invariants.md))。`ensureBlockId` 与自动扫描共用 `nextBlockId` 计数器,同一元素先后走两条路径也只有一个 blockId。定位结果一律有反馈:定位失败提示「未找到可解析的段落」(`flashStatus`,2.5 秒淡出)——快捷键没有菜单那样的"已触发"反馈,静默失败会让用户以为键坏了。**悬停快捷键带开关循环(2026-11-28 spec,Chrome 端同款)**:解析 settle 后再按 =「关」,停在卡片里(`closest("[data-english-syntax-card]")`,卡片建卡时写 `data-block-id` 供反查)或停在**已出过卡的原文**上(`hasAttribute(HIDDEN_ATTRIBUTE)`,卡片插在原文之后,原文是卡片的**兄弟**节点,前一判据拦不住它;CSS 隐藏后 JCEF 的 `:hover` 链在 DOM 变更后不一定重算,两处判据少一处就有一半入口漏判)——两处都走 `renderer.restoreBlock(blockId)` 单块还原(纠错行/详解状态按块收,追问面板仅当锚定句属于该块时随停停靠收走);卡片被收起后原文未隐藏且该块 settle 过再按 =「开」(`renderer.repaintBlock(blockId)` 按既有渲染重画,**绝不走 `registerBlock`**——它会清空句子映射,卡片虽回却点不动;也不重发 `PARSE_BLOCK`,Kotlin 侧句子已 READY,重发只会白亮「解析中」浮层)。解析中(requested 未 settled)停在卡片上提示「该段正在解析中…」,不取消。开关动作与首按共用 400ms 去抖(两条快捷键通道 IDEA Action 与页面 keydown 兼底可能同时到达),窗口内静默忽略。
- **手动扫描模式**:`autoScan=false` 时 `rescan()` 只做 `registerBlock`(渲染器需要 blockId → element 映射),**绝不** `postToHost(VISIBLE_BLOCKS)`。`EnglishSyntaxPreviewPanel.autoScan` **默认 false**,只有 `PreviewSessionConnector.start`(整篇会话)置 true、`StopSyntaxLearningAction` 停止后复位 false;`parseHovered` 刻意不碰它。否则我方插卡引发的 mutation、以及官方重渲染后的 `initialize`(会 `resetScanRegistry` 并清空可见指纹)都会把整篇文档送去翻译(见 [invariants.md](./invariants.md))。段落级「解析中」标记与完成账目改用 `requestedBlocks: Set<string>`(取代此前的计数器):整篇路径整体替换,按段路径 `add`——用计数器的话第二次按快捷键时 `settledBlocks.size` 已经 ≥ 1,完成判定会立刻误判为"全部完成"。
- **可见性**:IntersectionObserver(rootMargin 上下各一屏),不支持时退化为 rAF 节流的 scroll/resize。**start() 先用几何判定(getBoundingClientRect 与视口±一屏)播种首批可见块并立即上报**——JCEF 里 IO 的初始回调不可靠,只依赖它会导致 `VISIBLE_BLOCKS` 永远不发出(见 [invariants.md](./invariants.md))。
- **卡片**:`render.ts` 用 `data-english-syntax-hidden` 隐藏原文、在其后插入 `data-english-syntax-card` 卡片;`restoreAll` 精确删除插件节点与 data 属性。**属性只是标记,真正的隐藏靠 `preview.css` 的 `[data-english-syntax-hidden]{display:none!important}`**(`!important` 压过官方主题里特异性更高的 `p`/`li` 规则,同 Chrome 端注入的隐藏类)——这条规则曾整个缺失,一段翻完屏上有两份文字,而且鼠标停在那份可见原文上再按快捷键就复现「一直显示在翻译状态」(见上面「显式手势的块定位」与 [invariants.md](./invariants.md))。模型文本一律 `textContent`,杜绝 `<img onerror>` 注入。**结构与视觉对齐 Chrome 端 `learning-block.ts`**:三行组件(角色标签/英文原文/中文译文,`roles.ts` 与 Chrome 端 `grammar.ts`/`ROLE_COLORS` 逐值同源)、按角色着色的细下划线、中文角色标签、失败句保留原文 + 「重新解析」按钮、详解面板为「标注行(①角色+英文摘录) + 解释列表 + 语法点 + 整体说明」。**句子惰性注册**:sentenceId 由 Kotlin 权威生成(`s-{blockId}-{index}`),JS 端不做分句;`CORE_STREAM`/`CORE_RESULT`/`CORE_ERROR` 携带 `blockId`,渲染器在消息首次到达时按 blockId 注册句子再渲染——曾因生产路径从不注册句子(`registerSentence` 被当成测试辅助),`#sentences` 永远为空、`entry === undefined` 直接 return,卡片永远不出现。**错误也必须登记句序并保存 Token**:`renderCoreError` 与 result/stream 一样把 sentenceId 写入 `#blockSentenceOrder`；`CORE_ERROR.tokensJson` 即使没有任何流式分片也要保存，失败卡的 `#originalText` 用每个 Token 的 `leadingWhitespace + text` 重建原句。否则首轮和两轮 repair 都失败时，错误提示还在但原句整句消失。**失败行从 record 持久状态渲染**:`failed` 标志与失败文案(`friendlyErrorMessage` 的结果,存 `SentenceRecord.failureMessage`)都在 record 上——任何重画(兄弟句 `CORE_RESULT`、详情开合、纠正成功后的邻居重画)都照常渲染失败行(原文 + 错误 + 重试/纠正按钮),不再依赖触发帧的单帧 options(此前兄弟句一重画,失败句就变成空 section,原文隐藏、按钮全丢,恰是纠正入口最需要出现的时刻);`renderCoreResult` 成功到达时清掉失败状态。**句子排列 = 源序,不是消息到达序**:`#blockSentenceOrder` 累积的是句子 ID,`#repaintBlock` 渲染前按 sentenceId 末尾 `index` 数值升序重排(`bySourceOrder`)——流式分片按模型输出到达可能先吐后半句,若不重排 final 卡片英文顺序会和原文对不上(Chrome 端 `setExpectedSentenceIds` 同语义,这里直接从 sentenceId 推断,宿主无需额外传序)。
- **标点还原**:`CORE_STREAM` / `CORE_RESULT` 同步携带精简源 Token；渲染器像 Chrome 的 `#appendPunctuation` 一样扫描成分覆盖间隙，把句首标点放句容器、成分间和句尾标点附到前一成分英文行。破折号和逗号不成为语法成分，但必须按原空白与源序恰好出现一次。
- **generation 双闸**:页面收到旧 generation 的 `CORE_RESULT`/`DETAIL_*` 一律丢弃(见 [invariants.md](./invariants.md))。
- **详解**:点击成分经 bridge 发 `DETAIL_REQUEST`,面板同时只展开一个详解面板;再次点击同一成分关闭。**面板锚定在「被点成分所在视觉行」正下方**(移植 Chrome 端 `setDetailLoading` 的行判定:被点成分下面还有同句成分时插到该行最后一个成分之后,否则插到句子之后;零尺寸环境退化插句子后)。**加载占位与终态面板必须走同一个落点函数(`#anchorDetail`)**——占位若图省事直接 `sentence.after(panel)`,内容一到就会从句尾跳回点击行(见 [invariants.md](./invariants.md) I-23.3)。曾因 append 到卡片末尾,面板跑到很远的下面。
- **状态反馈**:点「开始句法学习」立即弹 BALLOON;预览页右下角注入 `#english-syntax-status` 浮层(带转圈 spinner,对齐 Chrome 进度胶囊)——扫描完成显示「正在解析 N 段」,每个 `CORE_RESULT`/`CORE_ERROR` 更新「已处理 k 句」,`SESSION_STATE`(Toggle 暂停/继续时由 Kotlin 推送)显示「⏸ 已暂停 / ready/discovered」,`RESTORE_ALL` 隐藏。`SESSION_STATE` 还承载**终态**:通用公式 `ready + failed >= discovered` 显示「✓ 句法解析完成(,N 句失败)」并 2.5s 淡出;纯缓存会话(`state="cacheOnly"`,Kotlin 发会话累计计数)走专属「✓ 缓存命中 x/y 句」分支——命中句经 `applyOutcome` 走 `CORE_RESULT` 上屏渲染(对齐 Chrome 把命中 analyses 放进 CORE_RESULT 返回,浮层的命中计数才有对应译文可看),miss 句保持原文、置 STALE、不计 ready 也不计 failed,通用公式永远凑不满,不绕过的话浮层会卡死在转圈。
- **段落级「解析中」标记**:上报 `VISIBLE_BLOCKS` 后对可见块打 `data-english-syntax-active`(左侧蓝色竖条 + 淡底色 + 呼吸动画,`inset box-shadow` 不参与布局),流式卡片出现后标记跟到卡片上(`renderer.currentElement`),该块首个 `CORE_RESULT`/`CORE_ERROR` 到达即撤;全部可见块出结果后浮层显示「✓ 句法解析完成」并在 2.5s 后自动隐藏——Chrome 端 `BlockActivityMarker`/进度胶囊同款语义。
- **Action 反馈**:Tools 菜单五个 Action 的失败不再静默——`ActionNotifier` 走 `EnglishSyntax` 通知组弹 BALLOON(未找到预览面板 / 服务不可用 / 当前文件尚未开始);Toggle/Stop 的 `update` 与 `actionPerformed` 都 `runCatching` 包住 manager 获取,初始化异常(如 SQLite 缓存)只导致按钮禁用或通知,不再冒泡成 ActionUpdater 的 SEVERE。**每个 markdown 文件独立会话**:五个 Action 一律按「当前文件面板」定位自己的 previewId——前三个再取该 previewId 的 session,按段解析交给 `PreviewSessionConnector.parseHovered` 接线;不再依赖单一 `activePreviewId`,因此一个文件在进行中不会阻塞其它文件开始/暂停/停止(Pause/Stop 只作用于当前文件)。第五个「重新解析全部段落(绕过缓存)」(`ReanalyzeAllAction`)仅会话 RUNNING 可用(stopped/PAUSED 拒,对齐 Chrome `REANALYZE_VISIBLE` 的 stopped 门),调 `reanalyzeAll` 作废全部已解析句子并**同 generation** 指纹重扫——web 侧无新消息,重派走既有 `CORE_RESULT`/`CORE_ERROR`,`requesting` 竖条由页面重新上报的 `VISIBLE_BLOCKS` 重闪(会话层一次性 bypass 标志见 [model-pipeline.md](./model-pipeline.md) 的 IntelliJ 小节)。**但 `update()` 只准用只读的 `findWrappedPanel`(不 `wrap`/`attach`/注入)**:`findPanel` 有注入副作用,放进高频调用的 `update()` 会让「点开工具菜单」就自动初始化 JS、扫描全文、打解析中标记——Kotlin 侧却无 RUNNING 会话,表现为假翻译且暂停/停止灰色(见 [invariants.md](./invariants.md))。`findPanel` 只在点击按钮的 `actionPerformed` 里用。按段解析的 `update()` 更严:只看文件类型与 JCEF 可用性(`PreviewActionSupport.hoverParseEnabled`),连 `findWrappedPanel` 都不调——它挂着快捷键,`update()` 的调用频次比只进菜单的更高。
- **句头追问图标按钮**:`render.ts` 的 `#createChatAsk`——无文字的聊天气泡 SVG 图标(内联、`currentColor` 描边,明暗主题零适配),`aria-label`/`title`「追问这句」(图标无文字,悬停提示承载可发现性);默认半透明、悬停句区或按钮自身 `:focus-visible` 才显现。**只出现在 core 成功句的句头**(流式暂定卡的分析尚未核实、失败句没有已核实划分,都不给追问入口);整卡重画时随之重建。点击**不发任何桥消息**——派发 `CHAT_ASK_REQUEST_EVENT`(冒泡 + composed 的 CustomEvent,载荷 `{sentenceId, anchor}`,anchor 取真实点击坐标、键盘激活的 click 坐标是 0 回落按钮 rect 右下角),`bootstrap-entry` 在 document 级接住开面板;`CHAT_ASK` 要等面板 submit 才由合法 question 驱动。cursor 用 JS 内联 `!important`(官方主题压得过 stylesheet 的 cursor,成分按钮同款坑)。
- **追问对话浮层(`web/chat-panel.ts`)**:Chrome 端 `content/chat-panel.ts` 的结构平移,预览页适配——**无 Shadow DOM**,`english-syntax-chat-*` 类名 + `preview.css` 样式;host 挂 `documentElement`(官方 updateDom 重写 body 带不走浮层),面板本体才是 `position: fixed` 的元素(默认右下 `right:16px; bottom:84px`,与状态浮层的 12px 上下错开,拖动/锚点的 left/top 写它、不写 0×0 的 host)。`bootstrap-entry` 模块载入即 `installChatPanel()`(单例 + seam 注册,面板对象常驻、host 惰性挂载,首次点图标才上 DOM)。图标点击 → `open({conversationId, sentenceId, summary, anchor})`:conversationId 由 bootstrap 铸造(`${previewId}:chat:${n}`,模块级计数器,跨代次不重置),summary 取 `renderer.sentenceText()` 截 40 字符;**锚点弹出**(锚点右下 +14px,视口钳制)——跟着句子走而不是总在右下角。**重开恢复(2026-11-25,Chrome 端同款语义)**:bootstrap 持按句停靠的 `Map<sentenceId, ChatTurn[]>`(快照经 seam 的 `activeConversation()` 读面板未裁剪历史,空会话不入册;LRU 上限 8)——点「关闭」(`dispose` 清态前触发 `onClose`)或换句时停靠,同句再点图标经 `restoreHistory` 恢复气泡与历史、换句则开新会话;conversationId 每次新铸(恢复的是内容不是 id,旧轮迟到照旧被守卫丢弃);头部「新对话」按钮派发 `onNewConversation`,bootstrap 删停靠条目后换新 id `open` 复位。标题栏可拖动(pointerdown/move/up 挂 document,按钮起手不算拖),锚点覆盖拖动落点、dispose 后重开沿用落点。多轮流式:`CHAT_STREAM` 按 conversationId 对账后**全量替换**当前回答气泡,`CHAT_RESULT` 校平收尾;**assistant 气泡经 `web/chat-markdown.ts` 受限 markdown 渲染**(Chrome 端平行实现,子集/安全约束同款:只经 `createElement`/`textContent` 绝无 innerHTML,只渲染 assistant 气泡,未闭合标记字面显示;`ChatTurn.content` 与桥消息存原始文本,渲染纯在显示层),元素样式活在 preview.css 的 `.english-syntax-chat-message--assistant` 后代选择器;错误渲染红色气泡并撤销悬空用户轮,**`REQUEST_CANCELLED` 前缀渲染为中性 notice 气泡**(「本轮回答已取消,可重新提问」,Kotlin `chatFailureText` 的「码名：详情」形状按前缀识别),无 pending 轮也画气泡(Kotlin「原句已失效」路径)。**换代失效**:`initialize()` 开头 dispose 面板并清锚定句与停靠(stale 会话的锚定句已随 DOM 作废;重扫同一批元素 sentenceId 会沿用,停靠若不随换代清空,重开即复活 stale 会话),dispose 后面板对象常驻、seam 保持注册,迟到的 `CHAT_*` 被 conversationId 空值守卫静默吞掉,下次点图标照常重开;在飞 `CHAT_ASK` 不主动取消,由 Kotlin 侧 `stop()`/`onGenerationChanged`/面板关闭(`Disposer` → `disposePreview`)的 `cancelDocument("${documentId}:chat")` 回收。深色主题全套覆盖(`[data-english-syntax-dark="true"]`,面板自带浅色底不随主题换会成暗页白补丁);Enter 提交 / Shift+Enter 换行(`isComposing` IME 门)、maxlength 2000、发送中禁用输入。
- **朗读三层喇叭(与 Chrome 端对等)**:句头整句(紧跟「问」按钮)、面板条目(wrapper 兄弟,流式不挂)、面板焦点(下钻/返回随重画换层级);按下态 `aria-pressed`、点新接管、超 2000 字符或无回调不挂。点击经构造回调由 bootstrap 发 `TTS_SPEAK`/`TTS_STOP`,失败回 `TTS_ERROR` 复位(`speakFailed`)。每个预览会话一个 `SpeechSpeaker`(多预览各自独立);`stop()`/换代/`disposePreview` 三处 `shutdown()`。macOS `say -v ?` 白名单挑语音(名单与 chrome-plugin speech.ts 同源各自维护),Linux 缺 spd-say/espeak 时 `TTS_ERROR` 明示安装。设置页「朗读语音源」配置云端端点后,speaker 默认换 `CloudSpeechSpeaker`(云端包装本地兜底,speak 即返不阻塞桥泵;未配置/失败回落本地,双失败才异步 `TTS_ERROR`——详见 [model-pipeline.md](./model-pipeline.md) §12)。
- **内联纠正输入行(F2)**:失败行的「重新解析」旁加「纠正」小按钮——但**只给 `hadCore` 的句子**(曾有已核实划分后被失败重画覆盖的,如详解失败 quirk;Kotlin 侧 record.core 仍在,纠正以它为底稿),全新 core 失败句从未有过核实划分,不设按钮。点击只派发 `CORRECTION_OPEN_EVENT`(冒泡 + composed 的 document 级事件,chat 图标同款模式),`bootstrap-entry` 接住调 `renderer.openCorrection`;**`FEEDBACK_REQUEST` 只由输入行的提交驱动**(那时才有合法 feedback)。行本体是 textarea + 提交/取消按钮 + 隐藏 error 槽(`english-syntax-feedback-*` 类名,preview.css 样式),maxlength 2000、Enter 提交 / Shift+Enter 换行(`isComposing` IME 门)、**同时只保留一行**(详解面板同款取舍),行挂在卡片(或还原后的原文块)**正后方**——整卡重建与 `#restoreBlock` 后都重贴(`#placeCorrectionRow`),纠正行随旧句子一起作废(换代重扫后 sentenceId 会复用,悬着的旧行会被新句误认)。**提交的上限守卫前置到进 waiting 之前**——textarea maxlength 只是 UI 缓冲(直接改 value 可绕过),若只靠 bootstrap 回调的静默 return 兜底,行已全禁用且永无 `FEEDBACK_ERROR` 回来,等于自己把自己锁死在等待态。提交后行整体禁用(「提交中…」);`FEEDBACK_ERROR` 的 message 就地显示在 error 槽、输入恢复、草稿保留、可重试(且只收 waiting 态的错误,编辑中的迟到错误不覆盖新一轮输入);成功结果走既有 `CORE_RESULT` 重画,输入行随之移除。**失败绝不触碰句卡**:对 had-core 句做失败重画会把仍在 Kotlin 侧的核实划分抹掉(Kotlin 侧同样绝不自发 `CORE_ERROR`)。

## 静默错标审计(2026-09-12 起)

「通过校验但标错」(如章节编号独立成 `FRAGMENT_HEAD`、句末引用单独成成分)不报错、写缓存、长期显示,只看 failures 会把它算成成功。`chrome-plugin/scripts/silent-mislabel-audit.mjs` 消费固定审计集(`shared-fixtures/audit-silent-mislabel.json`)与真机报告,输出两轴判定(运行:未运行/未终态/校验失败/通过 × 裁决:待裁决/满足局部约束/满足完整 gold/违反约束/违反 gold)与两个比率:静默错标率(分母 = 已裁决且已通过,分母 0 报 N/A)、正确率下界(分子只计命中完整 `acceptedAnalyses` 的项,局部约束通过与待裁决都不计入)。三条硬约束:①局部 constraints 只能报告 `meets-constraints`,不得冒充整句 gold(spec D9);②完整答案必须逐组整体匹配,不能跨答案拼接;③预测必须带逐句终态证据(`sentenceTerminals` 的 `phase === "ready"`),没有证据一律 `not-terminal`——流式分片会先建 sentence DOM 但仍在 `requesting`,把它当通过会让审计分母被临时状态污染。oracle 自校验用生产 tokenizer 重算 tokenCount,并拒绝越界 span;新增审计类别时须人工裁决期望答案并升 `oracleVersion`。


## 科学页面脚注与成分划分

LaTeXML 脚注必须在 `readable-dom-text.ts` 按 DOM 结构整棵排除。原因不是视觉洁净,而是句法正确性:句号后紧贴 `<sup>2</sup>` 会文本化成 `.2`,主边界正则不认边界,两句粘成长句后模型会把裸数字编成 `FRAGMENT_HEAD`。纯文本分句层禁止猜脚注,因为它无法区分 `uncertainties.2` 与 `IV.2 Implications`。
