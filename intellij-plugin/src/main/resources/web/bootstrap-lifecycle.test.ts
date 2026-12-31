// @vitest-environment happy-dom

import { readFileSync } from "node:fs";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

// 导入即执行 IIFE，把 __englishSyntaxInitialize / __englishSyntaxMessage 挂到 window。
// bootstrap 的模块级状态（state/previewHadCards/lastVisibleFingerprint 等）在同一进程内
// 跨用例共享，因此每个用例都重新 initialize() 来复位（previewHadCards 只在「先有卡、再清卡」
// 的判据里用到，RESTORE_ALL 分支会把它复位，详见用例）。
import { installChatPanel, sendChatAsk, setChatPanel, type ChatPanelSeam } from "./bootstrap-entry";
import { MAX_CHAT_SURROUNDING_CURRENT_CHARS } from "./bridge";
import { CHAT_ASK_REQUEST_EVENT } from "./render";

interface Posted {
  type: string;
  [key: string]: unknown;
}

const posted: Posted[] = [];

const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

function coreResultMessage(previewId: string, generation: number, blockId: string): Record<string, unknown> {
  return {
    version: 1,
    type: "CORE_RESULT",
    previewId,
    generation,
    sentenceId: `s-${blockId}-0`,
    blockId,
    analysisJson: JSON.stringify({
      sentenceId: `s-${blockId}-0`,
      components: [
        { startToken: 0, endToken: 1, role: "SUBJECT", translation: "该服务", text: "The service" },
      ],
    }),
    tokensJson: JSON.stringify([
      { id: 0, text: "The", leadingWhitespace: "", punctuation: false },
      { id: 1, text: "service", leadingWhitespace: " ", punctuation: false },
    ]),
  };
}

function hostPost(text: string): void {
  posted.push(JSON.parse(text) as Posted);
}

beforeEach(() => {
  document.body.replaceChildren();
  posted.length = 0;
  // bootstrap 在注入阶段才建 EnglishSyntaxHost，测试里先注入，让 postToHost 可捕获。
  (window as unknown as Record<string, unknown>).EnglishSyntaxHost = { post: hostPost };
});

afterEach(() => {
  vi.restoreAllMocks();
});

describe("bootstrap-entry 停止回归", () => {
  it("committed JCEF bundle contains the current core token protocol", () => {
    const bundlePath = join(process.cwd(), "src/main/resources/web/bundle.js");
    const bundle = readFileSync(bundlePath, "utf8");

    expect(bundle).toContain("tokensJson");
    expect(bundle).toContain("english-syntax-punctuation");
    // 角色源文件改了但没重建 bundle 时，单测会绿、真实 JCEF 却仍回退为英文枚举与灰色。
    expect(bundle).toContain('FRAGMENT_HEAD: "片段主体"');
    expect(bundle).toContain('FRAGMENT_HEAD: "#0284c7"');
    expect(bundle).toContain('FRAGMENT_HEAD: "#38bdf8"');
    // 忘了 npm run bundle-web 的症状是「Kotlin 侧全绿、真机按快捷键毫无反应」。
    expect(bundle).toContain("PARSE_BLOCK");
    expect(bundle).toContain("__englishSyntaxParseHoveredBlock");
    // 开关循环(2026-11-28 spec)两处「关」判据——鼠标停在卡片里、停在已出过卡的原文上
    // (卡片的兄弟节点)——都只活在 bundle 里;少一处就有一半入口漏判(对同一段重复下发或
    // 误报未找到)。两处都提示「该段正在解析中…」,只剩孤儿卡片兜底走「该段已解析」。
    expect(bundle.match(/该段正在解析中/g) ?? []).toHaveLength(2);
    expect(bundle).toContain("restoreBlock");
    expect(bundle).toContain("repaintBlock");
    expect(bundle).toContain("dataset.blockId");
    // F2 纠正反馈：桥消息与内联输入行同样只经 bundle 进真机——忘了重建 bundle 的症状
    // 是「单测全绿、真机失败行没有纠正按钮」。
    expect(bundle).toContain("FEEDBACK_REQUEST");
    expect(bundle).toContain("english-syntax-feedback");
    expect(bundle).toContain("english-syntax-correct");
    // 追问段落上下文（2026-11-28 spec）：sendChatAsk 的 surroundings 计算（走查/访问器/
    // 封顶）只经 bundle 进真机——忘了重建 bundle 的症状是「单测全绿、真机 CHAT_ASK
    // 永远不带 surroundings 键」（Kotlin 侧照常收九键消息，只是少了段落上下文）。
    expect(bundle).toContain("collectContextBlocks");
    expect(bundle).toContain("sentenceBlockElement");
    expect(bundle).toContain("buildChatSurroundings");
    // 截断标记 … 计入封顶的算法本体（capSurroundingBefore 的尾窗截断）必须在 bundle 里。
    expect(bundle).toContain("…");
  });

  it("RESTORE_ALL 清卡后不再把清卡误判成官方重渲染、也不重新亮出进度浮层", async () => {
    // 预置一个可被扫描的英文段。
    const el = document.createElement("p");
    el.id = "p1";
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);

    const initialize = (
      window as unknown as Record<string, unknown>
    ).__englishSyntaxInitialize as (previewId: string, generation: number) => void;
    const hostMessage = (
      window as unknown as Record<string, unknown>
    ).__englishSyntaxMessage as (message: Record<string, unknown>) => void;

    initialize("p1", 0);
    await flush();

    // 首批上报里应有 VISIBLE_BLOCKS；从中取真实 blockId 供 CORE_RESULT 命中渲染。
    const blocksMessage = posted.find((m) => m.type === "VISIBLE_BLOCKS");
    expect(blocksMessage).toBeDefined();
    const blocks = (blocksMessage as { blocks?: Array<{ blockId: string }> }).blocks ?? [];
    expect(blocks.length).toBeGreaterThan(0);
    const blockId = blocks[0]!.blockId;
    posted.length = 0;

    // 注入一条 CORE_RESULT 渲染出卡片：这会让 MutationObserver 里 trackPreviewRendered()
    // 把「有卡片」基线置为 true（previewHadCards = true）。
    hostMessage(coreResultMessage("p1", 0, blockId));
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();

    // 清空已发消息，只关注 RESTORE_ALL 之后的动作。
    posted.length = 0;

    // 用户点「停止并恢复原文」：Kotlin 发 RESTORE_ALL，JS 清掉卡片。
    hostMessage({ version: 1, type: "RESTORE_ALL", previewId: "p1", generation: 0 });
    await flush();

    // 关键回归断言：
    //  1) 我们主动清卡引发的 DOM 变更**不应**被上报为 PREVIEW_RENDERED（官方重渲染信号）。
    //  2) 进度浮层应保持隐藏（不在 RESTORE_ALL 后又 setStatus「正在解析」）。
    expect(posted.some((m) => m.type === "PREVIEW_RENDERED")).toBe(false);

    const status = document.getElementById("english-syntax-status");
    expect(status?.hidden ?? true).toBe(true);
  });
});

describe("bootstrap-entry 手动扫描模式", () => {
  it("autoScan=false 时只注册不上报，浮层也不亮", async () => {
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);

    const initialize = (window as unknown as Record<string, unknown>)
      .__englishSyntaxInitialize as (previewId: string, generation: number, autoScan?: boolean) => void;

    initialize("pv-manual", 0, false);
    await flush();

    expect(posted.some((m) => m.type === "VISIBLE_BLOCKS")).toBe(false);
    const status = document.getElementById("english-syntax-status");
    expect(status?.hidden ?? true).toBe(true);
  });

  it("autoScan 省略时仍按整篇模式上报（既有调用方不受影响）", async () => {
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);

    const initialize = (window as unknown as Record<string, unknown>)
      .__englishSyntaxInitialize as (previewId: string, generation: number, autoScan?: boolean) => void;

    initialize("pv-default", 0);
    await flush();

    expect(posted.some((m) => m.type === "VISIBLE_BLOCKS")).toBe(true);
  });

  it("上报的块全部出结果后浮层显示完成", async () => {
    // requestedBlocks 集合替换 reportedBlockCount 的回归：完成判定不能因为
    // settledBlocks 里残留上一轮的块而提前或永不满足。
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);

    const initialize = (window as unknown as Record<string, unknown>)
      .__englishSyntaxInitialize as (previewId: string, generation: number, autoScan?: boolean) => void;
    const hostMessage = (window as unknown as Record<string, unknown>)
      .__englishSyntaxMessage as (message: Record<string, unknown>) => void;

    initialize("pv-complete", 0, true);
    await flush();

    const blocksMessage = posted.find((m) => m.type === "VISIBLE_BLOCKS");
    expect(blocksMessage).toBeDefined();
    const blocks = (blocksMessage as { blocks?: Array<{ blockId: string }> }).blocks ?? [];
    expect(blocks).toHaveLength(1);

    hostMessage(coreResultMessage("pv-complete", 0, blocks[0]!.blockId));
    await flush();

    const label = document.querySelector(".english-syntax-status-label")?.textContent ?? "";
    expect(label).toContain("完成");
  });
});

describe("bootstrap-entry 纯缓存会话浮层（cacheOnly）", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;
  const label = (): string =>
    document.querySelector(".english-syntax-status-label")?.textContent ?? "";
  const statusEl = (): HTMLElement | null => document.getElementById("english-syntax-status");

  it("cacheOnly SESSION_STATE → 「✓ 缓存命中 x/y 句」并淡出，绕过 allSettled 公式", async () => {
    // F7：无 profile 的纯缓存会话里 miss 句保持原文、既不计 ready 也不计 failed，
    // 通用公式 `ready+failed>=discovered` 永不满足——必须走 state==="cacheOnly" 专属
    // 措辞并淡出。多批会话下每条 SESSION_STATE 带累计计数，文案随最新累计更新而不是
    // 卡在第一批的 x/y。
    initialize()("pv-cacheonly", 0, false);

    vi.useFakeTimers();
    try {
      // 第一批：2/5 命中。ready+failed=2 < discovered=5，公式会判「未完成」永转圈。
      hostMessage()({
        version: 1, type: "SESSION_STATE", previewId: "pv-cacheonly", generation: 0,
        state: "cacheOnly", ready: 2, discovered: 5, failed: 0,
      });
      expect(label()).toBe("✓ 缓存命中 2/5 句");
      expect(label()).not.toContain("句法学习");

      // 第二批（累计 3/8）：措辞随累计计数刷新。
      hostMessage()({
        version: 1, type: "SESSION_STATE", previewId: "pv-cacheonly", generation: 0,
        state: "cacheOnly", ready: 3, discovered: 8, failed: 0,
      });
      expect(label()).toBe("✓ 缓存命中 3/8 句");

      // 2.5s 后淡出（与「解析完成」同款 completeTimer）。
      expect(statusEl()?.hidden ?? true).toBe(false);
      vi.advanceTimersByTime(2500);
      expect(statusEl()?.hidden ?? true).toBe(true);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe("bootstrap-entry 按段解析", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const parseHovered = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxParseHoveredBlock as (
      target?: Element | null,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;
  const label = (): string =>
    document.querySelector(".english-syntax-status-label")?.textContent ?? "";

  it("异步绑定只消费按键时的悬停目标一次，已脱离 DOM 的目标作废", async () => {
    const first = document.createElement("p");
    first.textContent = "First.";
    const next = document.createElement("p");
    next.textContent = "Next.";
    document.body.append(first, next);
    initialize()("pv-delay", 0, false);
    await flush();
    posted.length = 0;
    const api = window as unknown as {
      __englishSyntaxCaptureHover: (id: string, target: Element) => void;
      __englishSyntaxConsumeHover: (id: string) => void;
    };
    api.__englishSyntaxCaptureHover("a", first);
    api.__englishSyntaxCaptureHover("b", next);
    next.remove();
    api.__englishSyntaxConsumeHover("b");
    api.__englishSyntaxConsumeHover("a");
    api.__englishSyntaxConsumeHover("a");
    await flush();
    expect(posted.filter((m) => m.type === "PARSE_BLOCK").map((m) => m.text)).toEqual(["First."]);
  });

  it("只发一条单块 PARSE_BLOCK，且不上报整篇", async () => {
    const para = document.createElement("p");
    // 故意很短：显式手势不受自动扫描的 20 字符门槛限制。
    para.textContent = "Short.";
    const other = document.createElement("p");
    other.textContent = "Another paragraph long enough for the auto scanner to pick it up.";
    document.body.append(para, other);

    initialize()("pv-hover", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();

    const parsed = posted.filter((m) => m.type === "PARSE_BLOCK");
    expect(parsed).toHaveLength(1);
    // 键集必须与 Kotlin 的 hasOnlyKeys 白名单逐字一致：多一个键整条消息就被丢掉，
    // 表现为「按快捷键毫无反应」而不是报错。
    expect(Object.keys(parsed[0]!).sort()).toEqual([
      "blockId",
      "generation",
      "previewId",
      "text",
      "type",
      "version",
    ]);
    expect(parsed[0]!.text).toBe("Short.");
    expect(parsed[0]!.blockId).toBe(para.getAttribute("data-english-syntax-block"));
    expect(posted.some((m) => m.type === "VISIBLE_BLOCKS")).toBe(false);
  });

  it("同一段 400ms 内重复触发只发一条", async () => {
    // 离屏渲染模式下同一次按键可能既到 IDE Action 又到 CEF，两条通道都会走到这里。
    const para = document.createElement("p");
    para.textContent = "Debounced paragraph text.";
    document.body.append(para);

    initialize()("pv-debounce", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    parseHovered()(para);
    await flush();

    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(1);
  });

  it("悬停不在正文上时提示且不发消息", async () => {
    const pre = document.createElement("pre");
    const code = document.createElement("code");
    code.textContent = "const answer = 1;";
    pre.append(code);
    document.body.append(pre);

    initialize()("pv-miss", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(code);
    await flush();

    expect(posted.some((m) => m.type === "PARSE_BLOCK")).toBe(false);
    expect(label()).toContain("未找到");
  });

  it("悬停在卡片上再按：恢复原文（卡片探针）", async () => {
    // 开关循环(2026-11-28 spec):解析 settle 后鼠标停在卡片上再按 = 关。
    // 原用例只造静态卡片验「不落未找到」,现在走真实链路(renderer 建卡带 data-block-id)。
    const para = document.createElement("p");
    para.textContent = "The service validates every response before returning anything.";
    document.body.append(para);

    initialize()("pv-card", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();
    const blockId = para.getAttribute("data-english-syntax-block")!;
    hostMessage()(coreResultMessage("pv-card", 0, blockId));
    await flush();
    const card = document.querySelector("[data-english-syntax-card]")!;
    expect(card).not.toBeNull();
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(true);
    posted.length = 0;

    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 5_000);
    parseHovered()(card);
    await flush();

    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(false);
    expect(document.querySelector("[data-english-syntax-card]")).toBeNull();
    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);
  });

  it("同一段解析完再按：恢复原文；再按重显卡片，句子映射不丢、成分仍点得动", async () => {
    // 用户 bug 的两处成因都钉在这条用例里（开关循环后行为升级）：
    //  ① 卡片插在原文之后，原文是卡片的**兄弟**节点 —— 上一条用例的
    //     `closest([data-english-syntax-card])` 只拦得住「鼠标停在卡片里」，
    //     停在原文上照样放行 → 对同一段重复下发 PARSE_BLOCK，而 Kotlin 侧那段已全 READY，
    //     于是没有任何 CORE_RESULT 回来撤掉「解析中」竖条与浮层。 → 原文探针也是关。
    //  ② 放行后 `renderer.registerBlock` 会清空该块的句子映射，卡片虽然还在 DOM 上、
    //     监听器也还在，但 `#showDetailLoading`/`#showDetailPanel` 查 `#sentences` 全部落空，
    //     点成分毫无反应。 → 重显路径绝不走 registerBlock,映射原样保留。
    const para = document.createElement("p");
    para.textContent = "The service validates every response before returning anything.";
    document.body.append(para);

    initialize()("pv-again", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();
    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(1);
    const blockId = para.getAttribute("data-english-syntax-block")!;

    hostMessage()(coreResultMessage("pv-again", 0, blockId));
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(true);

    // 跨过 400ms 去抖窗口：要证明拦住第二次的是「这段已出卡」判据，而不是去抖顺手挡掉。
    let later = Date.now() + 5_000;
    vi.spyOn(Date, "now").mockReturnValue(later);
    posted.length = 0;

    // 关:原文探针(原文此刻已隐藏,hover 链 quirks 同款)。
    parseHovered()(para);
    await flush();

    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(false);
    expect(document.querySelector("[data-english-syntax-card]")).toBeNull();

    // 开:卡片按既有渲染回来,不重新下发、不走 registerBlock(映射在,成分点得动)。
    later += 5_000;
    vi.spyOn(Date, "now").mockReturnValue(later);
    parseHovered()(para);
    await flush();

    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(true);
    const component = document.querySelector<HTMLElement>(".english-syntax-component");
    expect(component).not.toBeNull();
    component!.click();
    await flush();

    expect(posted.filter((m) => m.type === "DETAIL_REQUEST")).toHaveLength(1);
    expect(document.querySelector(".english-syntax-detail-loading")).not.toBeNull();
  });

  it("流式预览期间停在卡片上再按：提示正在解析中，卡片不动", async () => {
    // CORE_STREAM 已出预览卡、CORE_RESULT 未落地(requested 未 settled):这一按不得关。
    const para = document.createElement("p");
    para.textContent = "The service validates every response before returning anything.";
    document.body.append(para);

    initialize()("pv-stream", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();
    const blockId = para.getAttribute("data-english-syntax-block")!;
    hostMessage()({
      version: 1,
      type: "CORE_STREAM",
      previewId: "pv-stream",
      generation: 0,
      sentenceId: `s-${blockId}-0`,
      blockId,
      componentsJson: JSON.stringify([
        { startToken: 0, endToken: 1, role: "SUBJECT", translation: "该服务", text: "The service" },
      ]),
      tokensJson: JSON.stringify([
        { id: 0, text: "The", leadingWhitespace: "", punctuation: false },
        { id: 1, text: "service", leadingWhitespace: " ", punctuation: false },
      ]),
    });
    await flush();
    const card = document.querySelector("[data-english-syntax-card]")!;
    expect(card).not.toBeNull();
    posted.length = 0;

    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 5_000);
    parseHovered()(card);
    await flush();

    expect(label()).toContain("该段正在解析中");
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(true);
    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);
  });

  it("toggle 收走追问面板仅当其锚定句属于被关的块", async () => {
    // 面板是 document 级浮层、不挂在卡内:关别的块不得误收;关锚定块才随卡停停靠收走。
    const p1 = document.createElement("p");
    p1.textContent = "The service validates every response before returning anything.";
    const p2 = document.createElement("p");
    p2.textContent = "Another service handles completely different requests today.";
    document.body.append(p1, p2);

    initialize()("pv-chatblk", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(p1);
    await flush();
    hostMessage()(coreResultMessage("pv-chatblk", 0, p1.getAttribute("data-english-syntax-block")!));
    parseHovered()(p2);
    await flush();
    hostMessage()(coreResultMessage("pv-chatblk", 0, p2.getAttribute("data-english-syntax-block")!));
    await flush();
    expect(document.querySelectorAll("[data-english-syntax-card]")).toHaveLength(2);

    // p1 的句子打开追问面板(真单例,挂 document.documentElement)。
    installChatPanel();
    document.dispatchEvent(
      new CustomEvent(CHAT_ASK_REQUEST_EVENT, {
        detail: { sentenceId: `s-${p1.getAttribute("data-english-syntax-block")!}-0`, anchor: { x: 10, y: 10 } },
      }),
    );
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).not.toBeNull();

    // 跨去抖后关 p2:面板锚定 p1,不受牵连。
    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 5_000);
    const p2Card = p2.nextElementSibling as HTMLElement;
    parseHovered()(p2Card);
    await flush();
    expect(p2.hasAttribute("data-english-syntax-hidden")).toBe(false);
    expect(document.querySelector("[data-english-syntax-chat-panel]")).not.toBeNull();

    // 再关 p1(锚定块):面板随停停靠收走。
    const later = Date.now() + 10_000;
    vi.spyOn(Date, "now").mockReturnValue(later);
    parseHovered()(p1);
    await flush();
    expect(p1.hasAttribute("data-english-syntax-hidden")).toBe(false);
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();
  });

  it("关掉页面上最后一张卡不误报官方重渲染（不触发换代）", async () => {
    // PREVIEW_RENDERED 的 true→false 边沿必须排除「我方主动删卡」:RESTORE_ALL 分支早已
    // 同步复位 previewHadCards,单块 toggle 关同样删卡——按段解析是轻量模式,页上通常
    // 只有这一张卡,Alt+T 关它是最主流用法,恰好制造边沿。误报会让 Kotlin 换代重扫
    // (取消在飞请求、清追问停靠),第三按「开」退化成重新下发+registerBlock。
    const para = document.createElement("p");
    para.textContent = "The service validates every response before returning anything.";
    document.body.append(para);

    initialize()("pv-lastcard", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();
    const blockId = para.getAttribute("data-english-syntax-block")!;
    hostMessage()(coreResultMessage("pv-lastcard", 0, blockId));
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();
    posted.length = 0;

    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 5_000);
    parseHovered()(para);
    await flush();

    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(false);
    expect(document.querySelector("[data-english-syntax-card]")).toBeNull();
    expect(posted.some((m) => m.type === "PREVIEW_RENDERED")).toBe(false);
  });

  it("关之后去抖窗口内按「开」静默忽略，窗口过后重显卡片", async () => {
    const para = document.createElement("p");
    para.textContent = "The service validates every response before returning anything.";
    document.body.append(para);

    initialize()("pv-reopen", 0, false);
    await flush();
    posted.length = 0;

    parseHovered()(para);
    await flush();
    const blockId = para.getAttribute("data-english-syntax-block")!;
    hostMessage()(coreResultMessage("pv-reopen", 0, blockId));
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();

    // 关(跨首按去抖)。
    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 5_000);
    parseHovered()(para);
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).toBeNull();
    posted.length = 0;

    // 同一时刻仍在关的去抖窗口内:「开」静默忽略,卡片不得闪回。
    parseHovered()(para);
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).toBeNull();
    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);

    // 窗口过后:重显。
    const later = Date.now() + 5_000;
    vi.spyOn(Date, "now").mockReturnValue(later);
    parseHovered()(para);
    await flush();
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();
    expect(para.hasAttribute("data-english-syntax-hidden")).toBe(true);
    expect(posted.filter((m) => m.type === "PARSE_BLOCK")).toHaveLength(0);
  });

  it("keydown 兼底逐位匹配修饰键，并随 setHotkey 改键", async () => {
    initialize()("pv-keyboard", 0, false);
    await flush();

    const setHotkey = (window as unknown as Record<string, unknown>).__englishSyntaxSetHotkey as (
      descriptor: unknown,
    ) => void;
    const clearLabel = (): void => {
      const node = document.querySelector(".english-syntax-status-label");
      if (node !== null) node.textContent = "";
    };
    const press = (init: KeyboardEventInit): void => {
      document.dispatchEvent(new KeyboardEvent("keydown", { bubbles: true, ...init }));
    };

    // 修饰键必须逐一相等：Alt+Shift+T 不得触发绑定为 Alt+T 的入口。
    clearLabel();
    press({ code: "KeyT", altKey: true, shiftKey: true });
    await flush();
    expect(label()).toBe("");

    // 默认 Alt+T 触发。happy-dom 不实现 :hover，悬停查询取空 → 走「未找到」分支，
    // 这已足以证明入口被调用（用 event.code 而非 event.key：macOS 上 ⌥T 的 key 是 "†"）。
    press({ code: "KeyT", altKey: true });
    await flush();
    expect(label()).toContain("未找到");

    setHotkey({ code: "KeyJ", altKey: false, ctrlKey: true, shiftKey: false, metaKey: false });

    clearLabel();
    press({ code: "KeyT", altKey: true });
    await flush();
    expect(label()).toBe("");

    press({ code: "KeyJ", ctrlKey: true });
    await flush();
    expect(label()).toContain("未找到");

    // 显式 null = keymap 里没有可下发的绑定（两段式 chord / F7 之类）→ 关掉兼底监听。
    // 不能退回默认 Alt+T：那是用户没绑的幻影键位，按下去还会 preventDefault。
    setHotkey(null);
    clearLabel();
    press({ code: "KeyJ", ctrlKey: true });
    await flush();
    expect(label()).toBe("");
    press({ code: "KeyT", altKey: true });
    await flush();
    expect(label()).toBe("");

    // 复位：hotkey 是模块级状态，跨用例共享。
    setHotkey({ code: "KeyT", altKey: true, ctrlKey: false, shiftKey: false, metaKey: false });
  });
});

describe("bootstrap-entry 追问对话接线", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;

  /** 渲染出一张 core 成功卡（带追问图标），返回句 id 与图标元素。 */
  function renderOneSentence(previewId: string): { sentenceId: string; icon: HTMLElement } {
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);
    initialize()(previewId, 0, false);
    const blockId = el.getAttribute("data-english-syntax-block");
    if (blockId === null) throw new Error("scan did not assign a block id");
    hostMessage()(coreResultMessage(previewId, 0, blockId));
    const icon = document.querySelector<HTMLElement>(".english-syntax-chat-ask");
    if (icon === null) throw new Error("chat icon not rendered on core-success sentence");
    return { sentenceId: `s-${blockId}-0`, icon };
  }

  afterEach(() => {
    // chatPanel 是模块级 seam：不拆掉会让其它 describe 的 host 消息被这里的假面板吃掉。
    setChatPanel(null);
  });

  it("图标点击 → 打开面板回调 {sentenceId, anchor}，不发任何桥消息", async () => {
    const opens: Array<{ conversationId: string; sentenceId: string; anchor: { x: number; y: number } }> = [];
    const panel: ChatPanelSeam = {
      open: (request) => {
        opens.push(request);
      },
      handleHostMessage: () => {},
      activeConversation: () => null,
      restoreHistory: () => {},
    };
    setChatPanel(panel);
    const { sentenceId, icon } = renderOneSentence("pv-chat");
    posted.length = 0;

    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 150, clientY: 90 }));
    await flush();

    expect(opens).toHaveLength(1);
    expect(opens[0]!.sentenceId).toBe(sentenceId);
    expect(opens[0]!.anchor).toEqual({ x: 150, y: 90 });
    // conversationId 由 bootstrap 的模块级计数器铸造（`${previewId}:chat:${n}`），open 时传入。
    expect(opens[0]!.conversationId).toMatch(/^pv-chat:chat:\d+$/);
    // B3：点击时没有合法 question（Kotlin parseChatAsk 会拒收），CHAT_ASK 只能由面板 submit 驱动。
    expect(posted.filter((m) => m.type === "CHAT_ASK")).toHaveLength(0);
    expect(posted).toHaveLength(0);
  });

  it("再点一次图标 → 计数器递增出新的 conversationId", async () => {
    const opens: Array<{ conversationId: string }> = [];
    setChatPanel({
      open: (request) => {
        opens.push({ conversationId: request.conversationId });
      },
      handleHostMessage: () => {},
      activeConversation: () => null,
      restoreHistory: () => {},
    });
    const { icon } = renderOneSentence("pv-chat-again");

    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 1, clientY: 2 }));
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 3, clientY: 4 }));
    await flush();

    expect(opens).toHaveLength(2);
    expect(opens[0]!.conversationId).toMatch(/^pv-chat-again:chat:\d+$/);
    expect(opens[1]!.conversationId).not.toBe(opens[0]!.conversationId);
  });

  it("未注册面板时点击图标是无害 no-op", async () => {
    const { icon } = renderOneSentence("pv-nopanel");
    posted.length = 0;

    expect(() => icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 1, clientY: 2 }))).not.toThrow();
    await flush();

    expect(posted).toHaveLength(0);
  });

  it("面板 submit（sendChatAsk）→ 构造并发送 CHAT_ASK；空问题不发", async () => {
    initialize()("pv-ask", 0, false);

    const ok = sendChatAsk({
      conversationId: "pv-ask:chat:1",
      sentenceId: "s-b1-0",
      question: "  为什么这里是系表结构？  ",
      history: [
        { role: "user", content: "第一问" },
        { role: "assistant", content: "第一答" },
      ],
    });
    expect(ok).toBe(true);

    const ask = posted.find((m) => m.type === "CHAT_ASK");
    expect(ask).toBeDefined();
    // 键集必须与 Kotlin hasOnlyKeys 白名单逐字一致：多一个键整条消息就被静默丢弃。
    expect(Object.keys(ask!).sort()).toEqual([
      "conversationId",
      "generation",
      "history",
      "previewId",
      "question",
      "sentenceId",
      "type",
      "version",
    ]);
    expect(ask!.version).toBe(1);
    expect(ask!.previewId).toBe("pv-ask");
    expect(ask!.generation).toBe(0);
    expect(ask!.conversationId).toBe("pv-ask:chat:1");
    expect(ask!.sentenceId).toBe("s-b1-0");
    // question 在发送侧先 trim（与 Kotlin 门同口径）。
    expect(ask!.question).toBe("为什么这里是系表结构？");
    expect(ask!.history).toEqual([
      { role: "user", content: "第一问" },
      { role: "assistant", content: "第一答" },
    ]);

    // 空白问题：直接不发（面板 submit 的防呆回退）。
    expect(
      sendChatAsk({ conversationId: "pv-ask:chat:1", sentenceId: "s-b1-0", question: "   ", history: [] }),
    ).toBe(false);
    expect(posted.filter((m) => m.type === "CHAT_ASK")).toHaveLength(1);
  });

  it("CHAT_STREAM / CHAT_RESULT / CHAT_ERROR → 原样转发面板缝；旧 generation 到不了面板", async () => {
    const received: string[] = [];
    const messages: unknown[] = [];
    setChatPanel({
      open: () => {},
      handleHostMessage: (message) => {
        received.push(message.type);
        messages.push(message);
      },
      activeConversation: () => null,
      restoreHistory: () => {},
    });
    initialize()("pv-host", 3, false);

    hostMessage()({
      version: 1, type: "CHAT_STREAM", previewId: "pv-host", generation: 3,
      conversationId: "c1", text: "部分回答",
    });
    hostMessage()({
      version: 1, type: "CHAT_RESULT", previewId: "pv-host", generation: 3,
      conversationId: "c1", answer: "完整回答",
    });
    hostMessage()({
      version: 1, type: "CHAT_ERROR", previewId: "pv-host", generation: 3,
      conversationId: "c1", message: "REQUEST_CANCELLED：请求已取消",
    });
    await flush();

    expect(received).toEqual(["CHAT_STREAM", "CHAT_RESULT", "CHAT_ERROR"]);
    // 原样转发：与 parseHostMessage 的产物逐字段一致。REQUEST_CANCELLED 前缀渲染成中性
    // 文案是 Task 5 面板的事，接线层不得改写。
    expect(messages[0]).toEqual({
      version: 1, type: "CHAT_STREAM", previewId: "pv-host", generation: 3,
      conversationId: "c1", text: "部分回答",
    });
    expect(messages[1]).toEqual({
      version: 1, type: "CHAT_RESULT", previewId: "pv-host", generation: 3,
      conversationId: "c1", answer: "完整回答",
    });
    expect(messages[2]).toEqual({
      version: 1, type: "CHAT_ERROR", previewId: "pv-host", generation: 3,
      conversationId: "c1", message: "REQUEST_CANCELLED：请求已取消",
    });

    // 旧代次的迟到消息在 parseHostMessage 的 generation 等值门就被丢弃（第一道防线）。
    hostMessage()({
      version: 1, type: "CHAT_STREAM", previewId: "pv-host", generation: 2,
      conversationId: "c1", text: "旧代次",
    });
    await flush();
    expect(received).toHaveLength(3);
  });
});

// —— 追问段落上下文（CHAT_ASK.surroundings，2026-11-28 spec）——
//    sendChatAsk 内经 renderer.sentenceBlockElement 定位本句块 + collectContextBlocks
//    只读走查取候选集 + documentOrderedNeighbors/buildChatSurroundings 封顶组装。
describe("bootstrap-entry 追问段落上下文（CHAT_ASK surroundings）", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;

  const PARAGRAPHS = [
    "Alpha paragraph introduces the topic clearly for readers.",
    "The service validates every response before returning anything.",
    "Gamma paragraph concludes the discussion with a short summary.",
  ];

  /** 三段 Markdown DOM（中段含锚句 The service），返回段元素数组（文档序）。 */
  function threeParagraphs(): HTMLElement[] {
    return PARAGRAPHS.map((text) => {
      const el = document.createElement("p");
      el.textContent = text;
      document.body.append(el);
      return el;
    });
  }

  /** 三段 DOM + 中段出卡（CORE_RESULT 惰性注册 s-{blockId}-0），返回中段句 id。 */
  function setupMiddleSentence(previewId: string, autoScan: boolean): string {
    const paragraphs = threeParagraphs();
    initialize()(previewId, 0, autoScan);
    const middle = paragraphs[1]!;
    const blockId = middle.getAttribute("data-english-syntax-block");
    if (blockId === null) throw new Error("scan did not assign a block id");
    hostMessage()(coreResultMessage(previewId, 0, blockId));
    return `s-${blockId}-0`;
  }

  const askOnce = (previewId: string, sentenceId: string): Posted => {
    posted.length = 0;
    const ok = sendChatAsk({
      conversationId: `${previewId}:chat:1`,
      sentenceId,
      question: "这段为什么这么划分？",
      history: [],
    });
    expect(ok).toBe(true);
    const ask = posted.find((m) => m.type === "CHAT_ASK");
    if (ask === undefined) throw new Error("CHAT_ASK not posted");
    return ask;
  };

  it("autoScan 整篇模式：surroundings 三键 = 前段/本段/后段文本（中段已挂卡）", async () => {
    const sentenceId = setupMiddleSentence("pv-surr-auto", true);
    await flush();
    // auto 语义：整篇上报 + 中段已挂卡（原文打 HIDDEN）——只读走查必须照常拿全三段。
    expect(posted.some((m) => m.type === "VISIBLE_BLOCKS")).toBe(true);
    expect(document.querySelector("[data-english-syntax-card]")).not.toBeNull();

    const ask = askOnce("pv-surr-auto", sentenceId);
    expect(ask.surroundings).toEqual({
      before: PARAGRAPHS[0],
      current: PARAGRAPHS[1],
      after: PARAGRAPHS[2],
    });
  });

  it("manual initialize 形态：同样带三段上下文（走查不依赖 VISIBLE_BLOCKS 上报）", async () => {
    const sentenceId = setupMiddleSentence("pv-surr-manual", false);
    await flush();
    expect(posted.some((m) => m.type === "VISIBLE_BLOCKS")).toBe(false);

    const ask = askOnce("pv-surr-manual", sentenceId);
    expect(ask.surroundings).toEqual({
      before: PARAGRAPHS[0],
      current: PARAGRAPHS[1],
      after: PARAGRAPHS[2],
    });
  });

  it("巨长本段：current 封顶（恰 4000、含锚句、双侧 …），前后段原样", async () => {
    const oversized = `${"a".repeat(2000)} The service ${"b".repeat(3000)}`;
    const before = document.createElement("p");
    before.textContent = "Alpha paragraph sits before the oversized one.";
    const middle = document.createElement("p");
    middle.textContent = oversized;
    const after = document.createElement("p");
    after.textContent = "Gamma paragraph sits after the oversized one.";
    document.body.append(before, middle, after);
    initialize()("pv-surr-long", 0, false);
    const blockId = middle.getAttribute("data-english-syntax-block");
    if (blockId === null) throw new Error("scan did not assign a block id");
    // 锚句 = renderer 按 token 重建的句原文（tokensJson 只有 The/service）。
    hostMessage()(coreResultMessage("pv-surr-long", 0, blockId));
    await flush();

    const ask = askOnce("pv-surr-long", `s-${blockId}-0`);
    const surroundings = ask.surroundings as { before: string; current: string; after: string };
    expect(surroundings.before).toBe("Alpha paragraph sits before the oversized one.");
    expect(surroundings.after).toBe("Gamma paragraph sits after the oversized one.");
    // 锚句命中(2001)，回看 1200 → 起点 801；双侧真截断 → 净窗 3998 + 两个标记。
    expect(surroundings.current).toBe(`…${oversized.slice(801, 801 + MAX_CHAT_SURROUNDING_CURRENT_CHARS - 2)}…`);
    expect(surroundings.current).toContain("The service");
    expect(surroundings.current).toHaveLength(MAX_CHAT_SURROUNDING_CURRENT_CHARS);
  });

  it("未知句（renderer 无此句）：省略 surroundings 键，消息照发（优雅降级）", async () => {
    // 三段在场、但句从未注册（无 CORE_RESULT）——current 定位失败时键整体缺席,
    // 不发 surroundings: {}(空对象过不了桥门「至少一键在场」)。
    threeParagraphs();
    initialize()("pv-surr-unknown", 0, false);
    await flush();

    const ask = askOnce("pv-surr-unknown", "s-english-syntax-block-999-0");
    expect("surroundings" in ask).toBe(false);
    expect(Object.keys(ask).sort()).toEqual([
      "conversationId",
      "generation",
      "history",
      "previewId",
      "question",
      "sentenceId",
      "type",
      "version",
    ]);
  });
});

describe("bootstrap-entry 追问面板实装接线（ChatPanel）", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;

  /** 渲染出一张 core 成功卡（带追问图标），返回句 id 与图标元素（Task 4 同款夹具）。 */
  function renderOneSentence(previewId: string): { sentenceId: string; icon: HTMLElement } {
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);
    initialize()(previewId, 0, false);
    const blockId = el.getAttribute("data-english-syntax-block");
    if (blockId === null) throw new Error("scan did not assign a block id");
    hostMessage()(coreResultMessage(previewId, 0, blockId));
    // 同一用例里可能已渲染过别句的卡（换代重开路径），取文档序最后一个图标。
    const icons = document.querySelectorAll<HTMLElement>(".english-syntax-chat-ask");
    const icon = icons[icons.length - 1];
    if (icon === undefined) throw new Error("chat icon not rendered on core-success sentence");
    return { sentenceId: `s-${blockId}-0`, icon };
  }

  /** 实装面板:前面的 describe 在 afterEach 里 setChatPanel(null),这里重新注册。 */
  beforeEach(() => {
    installChatPanel();
  });

  afterEach(() => {
    // initialize() 的 dispose 已在换代时收走 host;这里兜底拆面板与 seam,不外溢到别的文件用例。
    document.querySelector("[data-english-syntax-chat-panel]")?.remove();
    setChatPanel(null);
  });

  it("图标点击 → 实装面板在锚点右下 14px 弹出,host 挂 documentElement,摘要行取锚定句原文", async () => {
    const { icon } = renderOneSentence("pv-live");
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 150, clientY: 90 }));
    await flush();

    const host = document.querySelector<HTMLElement>("[data-english-syntax-chat-panel]");
    expect(host).not.toBeNull();
    // 挂 document.documentElement:官方 updateDom 重写 body 带不走浮层。
    expect(host!.parentElement).toBe(document.documentElement);
    const surface = host!.querySelector<HTMLElement>(".english-syntax-chat-panel")!;
    expect(surface.style.left).toBe("164px"); // 150 + 14
    expect(surface.style.top).toBe("104px"); // 90 + 14
    // 摘要 = renderer 按 token 重建的句原文（夹具 tokensJson 只有 The/service）。
    expect(host!.querySelector(".english-syntax-chat-summary")?.textContent).toBe("The service");
    expect(host!.querySelector(".english-syntax-chat-summary")?.getAttribute("title")).toBe(
      "The service",
    );
  });

  it("Enter 提交 → CHAT_ASK 携带会话 id 与空历史;CHAT_STREAM/CHAT_RESULT 全量渲染进气泡", async () => {
    const { sentenceId, icon } = renderOneSentence("pv-round");
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 30, clientY: 30 }));
    await flush();
    posted.length = 0;

    const host = document.querySelector<HTMLElement>("[data-english-syntax-chat-panel]")!;
    const input = host.querySelector<HTMLTextAreaElement>("textarea")!;
    input.value = "  为什么这么划分?  ";
    input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    await flush();

    const ask = posted.find((m) => m.type === "CHAT_ASK");
    expect(ask).toBeDefined();
    expect(ask!.sentenceId).toBe(sentenceId);
    expect(ask!.question).toBe("为什么这么划分?");
    expect(ask!.conversationId).toMatch(/^pv-round:chat:\d+$/);
    expect(ask!.history).toEqual([]); // 首轮无历史
    // 面板侧:用户气泡已落、pending 气泡在建、输入禁用。
    expect(host.querySelectorAll(".english-syntax-chat-message--user")).toHaveLength(1);
    expect(host.querySelector(".english-syntax-chat-message--pending")).not.toBeNull();
    expect(input.disabled).toBe(true);

    const conversationId = ask!.conversationId as string;
    hostMessage()({
      version: 1, type: "CHAT_STREAM", previewId: "pv-round", generation: 0,
      conversationId, text: "流式半段",
    });
    await flush();
    expect(host.querySelector(".english-syntax-chat-message--assistant")!.textContent).toBe("流式半段");

    hostMessage()({
      version: 1, type: "CHAT_RESULT", previewId: "pv-round", generation: 0,
      conversationId, answer: "完整回答",
    });
    await flush();
    expect(host.querySelector(".english-syntax-chat-message--assistant")!.textContent).toBe("完整回答");
    expect(input.disabled).toBe(false);
  });

  it("第二轮提问的 CHAT_ASK 带上不含悬空轮的面板历史", async () => {
    const { icon } = renderOneSentence("pv-multi");
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 30, clientY: 30 }));
    await flush();

    const host = document.querySelector<HTMLElement>("[data-english-syntax-chat-panel]")!;
    const input = host.querySelector<HTMLTextAreaElement>("textarea")!;
    input.value = "问一";
    input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    await flush();
    const first = posted.find((m) => m.type === "CHAT_ASK")!;
    hostMessage()({
      version: 1, type: "CHAT_RESULT", previewId: "pv-multi", generation: 0,
      conversationId: first.conversationId, answer: "答一",
    });
    await flush();

    input.value = "问二";
    input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    await flush();

    const asks = posted.filter((m) => m.type === "CHAT_ASK");
    expect(asks).toHaveLength(2);
    expect(asks[1]!.conversationId).toBe(asks[0]!.conversationId); // 同一会话内多轮
    expect(asks[1]!.history).toEqual([
      { role: "user", content: "问一" },
      { role: "assistant", content: "答一" },
    ]);
  });

  it("CHAT_ERROR 画错误气泡并撤销悬空用户轮;REQUEST_CANCELLED 前缀渲染中性提示", async () => {
    const { icon } = renderOneSentence("pv-err");
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 30, clientY: 30 }));
    await flush();

    const host = document.querySelector<HTMLElement>("[data-english-syntax-chat-panel]")!;
    const input = host.querySelector<HTMLTextAreaElement>("textarea")!;
    const ask = (question: string): string => {
      input.value = question;
      input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
      return String(posted.find((m) => m.type === "CHAT_ASK")!.conversationId);
    };

    const first = ask("问一");
    await flush();
    hostMessage()({
      version: 1, type: "CHAT_ERROR", previewId: "pv-err", generation: 0,
      conversationId: first, message: "NETWORK_ERROR：模型请求失败",
    });
    await flush();
    expect(host.querySelector(".english-syntax-chat-message--error")?.textContent).toBe(
      "NETWORK_ERROR：模型请求失败",
    );
    expect(input.disabled).toBe(false);

    const second = ask("问二");
    expect(second).toBe(first); // 失败轮不入历史,会话 id 不变
    await flush();
    hostMessage()({
      version: 1, type: "CHAT_ERROR", previewId: "pv-err", generation: 0,
      conversationId: second, message: "REQUEST_CANCELLED：Scheduled request was cancelled",
    });
    await flush();
    // 取消是中性终态:notice 气泡,且不再新增红色错误气泡。
    expect(host.querySelector(".english-syntax-chat-message--notice")?.textContent).toBe(
      "本轮回答已取消，可重新提问",
    );
    expect(host.querySelectorAll(".english-syntax-chat-message--error")).toHaveLength(1);
  });

  it("initialize() 换代重初始化收走面板(stale 会话),迟到的 CHAT_* 无害", async () => {
    const { icon } = renderOneSentence("pv-regen");
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 30, clientY: 30 }));
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).not.toBeNull();

    // 官方重渲染 → Kotlin 换代 initialize(新 generation):旧会话上下文随 DOM 作废。
    initialize()("pv-regen", 1, false);
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();

    // 已作废会话的迟到消息不炸、不复活面板(conversationId 已被 dispose 清空)。
    expect(() =>
      hostMessage()({
        version: 1, type: "CHAT_STREAM", previewId: "pv-regen", generation: 1,
        conversationId: "pv-regen:chat:1", text: "迟到",
      }),
    ).not.toThrow();
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();

    // 面板对象常驻:下一次点图标照常重开。
    const { icon: icon2 } = renderOneSentence("pv-regen-2");
    icon2.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 10, clientY: 10 }));
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).not.toBeNull();
  });

  // —— 重开恢复(2026-11-25 spec):bootstrap 按句停靠,重开恢复历史;conversationId
  //    每次新铸;「新对话」显式丢弃;换代清空。 ——

  const chatHostOf = (): HTMLElement =>
    document.querySelector<HTMLElement>("[data-english-syntax-chat-panel]")!;
  const chatHeaderButton = (label: string): HTMLButtonElement | null =>
    [...chatHostOf().querySelectorAll<HTMLButtonElement>(".english-syntax-chat-header button")].find(
      (button) => button.textContent === label,
    ) ?? null;
  const chatMessages = (): string[] =>
    [...chatHostOf().querySelectorAll<HTMLElement>(".english-syntax-chat-message")].map(
      (bubble) => bubble.textContent ?? "",
    );
  const clickIcon = async (icon: HTMLElement): Promise<void> => {
    icon.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 30, clientY: 30 }));
    await flush();
  };
  const askViaPanel = async (question: string): Promise<Posted> => {
    const input = chatHostOf().querySelector<HTMLTextAreaElement>("textarea")!;
    input.value = question;
    input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    await flush();
    const asks = posted.filter((m) => m.type === "CHAT_ASK");
    return asks[asks.length - 1]!;
  };
  const deliverAnswer = async (
    previewId: string,
    generation: number,
    conversationId: string,
    answer: string,
  ): Promise<void> => {
    hostMessage()({
      version: 1,
      type: "CHAT_RESULT",
      previewId,
      generation,
      conversationId,
      answer,
    });
    await flush();
  };

  /** 渲染两张 core 成功卡(两段各一句),返回各自句 id 与图标。 */
  function renderTwoSentences(previewId: string): Array<{ sentenceId: string; icon: HTMLElement }> {
    const paragraphs = ["The service validates every response before returning anything.", "Readers understand the structure of complex sentences."].map(
      (text) => {
        const element = document.createElement("p");
        element.textContent = text;
        document.body.append(element);
        return element;
      },
    );
    initialize()(previewId, 0, false);
    const blockIds = paragraphs.map((element) => {
      const blockId = element.getAttribute("data-english-syntax-block");
      if (blockId === null) throw new Error("scan did not assign a block id");
      hostMessage()(coreResultMessage(previewId, 0, blockId));
      return blockId;
    });
    const icons = [...document.querySelectorAll<HTMLElement>(".english-syntax-chat-ask")];
    if (icons.length < 2) throw new Error("chat icons not rendered for two sentences");
    return blockIds.map((blockId, index) => ({ sentenceId: `s-${blockId}-0`, icon: icons[index]! }));
  }

  it("点「关闭」再点图标:历史恢复,续问携带恢复历史且 conversationId 新铸", async () => {
    const { sentenceId, icon } = renderOneSentence("pv-reopen");
    await clickIcon(icon);
    const first = await askViaPanel("问一");
    await deliverAnswer("pv-reopen", 0, String(first.conversationId), "答一");

    chatHeaderButton("关闭")!.click();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();

    await clickIcon(icon);
    expect(chatMessages()).toEqual(["问一", "答一"]);

    const second = await askViaPanel("问二");
    expect(second.sentenceId).toBe(sentenceId);
    expect(second.history).toEqual([
      { role: "user", content: "问一" },
      { role: "assistant", content: "答一" },
    ]);
    expect(second.conversationId).not.toBe(first.conversationId);
  });

  it("换句停靠回切恢复:他句是新会话,回切原句历史回来", async () => {
    const [first, second] = renderTwoSentences("pv-switch");
    await clickIcon(first.icon);
    const ask = await askViaPanel("问A");
    await deliverAnswer("pv-switch", 0, String(ask.conversationId), "答A");

    // 切句(不关闭):first 停靠,second 是空会话
    await clickIcon(second.icon);
    expect(chatMessages()).toEqual([]);

    // 回切 first:历史恢复
    await clickIcon(first.icon);
    expect(chatMessages()).toEqual(["问A", "答A"]);
  });

  it("「新对话」:清空换新 id 并丢弃停靠;重开不再恢复被丢弃的对话", async () => {
    const { icon } = renderOneSentence("pv-newchat");
    await clickIcon(icon);
    const first = await askViaPanel("旧问");
    await deliverAnswer("pv-newchat", 0, String(first.conversationId), "答旧");

    chatHeaderButton("新对话")!.click();
    await flush();
    expect(chatMessages()).toEqual([]); // 立即清空

    const second = await askViaPanel("新问");
    expect(second.history).toEqual([]); // 新会话不携带旧问答
    expect(second.conversationId).not.toBe(first.conversationId);
    await deliverAnswer("pv-newchat", 0, String(second.conversationId), "答新");

    // 关闭后重开:恢复的是新会话,被显式丢弃的旧对话不回来
    chatHeaderButton("关闭")!.click();
    await clickIcon(icon);
    expect(chatMessages()).toEqual(["新问", "答新"]);
  });

  it("换代清空停靠:换代后同句重开是空会话", async () => {
    const { icon } = renderOneSentence("pv-regenclear");
    await clickIcon(icon);
    const ask = await askViaPanel("问一");
    await deliverAnswer("pv-regenclear", 0, String(ask.conversationId), "答一");
    chatHeaderButton("关闭")!.click(); // 停靠

    // 换代重初始化:面板收走,store 应一并清空
    initialize()("pv-regenclear", 1, false);
    await flush();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();

    // 同一 <p> 重扫沿用 blockId(注释钉死:重扫同一批元素,sentenceId 照旧复用)
    // ——若 store 未清,重开即恢复;清空后应为空会话。
    const element = document.querySelector<HTMLElement>("[data-english-syntax-block]")!;
    const blockId = element.getAttribute("data-english-syntax-block")!;
    hostMessage()(coreResultMessage("pv-regenclear", 1, blockId));
    await flush();
    const icons = document.querySelectorAll<HTMLElement>(".english-syntax-chat-ask");
    const icon2 = icons[icons.length - 1];
    if (icon2 === undefined) throw new Error("chat icon not re-rendered after regen");
    await clickIcon(icon2);
    expect(chatMessages()).toEqual([]);
  });

  it("在飞轮关闭再重开:悬空问照显示,续问的 CHAT_ASK history 不含悬空问", async () => {
    const { icon } = renderOneSentence("pv-dangling");
    await clickIcon(icon);
    const first = await askViaPanel("悬空问"); // 不回 CHAT_RESULT:在飞中关闭

    chatHeaderButton("关闭")!.click();
    expect(document.querySelector("[data-english-syntax-chat-panel]")).toBeNull();

    await clickIcon(icon);
    expect(chatMessages()).toEqual(["悬空问"]);
    // 恢复的会话无在飞轮(id 已换):输入可用
    expect(
      chatHostOf().querySelector<HTMLTextAreaElement>("textarea")!.disabled,
    ).toBe(false);

    const second = await askViaPanel("续问");
    expect(second.history).toEqual([]); // 悬空问被裁出请求视图
    expect(second.conversationId).not.toBe(first.conversationId);
  });

  it("LRU 满载时切句重开最旧句:恢复先于本次停靠,不被逐出(2026-11-25 评审)", async () => {
    // 九句九块:每句一个 <p>,逐块喂 CORE_RESULT 渲染图标。
    const paragraphs = Array.from(
      { length: 9 },
      (_, index) => `Sentence number ${index + 1} talks about grammar.`,
    ).map((text) => {
      const element = document.createElement("p");
      element.textContent = text;
      document.body.append(element);
      return element;
    });
    initialize()("pv-lru", 0, false);
    const blockIds = paragraphs.map((element) => {
      const blockId = element.getAttribute("data-english-syntax-block");
      if (blockId === null) throw new Error("scan did not assign a block id");
      hostMessage()(coreResultMessage("pv-lru", 0, blockId));
      return blockId;
    });
    const icons = [...document.querySelectorAll<HTMLElement>(".english-syntax-chat-ask")];
    if (icons.length < 9) throw new Error("chat icons not rendered for nine sentences");

    // 停靠 8 句(开→问→关),第 9 句保持打开(store 满 8,活跃会话在 s9)
    for (let index = 0; index < 8; index += 1) {
      await clickIcon(icons[index]!);
      const ask = await askViaPanel(`问${index + 1}`);
      await deliverAnswer("pv-lru", 0, String(ask.conversationId), `答${index + 1}`);
      chatHeaderButton("关闭")!.click();
    }
    await clickIcon(icons[8]!);
    const ninth = await askViaPanel("问9");
    await deliverAnswer("pv-lru", 0, String(ninth.conversationId), "答9");

    // 点回最旧句:park(s9) 会把 store 推到 9 而逐出 s1——lookup 必须先于 park。
    await clickIcon(icons[0]!);
    expect(chatMessages()).toEqual(["问1", "答1"]);
  });
});

describe("bootstrap-entry F2 纠正反馈接线", () => {
  const initialize = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize as (
      previewId: string,
      generation: number,
      autoScan?: boolean,
    ) => void;
  const hostMessage = () =>
    (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;

  function coreErrorMessage(previewId: string, generation: number, blockId: string): Record<string, unknown> {
    // 详解失败（A9 quirk）：CORE_ERROR 带 code=DETAIL_FAILED，但 Kotlin 侧 record.core
    // 仍在——纠正入口（失败行的「纠正」按钮）据此保留。
    return {
      version: 1,
      type: "CORE_ERROR",
      previewId,
      generation,
      sentenceId: `s-${blockId}-0`,
      blockId,
      code: "DETAIL_FAILED",
      message: "detail request failed",
      tokensJson: JSON.stringify([
        { id: 0, text: "The", leadingWhitespace: "", punctuation: false },
        { id: 1, text: "service", leadingWhitespace: " ", punctuation: false },
      ]),
    };
  }

  /** 渲染出一条「曾有 core → 详解失败」的失败行（带纠正按钮），返回按钮元素。 */
  function renderHadCoreFailure(previewId: string): { sentenceId: string; correct: HTMLElement } {
    const el = document.createElement("p");
    el.textContent = "The service validates every response before returning anything.";
    document.body.append(el);
    initialize()(previewId, 0, false);
    const blockId = el.getAttribute("data-english-syntax-block");
    if (blockId === null) throw new Error("scan did not assign a block id");
    hostMessage()(coreResultMessage(previewId, 0, blockId));
    hostMessage()(coreErrorMessage(previewId, 0, blockId));
    const correct = document.querySelector<HTMLElement>(".english-syntax-correct");
    if (correct === null) throw new Error("correction button not rendered on had-core failure row");
    return { sentenceId: `s-${blockId}-0`, correct };
  }

  it("纠正按钮经 document 级委托打开输入行，点击本身不发任何桥消息", async () => {
    const { correct } = renderHadCoreFailure("pv-correct");
    posted.length = 0;

    correct.dispatchEvent(new MouseEvent("click", { bubbles: true }));
    await flush();

    const row = document.querySelector<HTMLElement>(".english-syntax-feedback");
    expect(row).not.toBeNull();
    // B3 同款钉子：点击时还没有合法 feedback（Kotlin parseFeedbackRequest 会拒收），
    // FEEDBACK_REQUEST 只能由输入行的提交驱动。
    expect(posted.filter((m) => m.type === "FEEDBACK_REQUEST")).toHaveLength(0);
  });

  it("行内提交 → FEEDBACK_REQUEST 键集与 Kotlin 白名单逐字一致、feedback 已 trim", async () => {
    const { sentenceId, correct } = renderHadCoreFailure("pv-submit");
    correct.dispatchEvent(new MouseEvent("click", { bubbles: true }));
    await flush();

    const row = document.querySelector<HTMLElement>(".english-syntax-feedback")!;
    const textarea = row.querySelector<HTMLTextAreaElement>(".english-syntax-feedback-input")!;
    expect(textarea.getAttribute("maxlength")).toBe("2000");
    textarea.value = "  of applications 应是定语不是状语  ";
    row.querySelector<HTMLButtonElement>(".english-syntax-feedback-submit")!.click();
    await flush();

    const request = posted.find((m) => m.type === "FEEDBACK_REQUEST");
    expect(request).toBeDefined();
    // 键集必须与 Kotlin hasOnlyKeys 白名单逐字一致：多一个键整条消息就被静默丢弃。
    expect(Object.keys(request!).sort()).toEqual([
      "feedback",
      "generation",
      "previewId",
      "sentenceId",
      "type",
      "version",
    ]);
    expect(request!.version).toBe(1);
    expect(request!.previewId).toBe("pv-submit");
    expect(request!.generation).toBe(0);
    expect(request!.sentenceId).toBe(sentenceId);
    expect(request!.feedback).toBe("of applications 应是定语不是状语");
    // 等待中禁用（renderer 职责，经真实 DOM 钉住）。
    expect(textarea.disabled).toBe(true);
  });

  it("FEEDBACK_ERROR 就地转发进输入行、失败行不动；旧 generation 的迟到错误到不了行里", async () => {
    const { sentenceId, correct } = renderHadCoreFailure("pv-fberr");
    correct.dispatchEvent(new MouseEvent("click", { bubbles: true }));
    await flush();
    const row = document.querySelector<HTMLElement>(".english-syntax-feedback")!;
    const textarea = row.querySelector<HTMLTextAreaElement>(".english-syntax-feedback-input")!;
    textarea.value = "划分不对";
    row.querySelector<HTMLButtonElement>(".english-syntax-feedback-submit")!.click();
    await flush();

    const failureErrorBefore = document.querySelector(".english-syntax-error")?.textContent;
    hostMessage()({
      version: 1, type: "FEEDBACK_ERROR", previewId: "pv-fberr", generation: 0,
      sentenceId, message: "INVALID_MODEL_OUTPUT：Model output remained invalid after one repair: components[1].role: must be a known grammar role",
    });
    await flush();

    const rowError = row.querySelector(".english-syntax-feedback-error");
    expect(rowError?.textContent).toContain("Model output remained invalid after one repair");
    // 卡片不动：失败行仍是详解失败文案，没有被失败重画。
    expect(document.querySelector(".english-syntax-error")?.textContent).toBe(failureErrorBefore);
    expect(textarea.disabled).toBe(false);

    // 旧代次的迟到错误在 parseHostMessage 的 generation 等值门就被丢弃（第一道防线）。
    hostMessage()({
      version: 1, type: "FEEDBACK_ERROR", previewId: "pv-fberr", generation: 7,
      sentenceId, message: "STALE：late",
    });
    await flush();
    expect(row.querySelector(".english-syntax-feedback-error")?.textContent).not.toContain("STALE");
  });

  it("纠正成功 CORE_RESULT → 既有重画路径更新卡片并移除输入行", async () => {
    const { correct } = renderHadCoreFailure("pv-fbok");
    correct.dispatchEvent(new MouseEvent("click", { bubbles: true }));
    await flush();
    const row = document.querySelector<HTMLElement>(".english-syntax-feedback")!;
    const textarea = row.querySelector<HTMLTextAreaElement>(".english-syntax-feedback-input")!;
    textarea.value = "划分不对";
    row.querySelector<HTMLButtonElement>(".english-syntax-feedback-submit")!.click();
    await flush();

    const blockId = document
      .querySelector<HTMLElement>("[data-english-syntax-block]")
      ?.getAttribute("data-english-syntax-block");
    if (typeof blockId !== "string" || blockId === "") throw new Error("block element missing");
    // 纠正成功：Kotlin applyOutcome 落账后按既有 CORE_RESULT 路径（blockId=句所在块）重发。
    hostMessage()(coreResultMessage("pv-fbok", 0, blockId));
    await flush();

    expect(document.querySelector(".english-syntax-feedback")).toBeNull();
    expect(document.querySelectorAll(".english-syntax-component").length).toBeGreaterThan(0);
  });
});

describe("bootstrap-entry 朗读接线", () => {
  async function renderCard(previewId: string): Promise<string> {
    const paragraph = document.createElement("p");
    paragraph.id = `${previewId}-p`;
    paragraph.textContent = "The service validates every response.";
    document.body.append(paragraph);
    (window as unknown as Record<string, unknown>).__englishSyntaxInitialize?.(previewId, 0);
    await flush();
    const blocksMessage = posted.find((m) => m.type === "VISIBLE_BLOCKS");
    const blocks = ((blocksMessage as { blocks?: Array<{ blockId: string }> })?.blocks) ?? [];
    const blockId = blocks[0]!.blockId;
    posted.length = 0;
    const hostMessage = (window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void;
    hostMessage(coreResultMessage(previewId, 0, blockId));
    await flush();
    return blockId;
  }

  it("句头喇叭点击 → TTS_SPEAK 六键;再点 → TTS_STOP 五键", async () => {
    const blockId = await renderCard("pvtts");
    const speak = document.querySelector<HTMLButtonElement>("[data-english-syntax-speak]");
    expect(speak).not.toBeNull();
    speak!.click();
    await flush();
    const speakMessage = posted.find((m) => m.type === "TTS_SPEAK");
    expect(speakMessage).toBeDefined();
    expect(Object.keys(speakMessage!).sort()).toEqual([
      "generation",
      "previewId",
      "sentenceId",
      "text",
      "type",
      "version",
    ]);
    posted.length = 0;
    // 按下态点击 → TTS_STOP。
    speak!.click();
    await flush();
    const stopMessage = posted.find((m) => m.type === "TTS_STOP");
    expect(stopMessage).toBeDefined();
    expect(Object.keys(stopMessage!).sort()).toEqual(["generation", "previewId", "type", "version"]);
    void blockId;
  });

  it("TTS_ERROR(generation 等值) → 复位该句按下态", async () => {
    await renderCard("pvtts2");
    const speak = document.querySelector<HTMLButtonElement>("[data-english-syntax-speak]")!;
    speak.click();
    await flush();
    expect(speak.getAttribute("aria-pressed")).toBe("true");
    ((window as unknown as Record<string, unknown>).__englishSyntaxMessage as (
      message: Record<string, unknown>,
    ) => void)({
      version: 1,
      type: "TTS_ERROR",
      previewId: "pvtts2",
      generation: 0,
      sentenceId: speak.dataset.sentenceId!,
      message: "未安装系统语音命令",
    });
    await flush();
    expect(speak.getAttribute("aria-pressed")).toBe("false");
  });
});
