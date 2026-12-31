# 构建、测试与发布

Chrome `official.spec.ts` 用回环假服务切换 EXHAUSTED → AVAILABLE，多窗口换号通过导出分区核对而非在界面暴露 ID。`deploy/local-clients-test.mjs` 另在固定 ID 的本机构建中替换 SW 的 identity 和 fetch，主动关闭发起授权的弹窗页，检查中途切换标签后焦点不变，再主动打开设置验证 NOT_CONFIGURED 与请求清单，不接真实栈。`bash deploy/local-clients.sh --chrome-only` 仅从 HEAD 构建并验证固定 ID 的 `build/local-clients/chrome/`，不执行 Gradle、不替换 IDEA 产物。

供应商变更回归：IDEA `OfficialAuthTest.supplierChangeKeepsPartitionButRequiresNewConsent` 检查旧包、未知原因及重新授权动作；Chrome `official-auth.test.ts` 验证重启后不派发，`options.test.ts` 验证实际点击。`portalBrowser` 在探测前验证短头值拒绝，`FirstLearningTest.managedRouting` 通过回环供应商验证普通派发及回显拒绝。升级 V15 前检查受管凭据长度和公开基址，旧短值需轮换并重新试调、发布。

## M0 隔离联调（可选，不发布）

根目录 `env -i PATH="$PATH" HOME="$HOME" JAVA_HOME="${JAVA_HOME:-}" bash deploy/local-clients.sh --m0`。要求本地 Node 22、Chrome npm 依赖和 Playwright Chromium、JDK 21、Gradle 离线依赖、本机 Docker socket 和 Testcontainers 镜像。复用 `git archive HEAD` 的 Chrome 本机构建（未提交客户端改动不生效），后端和脚本用当前目录。`--m0` 排除工作树私有配置，默认取 HEAD 的基线，也可通过 `M0_INIT` 传入绝对路径的受信隔离 Gradle init 脚本。Spring 必须先绑定测试端口 127.0.0.1:28765，冲突即失败，不停止已有服务。测试在临时构建目录启动，不读仓库 `.real-local`；PG、Redis、模拟 GitHub、模拟 Flash SSE、英文页均独立动态端口。结束删除临时构建，不覆盖 `build/local-clients`。全量后端可用同一净环境执行 `./gradlew --offline -p syntax-api -PisolatedTests test bootJar`。

先执行 `(cd syntax-portal && npm test && npm run build)`。`ChromeLearning` 使用测试类路径、隔离复制的门户 dist 和 `LocalLoginTest` 夹具；不预置模型或验证证据，Vue 白名单登录后保存草稿、配置预算、逐版本试解析、发布默认并启用仅本人试用。网页一笔加插件三笔均在最近调用展开核对，第二账号仅缓存、零新增；`deploy/m0.mjs` 在两个新 profile 用 CDP 点击 `chrome.action.openPopup()` 的原生弹窗，普通标签打开同 URL 会被 `sender.tab` 门拒绝。只把 `launchWebAuthFlow` 的窗口换成可操作标签，原样交还 Spring 同意页 POST 的 Chromium 回调 Location；不替换 fetch、不写授权。真实过滤链、PKCE、设备令牌、控制台白名单登录、仅本人策略、网关、账本和 Flash 客户端都在链上。取消与允许均等待 learningReady 对齐，在重开弹窗前检查活动窗口、标签、原文档和请求清单；模拟上游核验 deepseek-flash 与 thinking.type=disabled，再对照控制台和 PG 结算。未覆盖原生身份窗口、系统 Alt+T、真实 GitHub/供应商与账单。

## 在 IDEA 导入后端

打开仓库根目录，在 Gradle 工具窗口同步所有 Gradle 项目。根 `settings.gradle.kts` 通过 `includeBuild("syntax-api")` 关联独立的 `syntax-api` 构建，使用 JDK 21。`./gradlew projects` 的 Included builds 应列出 `:syntax-api`，可运行 `./gradlew :syntax-api:compileJava` 或继续用 `./gradlew -p syntax-api compileJava`。仅客户端的归档不含后端，会跳过关联。

## 正式 Server 的本机 GitHub 登录

在下述开发 Mac 环境另需 Python 3、离线 Gradle 缓存和 `postgres:17-alpine`、`redis:8-alpine`。新建独立 [GitHub OAuth App](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/authorizing-oauth-apps)，首页 `http://127.0.0.1:18765/login/page`，回调精确填写 `http://127.0.0.1:18765/login/github/callback`。仅本人可信机器使用 HTTP 回环。

IDEA 开发：在根目录 `bash deploy/real-local.sh infra` 仅启动 PostgreSQL 和 Redis，并生成 Git 忽略、仅本人可读的 `.real-local/idea.properties`。已有 demo 占用 18765 时先 `bash deploy/local.sh stop`。从仓库根目录直接运行 `Server.java` 时，只需启用 `local`，该 profile 会自动导入 `.real-local/idea.properties` 和可选的 `.real-local/github.properties`。若缺少数据库配置，Flyway 会报 `no password was provided`，先执行上述 infra 命令，不要把口令写进仓库。也可同步 Gradle 后选 `Syntax Server` 直接 Run/Debug（JDK 21，工作目录为 `syntax-api`，共享配置中的 `../.real-local` 相对此目录解析，不要照搬到仓库根目录）。若 IDE 模块命名不同，在 Edit Configurations 的 classpath 选择包含 `dev.codetui.syntax.Server` 的 main 模块。GitHub 可选：执行 configure 后重启，或在本地环境中提供两个变量，勿写入共享运行配置。不要同时执行 up 和 IDEA Run。

```bash
bash deploy/real-local.sh configure  # 终端不回显，依次输入 Client ID 与 secret
bash deploy/real-local.sh up         # 前台运行正式 bootJar；Ctrl-C 后再停数据服务
bash deploy/real-local.sh stop       # 仅停 syntaxreallocal，保留卷
```

也可由秘密管理器同时注入 `LOGIN_GITHUB_ID`、`LOGIN_GITHUB_SECRET`，优先于 `.real-local/github.properties`（旧版 `.real-local/github` 仅供脚本 up 兼容，IDEA 请重新 configure）。不要在命令行写值、启用跟踪或上传 `.real-local/`（目录 700，文件 600；数据库密码需与卷一同保留）。OAuth 配置不交给 Gradle 或 Compose。无配置时页面提示不可用，不启动邮件或模型模拟。仅绑定 127.0.0.1，Postgres 19766、Redis 19767；18765 与 demo 互斥，冲突时不会自动停服。切换栈后客户端须退出旧账号再登录，旧令牌不可通用。Chrome ID `gncenmibgbfjkolajppdkpehhomdlcna`；IDEA 使用动态回环端口。

### W01 同源管理端联调

独立前端与隔离验收（仓库根，Node 22.20+、JDK 21、Docker、动态回环端口；首次下载依赖去掉 `--offline`）：

```bash
(cd syntax-portal && npm ci && npm test && npm run build && npx playwright install chromium)
env -i PATH="$PATH" HOME="$HOME" JAVA_HOME="${JAVA_HOME:-}" ./gradlew --offline -p syntax-api -PisolatedTests test bootJar portalBrowser
```

`portal.yml` 单独安装、测试、类型检查并构建，再运行浏览器验收。`PortalBrowser` 使用随机回环端口（拒绝 18765，模拟 GitHub 仅重定向到测试实例），在新目录用独立 PostgreSQL、Redis 和回环 GitHub 测试上游启动 Spring；只有绑定成功才执行 `syntax-portal/browser.mjs`，不要单独启动该脚本。Chromium 核对匿名 401、登录前清除 Cookie 后回到登录页且不重放、手动重新登录、普通账号 403、白名单 GitHub 登录直接 200 READY、断网恢复及退出 401。W04 又检查紧急全停与解除、网页拒绝错误结果、英文试解析、账本余额和仅本人启用，只请求回环模拟模型。W05 再进入最近调用展开网页试解析，检查服务端校验状态、估算和正文脱敏，再经测试设备调用 Chrome 网关，核对缺用量时未扣分与全站上界；LocalLoginTest 另验 Chrome 账本、同时间分页、补账和跨权限拒绝。后端测试前必须先构建门户；可信本机运行也需 PATH 中的 Node 22.20+ 和同提交的 `syntax-portal/dist/worker.mjs`（不对浏览器提供，不进 bootJar）。端口占用请中止，不操作现有服务。

W02：上述浏览器流程还从概览进入 `/manage/models`，新增、替换测试密钥、刷新并检查待验证状态。完整后端用 `-PisolatedTests test bootJar`；`python3 -I deploy/real-local-test.py` 仅在沙箱验证生成与保护，不启动真实 infra。

本机 Docker Desktop（Mac）`infra` / `up` 仅在无 syntaxreallocal 卷、私有目录为空或仅有 github.properties、无外置主密钥时独占生成 `.real-local/model-master`（600，目录 700），单一 local 自动读取 `local-console.directory` 下该文件，不写入 idea.properties。请与数据库分开安全备份。旧安装缺失时不补发；由部署者恢复原件或注入 `MODELS_MASTER_KEY`（独立随机 32 字节的 64 位十六进制编码，外置优先，非 local 只能外置）。仅确认从未保存过草稿时才能初始化新值。不得使用账本密钥、命令行或请求体采集。主密钥更换未提供迁移，错配请恢复，不清库。模型 API Key 仅在网页录入。

**人工启动（仅新环境，与隔离验收二选一）**：GitHub 回调为 `http://127.0.0.1:18765/login/github/callback`。

在可信 Mac 从根执行 `bash deploy/real-local.sh configure`、`bash deploy/real-local.sh infra`，`./gradlew --offline -p syntax-api bootJar`。由部署者在 Java 进程环境注入 `LOCAL_CONSOLE_GITHUB_ID`（指定 GitHub 数字 ID），从根运行 `java -jar syntax-api/build/libs/syntax-api.jar --spring.profiles.active=local --spring.config.location=classpath:/` 或用共享 Syntax Server 启动项（工作目录 `syntax-api`，同样注入 ID）；也可在上述环境用 `bash deploy/real-local.sh up`。数据库启动失败先核对 19766、infra 生成配置路径、卷和密码是否配套；不要清卷。Redis 19767 不通时概览报告缺项。

另开终端 `cd syntax-portal && npm ci && npm run build`，源码变更后重新构建网页和服务端 worker。Vite base `/manage/`；浏览 `http://127.0.0.1:18765/manage`，用白名单 GitHub 账号登录即进入 `READY`。`PortalFiles` 每次只读可信 `syntax-portal/dist/index.html` 和 assets 下带八字符 hash 的 js/css/woff2/png/webp/svg，禁止链接、源码映射和子目录；不要向 dist 放私有内容或开放写权限。不启动 Vite 代理。无构建时入口 404，可直接联调 [JSON](protocol.md)。`LocalLoginTest` 覆盖权限矩阵、真实插件票据拒绝、空库、读故障与路径边界；全量门禁见上方 M0 隔离联调。输入、按键、点击等真实操作重置空闲计时，后台轮询或切换标签页不续期。空闲满 30 分钟、登录满 8 小时或主动退出后须重新登录。

### W03 本机升级与首次预算（可信 Mac，禁止反代）

1. 旧版先暂停、停应用，分别备份数据库及私有配置。不得并行运行或将旧程序接入新库。新安装由 `infra` 在生成主密钥时同时生成独立的 `.real-local/ledger-digest`（32 随机字节，600）和 `keys-issued` 标记。旧的 `quota.digest-key`（Base64）优先，保留原注入与备份，不切换、不重发；`up` 透传 QUOTA_DIGEST_KEY、MODELS_MASTER_KEY、LOCAL_CONSOLE_GITHUB_ID。缺密钥不妨碍登录和暂停。
2. **仅限原 local PG 卷、从未配置或使用模型、策略、账本，未发主密钥或正式摘要密钥**：允许曾生成但从未使用且已删除的临时 digest；绝不能为过检查而删除文件。核查历史运行配置、IDEA、外部秘密管理器与备份。无法排除正式发放、丢失、轮换或恢复过旧快照时必须停止并恢复原件。用原 infra 和新版 local 启动一次完成 Flyway V18（不与旧版混跑）。首选关闭其他数据库连接，在 127.0.0.1:18765 由白名单管理员用 GitHub 登录后进入模型页，填模型、API Key 和价格，点「保存并启用」或「仅保存」，核对账户及备份，勾选后点「确认保存模型」。服务只认可原 Docker Desktop 固定卷、端口和与 JDBC 一致的 PG 集群编号；排除本应用连接池后有其他客户端则拒绝。新版无需重启，成功后分开备份密钥与数据库；若仅有「确认初始化」，先在 IDEA 重启新版 Java 再刷新。结果不明请停止核查，不重试。另有离线方式（不可重复执行）：关闭 Java 及其他数据库连接，保持原 PG 运行。仓库根交互执行 `bash deploy/real-local.sh bootstrap-unused`，核对后输入 `UNUSED-INSTALLATION`。不启动或清理任何容器。仅限原本机 Docker Desktop、固定卷、空闲端口；非标准配置、现存密钥或标记拒绝。SQL 锁表检查迁移、空草稿、验证及账本，先消耗数据库一次性许可，再独占写文件。中断后禁止清除标记重试。空库无法证明历史上未发过外置密钥，人工确认必不可少。
3. 离线发放后启动新版；网页首存成功则不重启。从 `/account` 核对管理员数字 ID。`/manage/models` 已有配置直接点「启用」，新建用「保存并启用」。在同页核对接收方、验证费用上界、每日预算和范围，确认后才发模型请求，验证成功自动设为默认并启用。独立的 `/manage/quota` 与 `/manage/test` 是可选高级入口。调整对新请求立即生效；暂停不撤回已派发请求。只在可信机器与浏览器使用，操作后退出。

`bash -n deploy/real-local.sh && python3 -I deploy/real-local-test.py` 在沙箱检查本机启动脚本、配置权限和密钥保护。`./gradlew --offline -p syntax-api test --tests '*LocalLoginTest'` 用随机端口启动正式 Spring、独立 PostgreSQL 和仅测试的回环 GitHub，验证上游 S256、取消/失败/过期、网页跳转及两种客户端的授权确认、换票与 `/api/v1/me`，不访问真实 GitHub。

## 官方入口：仅本地演练，不是生产安装脚本

仅在确认不承载生产业务的开发 Mac 上显式授权演练。两脚本还要求非 root、desktop-linux 上下文、本人持有的 `~/.docker/run/docker.sock`、Docker Desktop Linux 引擎（docker-desktop，Swarm inactive）；普通本地 socket 不足以证明隔离。仓库根使用 JDK 21、Node 22、OpenSSL、本地 Docker Compose（支持 `up --wait`）：

```bash
./gradlew -p syntax-api clean test bootJar --rerun-tasks
docker compose -f deploy/compose.yaml config --quiet
SYNTAX_DRILL_TARGET=development-desktop bash deploy/check.sh
SYNTAX_DRILL_TARGET=development-desktop bash deploy/restore-check.sh
```

不传参数、项目名、Docker 目标、秘密或外部配置。每次创建随机项目和只读假凭据，退出仅回收本次栈。代理日志只记状态，应用关闭日志。入口测试含模拟旧站、独立假直连、撤下官方 vhost 后的探测。恢复测试以一次性 AES-GCM 密钥分别封装 pg_dump 与较新的删除记录，模拟淘汰 30 天前归档；密钥、归档不保留，不是定时备份服务。

上线另行审批：只读核查实际反代、系统、内存、磁盘，资源不足换独立主机。确认独立域名/TLS、可信代理边界、管理员专网与 MFA、最小权限数据库角色、分环境只读挂载与轮换邮件/登录/模型密钥、出站白名单、异常与 APM 脱敏；部署每日加密备份、独立持续删除日志及分离密钥托管，滚动 30 天，先备份并验证恢复和仅撤官方路由。核实地区、跨境、第三方留存和授权与商店披露。双端同栈人工授权、管理员审计及获批后的小额 DeepSeek 上界与账单实测均未验；模型、供应商硬上限、每日积分和预算、邮件额度、并发、停服阈值未确定或无法对账一律关停。小流量及正式发布分别批准。

`AdminTest` 用 PostgreSQL 17、Redis 8 容器、MockMvc 证书属性和真实密码校验，靠 pg_blocking_pids 确认暂停与认领争锁。`integration/SharedQuotaTest` 走两套授权码、PKCE、读余额与单设备撤权，不替代客户端 GUI 冒烟。上线前必须隔离管理入口、直连启用客户端 TLS 证书验证，禁止公网反代转发管理路径；配置告警订阅，验证实际证书和备份链。

每 10 分钟清扫：登录来源按 UTC 日淘汰（最多一个日桶），安全事件 30 天；已终结且无待核对尝试的幂等记录满 48 小时级联清理，流水转存时去掉账号、请求、设备及尝试标识，按原时间与管理审计各留 90 天。未决账差不能按已决删除，须运营跟踪。注销事务移除身份、设备、刷新历史与账号，仅留 UUID 和删除时间 30 天。删除标志 `deletion_marker` 须独立加密同步，备份滚动不超过 30 天；离线恢复旧库后先合入最新标志（同 UUID 取最早删除时间），再启动重放，核对无标志关联账号才开放入口。无完整标志日志时不得开放旧库。

`OfficialSessionTest` 用回环 SSE 分片回显轮换前后令牌，检查逐次回调；用挂起探针验证绑定尚未完成时 EDT 已返回，解锁后才在 EDT 启动预览。

`OfficialSessionTest` 使用临时 SQLite、回环 HTTP 假网关和 `official-ai-v1.json` IDEA 向量，覆盖任务、换代与缓存。Gradle 2025.1 基线门禁不等于 2025.1 或 2026 GUI 沙箱验收。

IDEA `OfficialAuthTest` 使用真实 IPv4 回环套接字、注入的浏览器和假授权传输，不访问官网或真实 PasswordSafe。首学状态测试覆盖四态额度、断网、失效与只读恢复；`OfficialSessionTest` 拦截未配置手势和已切换目标；`ProfileRepositoryTest` 检查隐藏表单与后台连接探测。`bash deploy/local-clients.sh` 只打包 HEAD，须在提交后验证本机源及授权回调。`SecretIsolationTest` 同时拒绝页面夹带 OAuth 字段。`OFFICIAL_ORIGIN` 保持 null，授权单测不代表真实浏览器、系统密码库或供应商联调已验收。

`official.spec.ts` 单独构建匹配临时扩展 ID 的假源，在真实 Chromium SW 内替换身份回调和 fetch 目的地，访问回环 `fake-official-server.ts`，按路径、令牌和流模式断言，并开两个设置页验证退出、清缓存选择复位及换号同步。`SYNTAX_OFFLINE_E2E=1` 仅供离线测试跳过 Vite 插件远程 manifest schema 下载，发布构建不得设置。

详解预载 E2E 先等 `detailTotal > 0`，避免把初始 0/0 当完成，再验证全部就绪、零失败和假模型请求记录。

## 1. 门禁

提交前**全部**要过(与 `AGENTS.md` 一致)。Chrome 侧命令都在 `chrome-plugin/` 里跑:

```bash
cd chrome-plugin && npm test && npx playwright test && npm run lint && npm run format:check && npm run build
```

- **lint 基线:恰好 1 个错误、0 个警告。** 那一个是 `chrome-plugin/src/options/options.test.ts` 的 `no-unnecessary-type-assertion`。不要修它,也不要新增任何错误。`npm run lint:baseline` 与 CI 用同一套判定——**直接看 `eslint .` 末尾那行会误读**,它报的是"可自动修复"的计数,不是总数。
- 提交信息用中文主题。
- **验证退出码别用管道**(`cmd | tail` 会吞掉真实退出码)。

IntelliJ 的 JCEF 真机执行提交的 `intellij-plugin/src/main/resources/web/bundle.js`，不是 `web/*.ts` 源文件。改 Web 源码后必须在 `intellij-plugin/` 运行 `npm run bundle-web` 再测试/构建；`bootstrap-lifecycle.test.ts` 会检查 bundle 是否包含当前核心桥协议标记与按段解析入口（`PARSE_BLOCK`、`__englishSyntaxParseHoveredBlock`），防止 Kotlin 已发送新字段而旧 bundle 的严格白名单把全部结果丢掉，也防止「Kotlin 侧全绿、真机按快捷键毫无反应」。

门禁之外还有一条**提醒**(不阻断):`chrome-plugin/` 里的 `npm run docs:drift`(脚本按仓库根的 git 状态反查,从子目录跑即可) 按本次改动的文件反查该核对哪几份架构文档。它不在上面那条命令链里,因为"改了代码就必须改文档"并非总成立(改 typo、纯重构都不必),硬阻断只会教人学会绕过。详见 [`README.md` 的「维护这套文档」](./README.md#维护这套文档)。

## 2. 构建

以下配置与产物路径都在 `chrome-plugin/` 下。

`npm run build`(在 `chrome-plugin/`) = `tsc --noEmit` + **两次 Vite 构建**:

| 配置                                          | 产出                               | 为什么分开                                                                   |
| --------------------------------------------- | ---------------------------------- | ---------------------------------------------------------------------------- |
| `vite.config.ts`(`vite-plugin-web-extension`) | manifest、SW、popup、options、图标 | 插件按 manifest 收集入口,产 ESM                                              |
| `vite.content.config.ts`                      | `dist/content-script.js`           | content script 必须是**单文件 IIFE**(`emptyOutDir: false`,追加进同一个 dist) |

其它约定:

- `modulePreload: false`——扩展页面加载的是本地 `chrome-extension://` 资源,预加载没有收益,反而触发 Chrome 的 "cross-world extension resource mismatch / preload not used" 控制台警告。
- `target: chrome120`,与 manifest 的 `minimum_chrome_version` 一致。
- `public/assets/icon-*.png` 会被 Vite 复制成 `dist/assets/`,manifest 里的图标路径与之对应(`manifest.test.ts` 断言这些文件存在)。
- **manifest 插件在构建时会发 TLS 请求**,偶发 `ETIMEDOUT`;构建一挂,整轮 E2E 就跑不起来。重试即可。

## 3. 测试分层

| 层   | 工具                                                    | 范围                                                                     | 命令                                                  |
| ---- | ------------------------------------------------------- | ------------------------------------------------------------------------ | ----------------------------------------------------- |
| 单测 | Vitest(happy-dom / fake-indexeddb,`restoreMocks: true`) | `chrome-plugin/src/**/*.test.ts` + `chrome-plugin/scripts/**/*.test.mjs` | `chrome-plugin/` 里 `npm test` / `npm run test:watch` |
| E2E  | Playwright + 真实 Chromium + 真实构建产物               | `chrome-plugin/tests/e2e/*.spec.ts`                                      | `chrome-plugin/` 里 `npm run test:e2e`                |

E2E 配置:`fullyParallel: false`、`workers: 1`(共享持久化 profile 的权限与存储状态)、单例 30s / 断言 10s 超时、CI 上重试 1 次。**不碰外网**——只有本地假模型与固定页服务器。

### 页面级覆盖 E2E(`chrome-plugin/tests/e2e/page-coverage.spec.ts`)

`extension.spec`/`layout.spec` 之外的第二条整页链路:两份 coverage fixture(`arxiv-paper-coverage.html` / `spring-ai-coverage.html` + 冻结 inventory `tests/fixtures/page-inventory/*.json`)钉住「页面语义合同」——inventory 里每个单元都有明确结局(automatic 或带 reason 的排除),automatic 单元经生产 `segmentBlock` 得出期望句集合:

1. 逐 automatic DOM id `scrollIntoView`(原生 API;`scrollIntoViewIfNeeded` 会被 `display:none` 的已替换原文卡住空转)让每块真实走视口发现;
2. `expect.poll` 同时盯假服务器请求多重集与 `GET_SESSION_STATUS`(探针,不用墙钟),定格后断言 `discovered/ready === expected`、`failed/skipped/queued/inFlight === 0`;
3. 请求集合多重集全等且唯一,每条请求 ≤ `MAX_SENTENCES_PER_REQUEST`,kind 只允许 `core`/`core-repair`;
4. 每块恰好一张卡(嵌套 `li>p`/`td>p`/`figcaption>p` 只进子),每张卡至少一条含 `\p{Script=Han}` 的译文(出现非 Han 译文 = 走了 `isEchoTranslation` 兜底,页面语义覆盖即破);
5. 逐请求断言 prompt/句文本不含 display equation、TeX annotation、作者邮箱、`\Acp` 占位符、无题名 reference、隐藏段落、导航与交互控件(按内容而非 reason 枚举,贴近「内容不泄入模型」义务本身);
6. STOP 无损还原(标题/表格/图注/链接 `outerHTML` 逐字节还原)+ 换 tab 换 documentId 重开缓存零请求;
7. 另有一例三轮非法脚本钉「失败可见、不写缓存、重新解析强制重发」。

### 段落诊断 E2E(`chrome-plugin/tests/e2e/diagnose.spec.ts`)

Playwright 点不开 Chrome 原生右键菜单,所以复刻 SW 右键菜单分支的两个动作:`chrome.scripting.executeScript` 注入 content script(manifest 没有声明式 `content_scripts`,各手势都先注入)+ `chrome.tabs.sendMessage` 下发 `DIAGNOSE_BLOCK`。落点靠对目标段落发一次真实右键(`click({ button: "right" })` 不打开原生菜单,但会派发 contextmenu DOM 事件 + 在点击处放下折叠光标)——D1 的选区锚点优先、contextmenu 捕获监听次之,两条路都解析到被右键的段落,断言落点不是 body 兜底。两例:有 profile 时 `recordedOfKind("diagnosis")` 探针 ≥1、面板含本地证据与 `english-dominant` 门、复制出的 markdown 含 `## 概述` / `## 模型解释` 与模型应答本体;无 profile 时面板嵌 `CONFIG_MISSING`、`recorded()` 恒 0、报告只含本地段。剪贴板断言需要 `harness.context.grantPermissions(["clipboard-read", "clipboard-write"])`——`test.use` 的 permissions 只作用于 Playwright 默认 context,E2E 的页面在 harness 的持久化 context 里;无头环境下 `writeText` 的 user-activation 判定不稳定,clipboard-write 走权限路径才不会误触面板的 textarea 降级。

### 朗读 E2E(`chrome-plugin/tests/e2e/speak.spec.ts`)

断言口径是**挂载与按下态切换,不 mock 语音、不断言音频与墙钟**:点击后立即断言 `aria-pressed`,第二击的「停止」依赖 `stop()` 的同步 onEnd 回调,与音频进度无关(真 Chrome 下 speak 真被调用,无音频输出的环境只是不发声)。两例:句头喇叭 toggle(false → true → false);点成分开面板后 `.annotation-item` 内喇叭存在、标注内部无嵌套 button(兄弟契约)、句头朗读中被条目喇叭接管复位。

### E2E harness(`chrome-plugin/tests/e2e/fixtures.ts`)

worker 级 fixture 做一次构建,然后:

1. 复制 `dist/` 到临时目录,**把 `optional_host_permissions` 里的两个 localhost 提升为必需 `host_permissions`**——MV3 的可选 host 权限提示是原生 Chrome 弹窗,无头自动化里关不掉。其余(包括 `TRUSTED_CONTEXTS` 存储限制)原样不动,所以测的仍是真实代码路径。**发布用的 dist manifest 保持 optional**,`extension.spec.ts` 有一例专门断言这点。
2. 起固定页服务器(`tests/fixtures/pages/`,带路径穿越防护)与 `FakeOpenAiServer`。
3. `launchPersistentContext` 加载扩展,等 service worker 就绪。

harness 提供三个口子:`seedProfiles()`(直接写 `chrome.storage.local`)、`tabIdFor(url)`、`dispatchFromUi(message)`(伪装成 popup 向 SW 派发受信任消息)。

> `seedProfiles` 是**逐字段映射**的——给 `ModelProfile` 加了新字段却忘了在这里映射,会被静默丢弃,表现为"配了却不生效",很难查。

### 假 OpenAI 服务器(`chrome-plugin/tests/support/fake-openai-server.ts`)

四条契约,破了就是一连串莫名其妙的 E2E 失败:

1. **按 prompt 首行前缀识别请求类型**(`detectKind`)。前缀表见 [`model-pipeline.md` §2](./model-pipeline.md#2-提示词promptsts)。改 prompt 首行措辞 = 破坏 E2E。
2. **任何"模型内容"都必须经 `writeContent` 出去**——core / detail / sentence-details / compound / probe / diagnosis / chat 一个都不能漏(chat 的追问回答是自由文本,同样没有裸 `response.end` 的豁免)。**这条踩过两次**(第一次漏了 scripted 分支,第二次漏了详解路径):直接 `response.end(completion(...))` 会让流式请求收到 JSON 体,客户端判定不支持流式后回落重发,依赖 fetch 计数的用例随之错乱。
3. **`script()` 的队列耗尽即回落默认合法响应**,所以脚本要覆盖生产里的每一轮:core 最终失败路径必须为首轮 + 两轮 repair 排满三份非法响应。少排任何一轮 = 后续 repair 拿到默认合法响应、页面渲染成功,用例从"验证失败可见"悄悄变成"验证成功渲染"。E2E 要同时用请求记录断言 `core = 1`、`core-repair = 2`(详见 [`invariants.md` I-13.1](./invariants.md))。
4. **默认合法响应必须过得了本地语法硬门。** `autoComponents` 的尾段刻意标 `OBJECT` 而**不是** `PREDICATE`:两条硬门只作用于 `PREDICATE`(首词不得是限定词/主格代词、内部不得含限定词),而按位置切分对任意 fixture 散文都保证不了这两条(`Although the passage…` / `However, you may need…` 都会撞上)。同理,「单成分包住整句」现在也非法,所以 Kotlin 侧 `AnalysisServiceTest.validCoreRaw` 与 `MarkdownSyntaxIntegrationTest.validCore` 都必须给真的同层划分。E2E 断言是结构性的(成分个数、三行结构),从不读 role 文案,所以换 role 是安全的。**core 的修复轮(`kind: "core-repair"`)作答用 `repairComponents` 而不是 `autoComponents`**:首词为介词的句子(`With …` 一类)若仍按「首词 SUBJECT + 其余 OBJECT」拆,会被本地 validator 的介词硬门连拒两轮,表现成假模型服务器特有的最终失败(真模型按修复指令一轮就修好);修复轮因此把首个介词短语并入 ADVERBIAL。默认 core/repair 响应还必须统一经 `splitPostmodifyingOfPhrases` 把名词性 component 内每个非首位 `of` 依次切成独立 `ATTRIBUTE`；只切第一个会让 `the goal of ... measurement of H0` 的第二个 `of` 继续藏在 ATTRIBUTE 里并耗尽两轮 repair。故意非法的 scripted 分支不走这层归一化。译文同样必须含 Han(译文质量硬门对修复结果照样生效)。

服务器还记录每次请求(kind / model / 是否带 Authorization / 是否用了 response_format / 是否流式 / 句子文本 / 完整 prompt),并可脚本化注入错误、分片、非法输出。chat 的确定性回文 `CHAT_REPLY_TEXT`(两段中文,第二段带一处 `**粗体**`)刻意带 markdown:assistant 气泡渲染后 E2E 断言两个 `<p>` 的渲染文本与 `<strong>`——真实浏览器/shadow DOM 的渲染路径由此覆盖;history 断言仍用**原文**的 JSON 转义形(面板存原始文本)。详解 fixture 也必须遵守生产校验:每个 structure 位于 focus 内且有序不重叠;测试并列分句内部时不能把 focus 外的并列连词塞进详解。追问对话 E2E(`extension.spec.ts` 的 chat 用例)用记录的 promptText 做**值形断言**(2026-11-28):单段页面上 `Surrounding context` 骨架四行俱全、current 行携带本段真实文本、邻段占位 `none`——只查骨架头在而值错(段落上下文被丢/取错段)照样红,封顶与文档序 ±1 的行为留给单测钉。

### 断言纪律

- **用探针,不用墙钟。** 判"是否真调了模型"用 fetch 计数 / 请求记录;判"预载成功"断言 `detailReady === detailTotal && detailFailed === 0`,不能只断言"结束了"。
- 教学语料(`chrome-plugin/tests/fixtures/teaching-sentences.json`)的测试**只校验结构不变量**(分句、无损分词、声明的词元数),**永不断言某个唯一的模型答案**——不同模型对成分的切分本就可以不同。
- 双端分句/分词契约由 `shared-fixtures/segmenter-vectors.json` 固定；可收句缩写 `etc.` 同时覆盖句中小写续接、句末大写新句与单 Token 非标点语义；`inc-nbsp-tail` 固定两句、`inc-u001c-tail` 固定一句，防 JVM `trimEnd()` 扩大尾部空白集合。任何 Tokenization 改动都要同步刷新 core/detail 版本、共享 contracts/parity，以及 `core-evaluation-traces.json` 的 tokenizer snapshot 版本/哈希；仅 prompt 文本变化时也必须重建 trace 中全部 first-pass/repair messages，并按 `sha256(JSON.stringify(...))` 重算 `run.hashes.messages` 与 `run.hashes.prompt`。
- 准确性回归另用 `shared-fixtures/core-gold-annotations.json` 的显式黄金标注约定。CI 中 TS/Kotlin 双端的黄金集测试都用各自生产 tokenizer 重建 Token，逐句跑一遍各自的 `validateCoreBatch`（fixture 中无论是否已有 translation，Kotlin replay 都只取 span/role 并注入非空占位译文）；新增的本地语法硬门若把正确答案判非法，这些测试会红——那比漏判更糟，会把合法分析送进无意义的修复轮。黄金集含 fragment-relative 正例（`FRAGMENT_HEAD` + 完整 `ATTRIBUTIVE_CLAUSE`）、完整句定语从句反例、arXiv 冒号标题四段口径、冒号完整分句反例与页面语料代表句型（finite/non-finite when、VP coordination、宾语控制、零关系词），TS 侧另有按句 ID 的精确 token span/role 断言（零关系词句钉住 `to produce text` 整体一个 COMPLEMENT、专有名词 OBJECT 的译文必须带中文类型名「Maven 构建工具」），Kotlin 全量 replay。`scripts/core-evaluation.test.mjs` / `core-evaluation-runner.test.mjs` 只验证纯评分器和 runner 公共件；**都不联网、不调用真实模型**。
- 双端 validator 的英文修复文案由 `shared-fixtures/validator-messages.json` 互验。fixture schema v1 保存 `{schemaVersion, coveredMessageSubstrings, cases[]}`；每个 case 只存句子 id/text、原始 JSON 值、显式 `accepted` 与完整有序 errors，两端测试用各自生产 `tokenize()` 重建 Token 后只读消费。覆盖子串与实际 errors 并集做双向闭合断言，避免新增/删除用例时漏声明。fragment-relative 放行后 fixture 含 accepted 正例（`FRAGMENT_HEAD` + 完整 `ATTRIBUTIVE_CLAUSE`）与「只标引导词仍被从句最小长度门拒绝」的 case，混用错误文案显式列出仍禁止的角色。纯标点成分已用 accepted/rejected 两类 case 双端对齐；当前刻意排除前谓语为单词助动词的相邻 `PREDICATE`、负数/`0.0` Token 区间输入。
- 译文质量门的共享 case 由 `shared-fixtures/translation-quality.json` 双端 replay：拒绝原样回显、大小写/空白差异回显、全宽字符回显、无 Han 非回显、纯专名（JSON / Spring AI / GWTC-5.0 / H0）；接受「丢名 + 中文类型」释义（JSON 数据格式、Spring AI 框架、GWTC-5.0 引力波事件目录、哈勃常数 H0）与含 translation+grammar 同轮完整错误序列的 case。双端各自用生产 `tokenize()` 重建 Token 后断言 `accepted` 与完整有序 errors。fixture 另有 `hanScriptBoundary` 组（15 case：假名/谚文/CJK 标点/纯 ASCII 期望 false，扩展 A 区 `㐀`、CJK 兼容区 `丽`、`〇` 期望 true），双端各自把生产 Han 判定（TS `\p{Script=Han}` / JVM `\p{IsHan}`）对着它全量 replay，钉住跨区块脚本等价。

### 黄金集与评分器

`scripts/core-evaluation.mjs` 是无网络、无 provider 依赖的纯评分器，接受黄金句与预测句，输出：

- 整句 exact 数量与比例；
- span exact precision / recall / F1；
- labeled span precision / recall / F1；
- exact span 上的 role accuracy；
- 每句的 missing span、extra span、role error，以及缺句/多句/重复句状态。

准确性修改必须以这套指标比较 baseline/candidate，不能只凭某一句手测。跨 tokenizer 的可比评分先用每次运行保存的 token→原文字符映射，把 Token span 归一成字符半开区间；Token ID 不同但字符边界与 role 相同仍视为相等。失败句始终留在冻结全集分母中。

**为什么必须归一化(踩过的坑)**:v12/v13 prompt 的标点措辞逐字相同(`"Punctuation tokens at the end of a component may be included…"` 自 v12 起未动),但 v13 的其余教学变化让模型开始把句尾终止标点并进最后一个成分——旧口径下 9 句「差 1 字符」的 lost-exact 把 3 句真实语义退化淹没,首轮评测因此先误判「大跌」、更正时又把因果写成「v13 新许可」。归一化后 core40 exact mean 从 0.675 修正回 0.84167、visible 从 0.43333 修正回 0.46667,真退化(`ho-clause-1/2` 系表合并、`spring-vp-coordination` OBJECT 吞 ATTRIBUTE、`arxiv-figure-caption` 双重合并)与教学空隙(`nonfinite-when-phrase`)才浮出来,记为 v14 回归靶。归一化只对称移除记账差,真实合并不受豁免;页面 corpus(20 句)与 40 句 corpus 的总分不可直接比较。

**预测尾标点归一化（评分口径，与生产 validator 语义一致）**：`scoreCorePredictions` 在评分前对**预测**成分做两步归一化，口径与 `validateCoreBatch` 内的 `semanticComponents` 过滤完全一致——①成分覆盖的 token 从 startToken 到 endToken **全部为纯标点**时整条丢弃（生产同样不允许凭空给逗号/句号标 PUNCTUATION 一类角色）；②否则把「句尾纯标点尾巴上的 token」从成分尾部裁掉，`endToken`（及 `endChar`，若有）同步改写到新尾 token。理由：标点 token 本就允许不覆盖，模型把句尾终止标点并进最后一个成分只是覆盖记账差，不是语义差，不归一化会让按新 prompt 措辞（"may include punctuation"）行事的模型被 exact 与 span 记账双重惩罚。**gold 不做裁剪**——黄金集总体约定标点不覆盖，唯一人工核过的例外（`fragment-portable-api` 的 `ATTRIBUTE` 止于句号）必须保持可区分；且「与 gold 完全相等（含该例外尾标点）」的预测保留原样、仍判 exact，归一化不反向惩罚 gold 例外。裁剪只发生在评分路径；artifact 校验、哈希与 trace 结构都不经此函数（内嵌 `report` 因评分口径变化需同步重算）。

### 首轮评分与生产链路验收边界

准确性验收分两轨，不能混成一个分数：

1. **首轮轨**直接用 `buildCorePrompt` 请求并评分，用来隔离模型首次回答的成分质量。
2. **生产链路轨**必须从冷缓存以 `bypassCache: true` 调用真实 `CachedAnalysisService.analyzeCore`，覆盖生产 validator、最多两轮逐轮收窄 repair 与最终失败。adapter 只包装并记录同一次调用的 messages/raw/顺序，不复制 validator 或 repair loop；首轮 raw 与最终结果必须来自同一次 service 调用。Kotlin 侧用相同合成轨迹经真实 `AnalysisService` 独立回放，不能用 TS 终评代替 Kotlin 验证。

`shared-fixtures/core-evaluation-traces.json` 是 versioned、synthetic、脱敏的离线契约，固定验证首轮合法、错→对、语法 exact 但非语法字段错后修坏、三轮失败、两句逐轮收窄，以及双端最终 span/role、成功/失败集合和 repair subset 一致。该 fixture 同时冻结 40 句人工复核 corpus：两个 split × 五个 category × 每格四句，每句都有非空字符半开区间、role、来源与标注理由；Task 21 的两处裁定只在这里体现，不提前修改正式黄金集。synthetic fixture 与真实 artifact 共用 `core-evaluation-trace/v1` 校验器和 `traces[]` 形状，不再另设不兼容的 replay schema；fixture 内嵌的 adapter messages 必须由当前生产 `buildCorePrompt` / `buildRepairPrompt` 重建（`analysis-service.test.ts` 的全 trace 首轮 prompt 逐字比对钉住），改 prompt 后必须按生产模板重算 messages 与 prompt/messages 哈希，否则回放与哈希校验同时变红。每个 production batch 是一个 trace，保存 `callId`、完整输入 ID、实际 adapter messages、首轮 raw/validator errors、最多两轮局部编号 repair 及最终 outcome；错误逐条带 `grammar` / `non-grammar` 分类。真实模型 artifact 只存 gitignored `.superpowers/acceptance/`，保存完整 corpus/tokenizer 快照、commit、模型参数、批大小/顺序，以及实际 messages/prompt/corpus/tokenizer 的 SHA-256，不含密钥。正确首轮分母为 0 时拒绝率展示 `N/A`。

手动 runner 默认仍是首轮模式；`--mode pipeline` 才走生产链路，要求显式给独立 `--candidate` 文件。`--corpus <path>`(空格分隔,`--key=value` 不被解析)已落地:经 `loadEvaluationCorpus` 加载 corpus-only JSON 或完整 artifact 中的 corpus;在 worktree 上评测时用 `CORE_EVAL_ROOT` 指向被评测的 chrome-plugin,否则 baseline 会悄悄用主仓实现。默认 corpus 是上述固定 40 句，也可用 `--corpus <path>` 载入通过 `loadEvaluationCorpus` 校验的 corpus-only JSON 或完整 artifact 中的 corpus；页面目标题型另冻结在 `shared-fixtures/visible-page-core-evaluation-corpus.json`，不能与 40 句 corpus 的总分直接比较。通用 corpus validator 对可选 `sourceEvidence` 严格校验日期格式、与句文本全等的 `exactExcerpt` 及其 SHA-256 `contentHash`；页面 corpus 的浮动 Spring 来源全部携带这份小型内嵌不可变证据，避免只靠会漂移的默认文档 URL。artifact 保存完整 corpus snapshot、生产 tokenizer snapshot、trace/report，以及 `comparisonConfig` 和每次 provider 兼容降级记录，不保存 key 或请求 header。`--baseline` 永远只读，禁止和 candidate 同路径；载入保存 artifact 时先过同一个 v1 validator。`--compare-manifest <path>` 在读取任何 provider 配置或密钥前离线加载恰好三对 `{baseline,candidate}` artifact，逐对校验完整 corpus、sentenceOrder 和 endpoint/model/mode/batch/temperature/reasoning/response-format/timeout 配置一致，再汇总 final exact、labeled-span F1、final failure 的 mean/min/max 和逐 pair transition IDs。首轮、pipeline 首轮/最终与 baseline/candidate 比较全部强制按各自 tokenizer snapshot 映射到字符坐标；token 缺失、ID 重复、range 反转或无法映射立即失败，绝不退回 Token ID 比较。固定分母必须与 corpus ID 一一对应且唯一，未知、重复、漏句均拒绝；报告总指标及 corpus 实际 split/category（均从当前 corpus 的去重值动态生成，不硬编码旧 40 句的两个 split）的首轮/最终全指标与转移；只有调用方显式声明的额外空组才为 N/A。上线判断以同配置、同句集三次配对运行的最终整句 exact 与 labeled-span F1 均值为主，同时检查范围、类别与逐句 repair 修坏；只有离线合成轨迹通过不能宣称真实准确性验收完成。

### 商店截图

`chrome-plugin/` 里 `STORE_SHOTS=1 npm run screenshots` 跑 `tests/e2e/screenshots.spec.ts`,产物进 `chrome-plugin/store-assets/`(已 gitignore)。

## 4. 真机验收

- 脚本放 `.superpowers/acceptance/`(已 gitignore,**永不提交**)。
- API key 只从环境变量读(如 `DEEPSEEK_API_KEY`,存在 `~/.secrets`),日志一律脱敏(`key <masked>`)。
- 运行:`source ~/.secrets && node .superpowers/acceptance/<script>.mjs`。

核心句法黄金集的手动真模型 runner 是 `.superpowers/acceptance/run-core-gold-evaluation.mjs`（runner base URL 只接受 HTTP(S)，拒绝 username/password/query/fragment；网络请求、日志与 artifact 统一使用去尾斜杠的规范化安全 URL）（gitignored，**不是 CI 门禁**）：

```bash
source ~/.secrets
CORE_EVAL_API_KEY="$DEEPSEEK_API_KEY" \
CORE_EVAL_BASE_URL="https://api.deepseek.com/v1" \
CORE_EVAL_MODEL="deepseek-chat" \
node .superpowers/acceptance/run-core-gold-evaluation.mjs \
  --mode pipeline \
  --corpus shared-fixtures/visible-page-core-evaluation-corpus.json \
  --baseline .superpowers/acceptance/visible-page-baseline-run1.json \
  --candidate .superpowers/acceptance/visible-page-candidate-run1.json

# 三对都生成后纯离线比较；manifest 内路径相对 manifest 自身解析
node .superpowers/acceptance/run-core-gold-evaluation.mjs \
  --compare-manifest .superpowers/acceptance/visible-page-comparison-manifest.json
```

还可用 `CORE_EVAL_TIMEOUT_MS`、`CORE_EVAL_BASELINE_PATH`、`CORE_EVAL_CANDIDATE_PATH`。runner 逐句使用生产 tokenizer 与 core prompt，保存预测、失败与完整评分报告，再打印 candidate-minus-baseline；默认发送 `reasoning_effort: "none"` 与 JSON `response_format`，provider 以 400/422 明确拒绝对应字段时逐项删除后重试，并把 requested/effective/fallback 与逐调用 attemptCount 记入 artifact。API key 只从环境变量读取，控制台固定显示 `key <masked>`，provider 错误会替换 key/Bearer/Authorization 并截断。

## 5. CI(`.github/workflows/ci.yml`)

`LoginTest` 使用 PostgreSQL 17、进程内假邮件和 127.0.0.1 假 GitHub，通过真实 HTTP 校验会话轮换、CSRF、state、绑定与发码成本保护。测试客户端在回环 HTTP 上手动回送并检查 Secure Cookie，不降低服务器 Cookie 安全配置；禁止接入真实邮件或身份方。

**本机专用客户端（不可发布）**：仓库根运行 `deploy/local-clients.sh`，需 Node 22、按锁文件安装好的 chrome-plugin 依赖和 Playwright Chromium、Python 3、JDK 21、已缓存的 Gradle wrapper 与离线依赖。仅在 `build/` 下的 HEAD 归档副本注入固定入口，不采纳未提交客户端改动或 `.env`，不启动栈，不安装插件。默认构建仍关闭官方入口，生产 HTTPS 门不变。脚本以无头 Chromium 加载真实产物，检查运行 ID、选项页登录、PKCE 和额度（模拟身份窗口和 HTTP）；IDEA 重放动态回调测试（模拟换票），核验 zip 内插件 ID 和入口。默认 Chrome 构建后可跑 `node deploy/local-clients-test.mjs chrome-plugin/dist default` 验证无 key 和登录按钮。

在独立 Chrome 配置加载已解压的 `build/local-clients/chrome/`，固定测试公钥对应 `gncenmibgbfjkolajppdkpehhomdlcna`，不可注册到生产；Chrome 主机权限覆盖 127.0.0.1 所有端口，官方请求代码只认 18765。`build/local-clients/idea-local.zip` 与正式版同 ID `dev.codetui.english-syntax-idea`，只能从磁盘安装到独立沙箱，勿覆盖日常版；注意授权会打开系统浏览器。分别在扩展选项、IDEA 设置「学习服务」点「登录免费使用」。

**仅限可信单用户 Mac 联调**：仓库根 `deploy/local.sh up gncenmibgbfjkolajppdkpehhomdlcna`（32 位 a–p），`deploy/local.sh status`、`deploy/local.sh stop`。仅接受本机 Docker Desktop desktop-linux，无 Docker 覆盖变量。需预缓存 Gradle 及依赖、local.yaml 所列镜像，不拉取。`localRuntime` 使用独立目录，不打进 bootJar。固定项目 syntaxofficiallocal，重建容器沿用 pg、kv、keys 专属卷；不要并行操作多个工作树，运行中勿 clean。Java、数据库、Redis 仅在内部网络，只有固定反代映射回环。切勿用真实身份或敏感文本：本机进程可读收件箱，HTTP 测试 Cookie 改名且无 Secure，Cookie 不隔离端口，收件箱反代不转发 Cookie。停止后保留账号、设备、积分和限流；会话与收件箱不持久化。

双端测试构建指向 `http://127.0.0.1:18765`，从插件发起授权（IDEA 动态回环不变），用 `reader@example.test` 发码，另开 `http://127.0.0.1:18766/` 刷新，在原授权窗口重新填写同一邮箱和验证码、允许授权。仅模拟邮件和模型，沿用真实 CSRF、PKCE、限流及结算；每日每账号 10000 分，追问子限额 2000。示例复制 **The young engineer fixed the broken printer this morning.**（黄金集 basic-svo-1），点击详解、追问主语；其他输入仅片段占位，不保证通过校验。Node 22 `node deploy/local-test.mjs <同一id>` 走两套 HTTP 授权、计费及模拟回答，截获回调不跟随，消耗两次发码。

`syntax-api` 在仓库根运行 `./gradlew -p syntax-api test`（Java 21、Gradle 9.0.0、Spring Boot 4.1.3）。本地完整门禁 `./gradlew -p syntax-api clean test bootJar`，有意升级依赖时追加 `--write-locks` 并审查锁文件。需要 Docker，BootstrapTest 通过 Testcontainers 启动 PostgreSQL 17，验证匿名拒绝、空库迁移、重启与冲突时启动失败；不注入生产秘密。

push 到 main 与所有 PR 触发,四个 job:`syntax-api`(独立 Java 服务)、`chrome`(Node 22,`chrome-plugin/` 里跑全部前端门禁)、`intellij`(JDK21 + Gradle,先在 `intellij-plugin/` 里 `npm ci && npm test` 跑 web 测试)、`contracts`(契约向量)。chrome job 主链:

```
npm ci → playwright install chromium → npm test → playwright test
→ lint 基线校验(恰好 1 error / 0 warning,偏离即失败)
→ format:check → build
失败时上传 chrome-plugin/playwright-report/(保留 7 天)
```

## 6. 发布

### 本地一条命令

```bash
cd chrome-plugin
npm run release -- 1.2.0          # 改版本 → 全套门禁 → 打包 → 提交 → 打 tag → 推送
npm run release -- 1.2.0 --dry-run
```

`chrome-plugin/scripts/release.mjs` 存在的理由很具体:这套流程手工做了五次栽了三次——两次改完版本忘了 `npm run package`(本地 `release/` 里躺着上一版的包),一次 `format:check` 报错却没看结果就 commit + push,把红 CI 推了出去。

它会校验:semver 递增(**新功能升 minor**)、工作树干净、CHANGELOG 有对应小节、商店文档版本一致。版本号同时写进 `chrome-plugin/manifest.json` / `chrome-plugin/package.json` / `chrome-plugin/package-lock.json` **与 `intellij-plugin/build.gradle.kts`**——双运行时同版本发布,IDEA 插件的产物名里就带版本号(`intellij-plugin-<version>.zip`),两端各自维护版本只会重演商店手册那个坑:tag 发出去了,附件却还是上一版。`build.gradle.kts` 因此也在 `RELEASE_FILES` 里(prettier 不认 `.kts`,发版脚本写完它不做格式化)。CHANGELOG 在仓库根,git 操作也从仓库根执行。

步骤链的**最后**一步是本地构建 IDEA 插件 zip(仅试用,不进 Release):唯一用户(开发者本人)每次发完版都要本地装一遍,不构建就会重演「本地躺上一版 zip」的同款坑。它刻意排在**推送 tag 之后**且**允许失败**——发布内容已落远端,本机 gradle 的联网挂死(前科见上)只损失本地 zip,不反咬已发布的版本;带 5 分钟超时兜挂死。Release 页用户下载的 IDEA zip 仍由 CI 现场构建(单一产物源不变)。

发版检查清单补一条:**CHANGELOG「测试」小节里的单测/E2E 数量是写死的手工数字,发版前要用当次全门禁的实际输出更新**(分支期间测试会持续新增,Unreleased 条目写作时的计数到发版时通常已过期——本次 Unreleased 就经历了 1164 → 1169 的更正)。

### CI(`.github/workflows/release.yml`)

tag `v*` 触发,`permissions: contents: write`:

```
校验 tag == manifest.version == package.version == intellij-plugin 的 gradle version(不一致直接终止)
→ npm test → npm run package
→ ./gradlew :intellij-plugin:buildPlugin(job 里另装 JDK21 + gradle 缓存;这一步 working-directory 回到仓库根)
→ scripts/release-notes.mjs 切出本版本那一节 + 补安装说明(Chrome / IDEA 各一段)
→ softprops/action-gh-release 建 draft release,附 chrome-plugin/release/*.zip
  与 intellij-plugin/build/distributions/*.zip
```

只取当前版本那一节:整个 CHANGELOG 当正文会把所有历史版本一起贴出去。

### 交接约定

准备就绪就停下通知,最后一步(确认 draft、发布、上架商店)由人来做。

## 7. 其它工程约定

| 事项         | 约定                                                                                                                                      |
| ------------ | ----------------------------------------------------------------------------------------------------------------------------------------- |
| 新功能流程   | 先 brainstorming 出方案确认 → 写 spec(`docs/superpowers/specs/`)与实现计划(`docs/superpowers/plans/`)→ 编码(TDD)                          |
| git 远端     | 走 `gh` HTTPS(本环境 SSH 被墙)                                                                                                            |
| npm registry | 两个子工程的 `.npmrc` 均固定 `registry.npmjs.org`。**公开仓库的 lockfile 不应固化任何镜像地址**;需要镜像请用 `npm install --registry=...` |
| ESLint       | `recommendedTypeChecked` 全开;`*.js`/`*.mjs` 关类型感知(不在 tsconfig include 里);两个绘图脚本单独放行浏览器全局                          |
| Prettier     | `.prettierrc.json`;`npm run format:check` 是门禁的一环                                                                                    |
| TypeScript   | `strict` + `noUncheckedIndexedAccess` + `noImplicitOverride` + `isolatedModules`,`noEmit`(Vite 负责产出)                                  |
| Node         | `>= 22.20.0`                                                                                                                              |
| 依赖         | 全部是 devDependencies——运行时零依赖                                                                                                      |

## IntelliJ 插件的构建、测试与发布

- **门禁**:仓库根 `./gradlew :intellij-plugin:test :intellij-plugin:buildPlugin :intellij-plugin:verifyPluginProjectConfiguration`;桥协议的 TS 侧测试在 `intellij-plugin/` 里跑(`npm run test:idea-web`,即该子目录的 `vitest run src/main/resources/web`,有自己的 package.json / vitest.config.ts,不再挂在 Chrome 侧的 npm 工程下)。一键全量走仓库根 `npm run test:all`(= chrome-plugin 的 `npm test` + intellij-plugin 的 `test:idea-web` + `./gradlew intellijCheck`,见根 `package.json`)。
- **测试分层**:Kotlin 单测(JUnit5)覆盖模型/调度/缓存/会话/设置页——`EnglishSyntaxConfigurable` 用构造注入 seams(连接探测/缓存操作/缓存导入导出/Profile 刷新/暂停解除),无 IntelliJ 平台即可直测;导入导出「IO 不在 EDT」由 `BackgroundDispatcher` seam 的**捕获派发形态**断言(派发前 IO 未发生、手动执行捕获块后发生),不写 Swing 线程断言。集成测试(`integration/`)用 FakeOpenAiServer + 真实 AnalysisService 走全链路,断言用探针(请求计数、发送记录)不用墙钟;core repair 用例必须覆盖第二轮只带剩余失败句以及两轮后终止。`SecretIsolationTest` 钉密钥隔离;`PageMessageWiringTest` 钉 JS→Kotlin 消息接线(Panel 桥接入口 → 会话),其 CHAT_ASK 用例同时是 **surroundings 端到端钉子**(2026-11-28):真实桥 JSON 带三键上下文,断言 fake 端口 `chat` 收到逐字段等值的模型 `ChatSurroundings`——桥门、connector 桥→模型映射、session/服务穿参任何一环断开或漂移(换位/丢键/换类型)都会红,不依赖模型返回。跨端契约由仓库根 `shared-fixtures/` 双端消费(chrome-plugin 里 `npm run test:contracts`)，`contracts.json` 钉版本常量，`core-prompt-parity.json` 钉两端 core 主 prompt 正文字节一致；repair-only 文案另由双端 `PromptsTest` 钉住。**Gradle 配置缓存会把 `:intellij-plugin:test` 标 UP-TO-DATE 而无视 `shared-fixtures/` 的变更**——动过 fixture 时用 `./gradlew :intellij-plugin:test --rerun-tasks`,否则双端一致是假绿。
- **假模型服务器**:Kotlin 侧复用 `testsupport/FakeOpenAiServer`(本地 HTTP,FIFO 响应队列);并发分块用例的响应内容做成"任意配对都合法",不依赖 HTTP 到达顺序。验证两轮 repair 终止时 FIFO 也必须排满首轮和两轮 repair 三份非法响应。
- **CI**:四个 job——syntax-api(Java 21 + Docker 集成测试)、chrome(chrome-plugin 全部前端门禁)、intellij(JDK21 + Gradle 缓存 + 插件 zip 产物,web 测试也在这个 job 里)、contracts(契约向量)。不上传 PasswordSafe/沙箱目录。
- **发版**:与 Chrome 扩展**同版本、同一个 Release**。`intellij-plugin/build.gradle.kts` 的 `version` 由 `chrome-plugin/scripts/release.mjs` 一并改写(发版提交里落成正式版本号并一直留在那儿,不回退成 SNAPSHOT;下次发版再被改成新版本号),`buildPlugin` 产出 `intellij-plugin-<version>.zip`(约 17 MB,含 sqlite-jdbc 多平台原生库),由 release CI 附进同一个 draft;`plugin.xml` 不写 `<version>`,由 gradle 注入。Plugin Verifier 对 IC 2025.1+ 校验。JCEF 不可用的运行时里「开始句法学习」Action 不可用并提示切换 JetBrains Runtime。
- **重启语义**:扩展点(applicationService / applicationConfigurable / notificationGroup)与 Action 都在 `plugin.xml` 声明。只改 class 内容、不碰 plugin.xml 的更新可热加载(IDE 不提示重启,日志见 `loaded without restart`);改动 plugin.xml(增删扩展点)则 IDE 提示重启——这是插件是否要求重启的判定依据。

## 静默错标审计器(2026-09-12 起)

`chrome-plugin/scripts/silent-mislabel-audit.mjs` 及其 vitest 单测随 `npm test` 跑;CLI 用法 `node scripts/silent-mislabel-audit.mjs --report <真机报告.json>`,输出见 rendering.md 的审计一节。验收时与失败率分开报告。

## 复杂句划分批次的 fixture 与验收(2026-09-15)

改 `COLON_STRUCTURE_RULE` 或其它 core 规则后,`shared-fixtures/core-prompt-parity.json` 必须用生产 `buildCorePrompt()` 重算;`core-evaluation-traces.json` 的每轮 messages 与 `run.hashes.messages`/`run.hashes.prompt` 同步重算,provider raw 不动。改 tokenizer 后除上述两份还要同步黄金集、translation-quality 与 audit fixture 的 Token 坐标,并同时升 core/detail 版本。

本批门禁新增:`readable-dom-text.footnote.test.ts`(脚注只在 DOM 层排除)、`segmenter.section-number.test.ts`(IV.2/Appendix B.2 不腰斩)、`segmenter.dotted-identifier.test.ts`(GWTC-5.0/II.2.1 整体化)、`translation-quality.symbol-span.test.ts`(13 个数学/技术英语正反例)、`field-label-contract.test.ts`(字段 label + 完整疑问句的口径)。真机单次失败率受模型方差影响(同版 6.2%/5.5%/4.2%),必须至少三次报告范围,不能拿一条低值作结论。

## 片段并列修正批次的 fixture 与验收(2026-10-11)

`CORE_PROMPT_VERSION` 17→18(只改片段并列口径,不动 tokenization,`DETAIL_PROMPT_VERSION` 保持 10)。本批同步的共享 fixture 与做法,后续改 core 规则照此办理:

- `core-prompt-parity.json` 用生产 `buildCorePrompt()` 重算;`core-evaluation-traces.json` 的每轮 messages(首轮 `buildCorePrompt`、repair 轮走生产 `AnalysisService` 重放,顺带校验 `subsetSentenceIds` 未漂移)与 `run.hashes.messages`/`run.hashes.prompt`/`report` 同步重算,provider raw、corpus 与 tokenizer 哈希不动——重算脚本留在 `.superpowers/acceptance/`(不提交)。
- `validator-messages.json` 补 `coordinated-fragment-heads`(接受)与 `fragment-head-swallowing-conjunction`(拒绝)两例并改 `duplicate-fragment-head` 的期望文案;`core-gold-annotations.json` 新增 `fragment-coordinated-heads` 句子、改写 convention 13 的并列口径,TS 端 `core-gold-annotations.test.ts` 与 Kotlin 端 `CoreGoldAnnotationsTest` 各增一条机器断言。
- 真机验收:`CORE_EVAL_ROOT=<worktree>/chrome-plugin node .superpowers/acceptance/run-core-gold-evaluation.mjs --corpus <单句 corpus> --mode pipeline`,对比修复前后同一句的 `final.status` 与首轮 validatorErrors。

### 云端朗读的测试(2026-11-19 起)

- 假 OpenAI 服务器(`fake-openai-server.ts`)带 `/v1/audio/speech` 端点:`tts-speech` 类请求记录 model/voice(已拼模型前缀)/input/鉴权头,恒回 45 帧静音 mp3——**不能只回 1 帧**,headless Chromium 会判 `duration=null` 直接 error,`onended` 不来、按钮复位断言必红。
- Chrome E2E(`speak.spec.ts` 的 cloud tts source 组):seed `tts-source` 后点喇叭断言合成 fetch=1、音频自然播完按钮经 onended 广播复位;禁用用例断言零合成请求。`fixtures.ts` 的 `seedTtsSource` 经 SW 可信上下文写 `tts-source.v1`。
- IDEA:`CloudSpeechSpeakerTest`(speak 即返/回落/双失败/取消/接管/5s 缓存,ClipFactory seam)、`HttpTtsFetcherTest`(本地 HTTP 服务器钉请求形态:voice 前缀、Bearer、wav、非 2xx 抛错)、`TtsSourceRepositoryTest`(持久化往返 + 密钥不进序列化状态)、`EnglishSyntaxConfigurableTtsTest`(表单回填与保存)。
