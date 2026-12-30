# English Syntax Learning —— 英语句法学习（双平台）

本机配套服务的管理员请看[网页开通与模型切换](docs/product/first-learning.md#管理员开通步骤)：保存配置 → 设置预算 → 逐版本试解析 → 发布默认和任务分配 → 仅本人试用。普通读者无需填写服务密钥。以下插件自配示例不属于后台设置；本机服务尚未完成真人付费验收。

[![CI](https://github.com/javaside/english-syntax-extension/actions/workflows/ci.yml/badge.svg)](https://github.com/javaside/english-syntax-extension/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/javaside/english-syntax-extension)](https://github.com/javaside/english-syntax-extension/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/javaside/english-syntax-extension/total?label=downloads)](https://github.com/javaside/english-syntax-extension/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**[⬇️ 下载最新版](https://github.com/javaside/english-syntax-extension/releases/latest)** · [▶ 视频演示](https://www.douyin.com/video/7682734620672118031) · [更新日志](CHANGELOG.md) · [参与贡献](CONTRIBUTING.md)

![Chrome 扩展实际效果：网页英文段落被替换为句法拆解卡片，点击成分展开详解](docs/images/chrome-syntax-annotation.png)

*Chrome 扩展实际运行效果：原网页里的英文段落被替换为句法拆解卡片——每个成分一行「角色 / 英文原文 / 中文释义」，点击任一成分（图中为定语从句）即懒加载它的内部结构、语法点与整体解释。*

▶ 静图不过瘾？[完整操作演示视频（抖音）](https://www.douyin.com/video/7682734620672118031)。

**[产品路线图 ROADMAP](ROADMAP.md) · [首段学习与验收](docs/product/first-learning.md) · [本机管理员登录与二次验证](docs/product/admin-web.md#本机管理员登录与二次验证) · [开发环境](docs/architecture/build-test-release.md)**

仓库包含两个学习客户端和可选的纯 Java 后端 `syntax-api/`。独立 Web 工程 `syntax-portal/` 提供本机管理登录、模型配置、积分预算、试解析及调用记录。见 [本机安装与管理](docs/product/first-learning.md#二本机安装与管理) 和 [验收记录](docs/product/m0.md)。官方服务处于开发验收阶段，不代表已在公开下载包中开放。以下自配用法仍可独立使用：

- **`chrome-plugin/`** —— Manifest V3 Chrome 扩展：把网页中的英文段落替换为**逐句句法拆解卡片**（成分角色 / 英文原文 / 成分中文释义三行对照），点击任意成分再懒加载该成分的详细语法解析。分析由你自己配置的 OpenAI 兼容模型完成（DeepSeek、本地 Ollama、任何兼容 `/chat/completions` 的服务）。**[↓ 直接往下读]**
- **`intellij-plugin/`** —— IntelliJ IDEA Markdown 预览插件：在 IDEA 自带的 Markdown 预览里做同样的句法拆解，SQLite 缓存与 Chrome 扩展互通（可导入导出），API Key 存 PasswordSafe。使用说明见下方[「IntelliJ 插件」](#intellij-插件)一节。

两个运行时不共享运行代码，只共享契约（分句/缓存键向量由 `shared-fixtures/` 双端测试同时钉住）。

## 功能特性

**两个平台共有的核心体验：**

- **逐句成分拆解卡片**：英文段落就地替换为「成分角色 / 英文原文 / 中文释义」三层对齐的卡片，主谓宾定状补 + 五类从句按类型着色，不打断阅读位置；
- **点击成分看详解**：懒加载该成分的内部结构、语法点与整体解释，详解按成分区间单独缓存；
- **快捷键解析单段**：鼠标停在某段上按 `Alt+T` 只解析那一段，会话没启动也能直接按（自动轻量启动，不触发全文扫描）——长文档不必为了看一段付出上百次模型请求。两端都可改键：Chrome 在 `chrome://extensions/shortcuts`，IntelliJ 在 `Settings → Keymap`；
- **任意 OpenAI 兼容模型**：多套配置可切换，保存时探测端点能力（JSON Schema / 流式 / 思考控制），不支持时自动降级，无需手动适配；
- **句子与成分朗读**：句头喇叭读整句、详解面板读成分（发音查证）；默认系统本地语音零联网，可选接云端神经 TTS（如硅基流动 CosyVoice2），失败自动回落本地——见[配置朗读语音源](#配置朗读语音源可选)；
- **思考模型自动关思考**：默认要求模型不做推理直接作答（实测单句从 153 秒降到 1.4 秒），端点拒绝该参数时自动去掉重发；
- **按句缓存，跨端互通**：缓存键按规范化句文本加契约版本构造，与模型地址、模型名无关——换模型换配置仍命中；Chrome 扩展（IndexedDB）与 IntelliJ 插件（SQLite）的缓存可双向导入导出；
- **流式渐进渲染 + 视口驱动增量分析**：段落边生成边显示（成分逐个出现），只解析看得见与邻近的段落，滚动到哪解析到哪；端点不支持流式时自动回落整段返回；
- **可逆替换**：任何时刻停止学习都能完整恢复原文，不改动你的文件或页面；
- **两种数据路径**：自配模型直连，不需要官方账号。启用官方服务的构建通过后端授权、计量和调用供应商，详见[隐私政策](PRIVACY.md)。

**Chrome 扩展独有：** 右键菜单解析选区或指定区域；纠错重解析（按你写的说明重解析该句，结果单独缓存）；工具栏弹窗里的会话控制与进度。

**IntelliJ 插件独有：** 在 IDEA 默认的 Markdown 预览内工作（无需切换 provider）；API Key 存系统级 PasswordSafe；`Tools → 句法学习` 提供四个 Action——开始句法学习 / 解析鼠标悬停的段落（`Alt+T`）/ 暂停 / 停止并恢复原文。

## 环境要求

- Chrome 扩展（普通使用）：Chrome / Chromium ≥ 120（Manifest V3、`storage.setAccessLevel`），不需要 Node
- IntelliJ 插件（普通使用）：IntelliJ IDEA（Community / Ultimate）2025.1+，需 JetBrains Runtime（IDEA 默认运行时即含 JCEF）
- Chrome 扩展开发：另需 Node.js ≥ 22.20（`chrome-plugin/package.json` 的 `engines` 是硬要求）、npm ≥ 10
- IntelliJ 插件开发：另需 JDK 21 + Gradle（仓库根 `./gradlew ...`），web 桥测试在 `intellij-plugin/` 里 `npm ci`

## 安装

### Chrome 扩展

推荐直接下载打包好的版本，不需要 Node 环境：

1. 到 [Releases](https://github.com/javaside/english-syntax-extension/releases) 下载最新的 `english-syntax-extension-vX.Y.Z.zip`；
2. 解压到一个**不会被删掉**的目录（Chrome 每次启动都会从这个目录读取）；
3. 按下面「加载到 Chrome」的步骤选择该目录。

各版本的变化见 [CHANGELOG.md](CHANGELOG.md)。

### IntelliJ 插件

1. 从[ Releases](https://github.com/javaside/english-syntax-extension/releases) 下载 `intellij-plugin-X.Y.Z.zip`（或按[「打包分发」](#打包分发)自行构建）；
2. IDEA 里 `Settings/Preferences → Plugins → ⚙ → Install Plugin from Disk…`，选择该 zip，按提示重启；
3. 要求 IntelliJ IDEA 2025.1+ 且运行时含 JCEF（IDEA 官方发行版默认满足；若你换过运行时，见下方故障排查）。

## 从源码构建

```bash
git clone https://github.com/javaside/english-syntax-extension.git
cd english-syntax-extension/chrome-plugin
npm ci          # 安装依赖
npm run build   # 类型检查 + 产出 dist/
```

IntelliJ 插件从源码构建（需 JDK 21）：仓库根 `./gradlew :intellij-plugin:buildPlugin`。

## 打包分发

### Chrome 扩展 zip

在 `chrome-plugin/` 里：

```bash
npm run package   # = npm run build + scripts/package-extension.mjs 打 zip
```

产物是 `chrome-plugin/release/english-syntax-extension-vX.Y.Z.zip`（名字带版本号，内容为解压即用的 `dist/`，已剔除 source map）。想本地验证这个 zip：解压到任意目录，按「加载到 Chrome」选择该目录即可——与下载 Release 包的用法完全一致。

### IntelliJ 插件 zip

仓库根（需 JDK 21）：

```bash
./gradlew :intellij-plugin:buildPlugin
```

产物是 `intellij-plugin/build/distributions/intellij-plugin-X.Y.Z.zip`。在 IDEA 里安装：`Settings → Plugins → ⚙ → Install Plugin from Disk…` 选择该 zip。需要 JetBrains Runtime（JCEF）的 IDEA 运行时，社区版 2025.1+ 可用。

### 正式发版

发版有专门的流水线（版本一致性校验、全套门禁、CHANGELOG 切片、CI 建 draft release），维护者走 `chrome-plugin/` 里的 `npm run release -- X.Y.Z`，细节见[构建·测试·发布文档](docs/architecture/build-test-release.md)。

## 加载到 Chrome

1. 打开 `chrome://extensions`；
2. 右上角开启「开发者模式」；
3. 点「加载已解压的扩展程序」，选择解压出的目录（从源码构建则选 `dist/`）；
4. 工具栏出现扩展图标即加载成功。

> Chrome 会周期性提示「禁用开发者模式扩展」，选择保留即可——本扩展只通过 GitHub Release 分发，未上架应用商店。

## 配置模型（选项页）

右键扩展图标 →「选项」，或在弹窗中点右上角 ⚙︎（未配置模型时主按钮就是「去配置模型」）。

**示例一：DeepSeek**

| 字段       | 值                            |
| ---------- | ----------------------------- |
| 配置名称   | DeepSeek                      |
| Base URL   | `https://api.deepseek.com/v1` |
| API Key    | 你的 DeepSeek Key             |
| 模型名     | `deepseek-v4-flash`           |
| 超时（秒） | 120                           |

> 模型名以 [DeepSeek 官方文档](https://api-docs.deepseek.com/zh-cn/) 为准：当前推荐 `deepseek-v4-flash`（更强但更贵可选 `deepseek-v4-pro`）；旧模型名 `deepseek-chat`、`deepseek-reasoner` 已于 2026-07-24 弃用。测试连接若提示「已自动采用兼容模式」属正常现象（DeepSeek 不提供 JSON Schema 严格模式），不影响任何功能。思考模型（Qwen3、DeepSeek v4 等）会为一句话先生成上万 token 推理——扩展默认已要求模型不做思考，端点不接受该参数时会自动去掉并重发，**无需任何设置**，一般 2 秒内返回。

**示例二：本地 Ollama**

| 字段       | 值                                    |
| ---------- | ------------------------------------- |
| 配置名称   | 本地 Ollama                           |
| Base URL   | `http://localhost:11434/v1`           |
| API Key    | `ollama`（Ollama 不校验，但字段必填） |
| 模型名     | `qwen2.5:14b` 等已拉取的模型          |
| 超时（秒） | 120（本地推理较慢）                   |

点「测试连接」会：请求**该模型地址的精确主机权限**（Chrome 弹出授权框，需手动允许）→ 发送一次最小 JSON 探测请求 → 报告该模型是否支持 JSON Schema 结构化输出（不支持会自动使用兼容模式）。

## 配置朗读语音源（可选）

朗读默认用系统本地语音（零网络、零费用）。想要神经 TTS 的音质，可接一个 OpenAI 兼容的云端语音端点（以[硅基流动](https://cloud.siliconflow.cn)为例：注册后左侧「API 密钥」新建一个 `sk-` 开头的 Key，账户充少量余额即可）。

**Chrome 扩展**：选项页往下翻到「朗读语音源」节——

| 字段           | 值                                        |
| -------------- | ----------------------------------------- |
| 使用云端语音朗读 | 勾选                                      |
| 语音服务地址   | `https://api.siliconflow.cn/v1`（已预填） |
| 语音密钥       | 你的硅基流动 Key                          |
| 语音模型       | `FunAudioLLM/CosyVoice2-0.5B`（已预填）   |
| 音色           | anna / alex / benjamin / charles / david / diana |

点「保存语音源」：勾选状态下保存会弹一次该地址的站点授权（与模型配置同款，只申请你填的那一个地址）。**下次点「开始学习」起生效**；配置独立于模型配置——LLM 和 TTS 可以不同家。

**IntelliJ 插件**：`Settings → Tools → English Syntax Learning` 的 **Speech source** 组，字段同上；先点 **Test speech**——打一次 5 字符合成验证配置，balloon 直接告诉你通不通。Apply 保存（Key 存系统级 PasswordSafe，不进配置文件）。已打开的预览最迟 5 秒后生效。

> 云端任何失败（网络 / Key 无效 / 余额不足）都会自动回落本地系统语音，朗读永远有声；Chrome 侧回落时 Console 会提示一次原因。不勾选开关时行为与之前完全一致。单次朗读上限 2000 字符。

## 使用（Chrome 扩展）

1. 打开一篇英文文章页面（`http`/`https`）；
2. 点扩展图标 →「开始学习」（弹窗只有这一个主按钮，随状态变化）；
3. 或者不开整页学习：把鼠标悬停在某个段落上按 `Alt+T`（Mac：`Option+T`），只解析该段；快捷键可在 `chrome://extensions/shortcuts` 修改；
4. 视口内及附近的英文段落被替换为句法标注：成分名在上、按成分类型着色的细下划线、中文翻译在下；向下滚动增量分析；
5. 解析期间页面右下角有进度胶囊（「句法解析中 n/m」），完成后自动消失；
6. 点击任意成分 → 懒加载该成分的详细解析；
7. 主按钮即状态机：解析中点击=「暂停」，暂停后点击=「继续学习」，全部完成后点击=「恢复网页原文」；
8. 切换模型：设置页「已保存配置」选中目标配置 →「设为启用」（当前启用项带「（启用中）」标记）。

## IntelliJ 插件

在 IDEA 里阅读英文 Markdown（文档、笔记、README）时，把默认的 Markdown 预览变成句法学习界面。**不修改源文件**，停止后完整恢复官方预览。

**使用步骤：**

1. `Settings → Tools → English Syntax Learning` 配置模型（与 Chrome 扩展同一套配置思路：Base URL / API Key / 模型名 / 超时；可存多份，一份为 Active）。API Key 存系统级 PasswordSafe，不进任何配置文件或日志；朗读想用云端语音，在同一页的 **Speech source** 组配置（见上文「配置朗读语音源」）；
2. 打开一个 `.md` 文件并切到预览（`Ctrl/Cmd+Shift+A` 搜 "Preview"，或编辑器右上角的预览图标）——用 IDEA 默认预览即可，插件不需要你切换任何 provider；
3. 菜单 `Tools → 句法学习 → 开始句法学习`；
4. 或者不开整篇：把鼠标停在预览里某个段落上按 `Alt+T`（Mac：`Option+T`），只解析那一段——会话没启动时会自动轻量启动，不触发全文扫描；键位在 `Settings → Keymap` 里搜「解析鼠标悬停的段落」修改；
5. 预览中可见及附近的英文段落被替换为句法卡片，点击成分看详解——体验与 Chrome 扩展一致；
6. 预览页右下角有进度浮层；`Tools → 句法学习` 里可暂停 / 继续 / 停止（停止即恢复原文）；
7. Markdown 源文件继续编辑时预览会重渲染，插件自动换代重新扫描，未变化的句子直接从缓存恢复。

**缓存与互通：** 设置页 `Cache limit (MB)` 设上限，`Cache usage` 一行显示已缓存条目数与估算占用，旁边 `Clear cache` 一键清空（先弹确认框，清完在状态行回报清掉了多少条）；`Import cache` / `Export cache` 可导入 Chrome 扩展导出的缓存文件（反向亦可），同一批文档两端阅读零重复请求。

## 权限说明（Chrome 扩展）

| 权限                        | 用途                                                                              |
| --------------------------- | --------------------------------------------------------------------------------- |
| `activeTab` + `scripting`   | 仅在你点击「开始学习」后向当前标签页注入内容脚本                                  |
| `storage`                   | 保存模型配置；已设置 `TRUSTED_CONTEXTS`，**内容脚本（网页侧）读不到你的 API Key** |
| `contextMenus`              | 右键菜单入口                                                                      |
| `optional_host_permissions` | 模型 / 语音源地址按需精确授权（保存配置时才弹授权框），不预先索要任何网站权限   |

清单中**没有**预置 `host_permissions`——扩展默认无权访问任何网站或模型地址。

（IntelliJ 插件不申请任何系统权限：只在 IDEA 内的 Markdown 预览里工作，模型请求由 IDE 进程直接发出，网络访问范围就是你自己填的模型端点。）

## 发送给模型的内容与隐私

- 发送：被分析段落的**英文句子文本及分词结果**、你的纠错反馈文本；
- 不发送：页面 URL 以外的浏览记录、Cookie、表单内容、页面截图；
- API Key 仅存于扩展的 `chrome.storage.local`（受 TRUSTED_CONTEXTS 保护），**不做加密**——请注意任何能读取你 Chrome 用户目录的本地程序理论上都能拿到它；不要在共享电脑上保存高价值 Key。

完整的隐私声明见 [PRIVACY.md](PRIVACY.md)。

## 缓存

分析结果缓存在扩展的 IndexedDB 中（核心/详解/纠错三类）。**缓存键含规范化句文本、schema 版本、提示词版本与（详解的）成分区间——刻意不含模型地址与模型名**，所以换模型、换配置后同一句话仍命中缓存，换页重读**零模型调用**；反过来，升级里改动了提示词就会作废对应那一类的旧缓存（改 core 规则不牵连已有详解），这种升级会在[更新日志](CHANGELOG.md)里写明。精确公式见 [docs/architecture/protocol.md](docs/architecture/protocol.md)。选项页可设置缓存上限（10–200 MB）并一键「清空缓存」（不会删除模型配置），还能把缓存导出成文件（与 IntelliJ 插件互通导入）。

## 不支持的页面

`chrome://`、`chrome-extension://`、Chrome 应用商店、PDF 查看器、本地 `file://`（除非你在扩展详情里手动允许）等无法注入内容脚本，弹窗会提示「此页面不支持句法解析」。

IntelliJ 插件只处理 Markdown 预览里的正文段落；代码块、表格、数学公式、Mermaid 图、脚注区域不解析。

## 开发与测试

Chrome 扩展（在 `chrome-plugin/` 里）：

```bash
cd chrome-plugin
npm test              # 单元测试（vitest，800+ 用例，含架构文档同步断言）
npm run test:e2e      # 端到端测试（Playwright + 真实 Chromium 加载 dist/，本地模型伪服务，无外网依赖）
npm run build         # 类型检查 + 构建
npm run lint          # ESLint（typescript-eslint typeChecked）
npm run format:check  # Prettier
```

IntelliJ 插件（Kotlin 测试在仓库根跑，web 侧 TS 测试在 `intellij-plugin/` 里跑）：

```bash
# 仓库根
./gradlew :intellij-plugin:test :intellij-plugin:buildPlugin

# intellij-plugin/ 里
npm ci && npm test    # 预览页桥协议/渲染的 vitest（happy-dom）
```

首次跑 E2E 需要 `npx playwright install chromium`。

E2E 说明：MV3 可选主机权限的授权框是**原生对话框**，无法在无头环境自动点击，因此 E2E 构建会把 dist 复制到临时目录并把两个回环地址提升为必需 `host_permissions`；正式 `dist/manifest.json` 保持可选授权不变，且有专门用例断言这一点。测试语料见 `chrome-plugin/tests/fixtures/teaching-sentences.json`（12 类句型 × 3 句），CI 只校验分词与覆盖不变量，从不断言某个模型的唯一正确拆分。

## 故障排查

| 现象                                                  | 原因与处理                                                                                                                                                                                    |
| ----------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 测试连接提示「鉴权失败」 / 学习卡片显示 `AUTH_FAILED` | API Key 错误或已吊销。修正 Key 保存后点卡片上的「重新解析」；同一无效 Key 会被暂停以避免反复计费请求，**更新 Key 后自动恢复**                                                                 |
| 卡片短暂等待后才出结果，偶发 `RATE_LIMITED`           | 命中限流（HTTP 429）。扩展会按 `Retry-After` 自动重试；频繁出现请降低滚动速度或换用限流更宽松的模型                                                                                           |
| 测试连接提示「网络连接失败」                          | Base URL 写错、服务未启动，或是**浏览器 CORS/私网限制**：远程服务需允许来自扩展的跨域请求（正常的 OpenAI 兼容服务都允许）；本地服务请确认用 `http://localhost` 或 `http://127.0.0.1` 并已授权 |
| 测试连接提示「未获得模型地址访问权限」                | 你在授权框点了拒绝。重新保存配置并在弹出的授权框中选择「允许」                                                                                                                                |
| 卡片显示 `INVALID_MODEL_OUTPUT`                       | 模型返回的 JSON 连截断救援（自动补齐未闭合的字符串/数组/对象、丢掉不完整的最后一项）加一次结构修复都没救回来。点「重新解析」重试，或换用结构化输出更稳定的模型（选项页会探测 JSON Schema 支持）。只是断在半句上时通常会自动救回，同一批里其他句子也不再被连坐判死 |
| 卡片显示 `MALFORMED_MESSAGE`                          | 扩展内部消息不合协议或不受支持——**与模型无关，不用换模型**。多半是升级扩展后页面上还留着旧版内容脚本，刷新页面即可；仍复现就在 `chrome://extensions` 里重新加载扩展                          |
| 句子显示 `SENTENCE_TOO_LONG`                          | 单句超过 2000 字符（多为伪正文），该句跳过，不影响其他句子                                                                                                                                    |
| 部分句子成功、个别句子失败                            | 设计如此——失败按句隔离，失败句保留原文并提供「重新解析」按钮                                                                                                                                  |
| IntelliJ 里「开始句法学习」灰色不可点                  | 当前选中的文件不是 Markdown，或运行时不支持 JCEF——切换到含 JCEF 的 JetBrains Runtime（IDEA 官方发行版默认满足）后重启                                                                        |
| IntelliJ 点了开始但提示「未找到 Markdown 预览面板」    | 先打开 `.md` 文件的预览（编辑器右上角预览图标），再执行开始                                                                                                                                   |

## 目录结构

```
english-syntax-extension
├── chrome-plugin/             # Chrome MV3 扩展（完整 npm 工程）
│   ├── manifest.json          # MV3 清单（构建期生成 dist/manifest.json）
│   ├── src
│   │   ├── background/        # Service Worker：消息路由、分析服务、缓存、调度、OpenAI 兼容适配器
│   │   ├── content/           # 内容脚本：扫描、视口观察、学习卡片（Shadow DOM）、原文替换/还原
│   │   ├── language/          # 分句、分词、模型输出校验
│   │   ├── options/ popup/    # 选项页与弹窗
│   │   └── shared/            # 协议、错误码、语法角色等共享类型
│   ├── scripts/               # 打包、发版、lint 基线、文档漂移检查等工程脚本
│   └── tests/                 # Playwright E2E、伪模型服务、固定页面与教学语料
├── intellij-plugin/           # IntelliJ IDEA Markdown 预览插件
│   ├── src/main/kotlin/       # Kotlin：领域模型、调度、SQLite 缓存、JCEF 桥、会话与 Action
│   ├── src/main/resources/web # 预览页 TS（扫描/渲染/桥），测试在子目录 npm 独立跑
│   └── build.gradle.kts       # Gradle IntelliJ Platform 构建
├── shared-fixtures/           # 双端共享的契约与测试向量（TS/Kotlin 同时消费）
├── docs/
│   ├── architecture/          # 架构文档：总览、模块地图、协议、两条主链路、不变量
│   └── superpowers/           # 各功能的设计稿与实现计划（写于实现之前）
└── .github/                   # CI（三 job）、发版流水线、issue 模板、dependabot
```

想深入代码，先读 **[架构文档](docs/architecture/README.md)**：一页概览 + 「要改 X 就去 Y」索引 + 已踩过的坑清单，比通读源码快得多。日常开发的门禁与工程约定见 [`AGENTS.md`](AGENTS.md)。

## 许可证

[MIT](LICENSE)

## 参与与反馈

- 提问题或提建议：[Issues](https://github.com/javaside/english-syntax-extension/issues)
- 想动手改：先看 [CONTRIBUTING.md](CONTRIBUTING.md)，尤其是「lint 基线是恰好 1 个错误」和协议三层校验那几条
- 隐私说明：[PRIVACY.md](PRIVACY.md)——不收集任何数据，开发者收不到你的任何信息
- 安全问题：请走 [私密报告](https://github.com/javaside/english-syntax-extension/security/advisories/new)，不要开公开 issue，详见 [SECURITY.md](SECURITY.md)
- 参与本项目即表示你同意遵守 [行为准则](CODE_OF_CONDUCT.md)
