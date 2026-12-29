import "fake-indexeddb/auto";
import { it, expect, vi } from "vitest";
import { OfficialClient, officialProfile, type Job } from "./official-client";
import vectors from "../../../shared-fixtures/official-ai-v1.json";
import { AnalysisCache } from "./analysis-cache";
import { exportCacheFile, importCacheFile } from "../options/cache-transfer";
import { CachedAnalysisService } from "./analysis-service";
import { OpenAiCompatibleAdapter } from "./openai-compatible-adapter";

const sentence = {
  sentenceId: "s",
  text: "Go",
  tokens: [{ id: 0, text: "Go", leadingWhitespace: "", start: 0, end: 2, punctuation: false }],
};
const job: Job = { task: "core", payload: { sentences: [sentence] } };
const origin = "https://gateway.invalid";
it.each([64, 65])(
  "bounds official repair lists at %i issues without dropping later sentences",
  async (count) => {
    const second = {
      ...sentence,
      sentenceId: "t",
      text: "Do",
      tokens: [{ ...sentence.tokens[0]!, text: "Do" }],
    };
    const bad = {
      ...valid,
      components: [...Array.from({ length: count }, () => null), ...valid.components],
    };
    const texts = [
      [bad, ...Array.from({ length: count - 2 }, () => valid)],
      [valid, { ...valid, sentenceId: "t" }],
      [bad],
      [valid],
    ];
    const repairs: { groups?: { sentenceId: string; errors: unknown[] }[]; errors?: unknown[] }[] =
      [];
    const official = new OfficialClient(origin, auth, (url, init) => {
      if (String(url).endsWith("/repair"))
        repairs.push(
          (JSON.parse(init.body as string) as { payload: (typeof repairs)[number] }).payload,
        );
      return Promise.resolve(
        Response.json({ requestId: id(), text: JSON.stringify({ sentences: texts.shift() }) }),
      );
    });
    const service = new CachedAnalysisService({
      cache: await AnalysisCache.open({ accountId: id() }),
      official,
      adapter: new OpenAiCompatibleAdapter(),
      scheduler: { schedule: (r) => r.input.run(signal), cancelDocument: vi.fn() },
    });
    const input = { profile: officialProfile, documentId: "d" };
    const { result } = await service.analyzeCore(
      { ...input, sentences: [sentence, second] },
      signal,
    );
    await service.reanalyzeWithFeedback(
      {
        ...input,
        sentence,
        core: result[0]!,
        feedback: "检查",
        pageUrl: "private",
        sentenceInstanceId: "s",
      },
      signal,
    );
    const groups = repairs[0]!.groups!;
    expect.soft(groups).toHaveLength(64);
    expect.soft(groups[0]!.errors).toHaveLength(64);
    expect.soft(groups.some((g) => g.sentenceId === "t")).toBe(true);
    expect(repairs[1]!.errors).toHaveLength(64);
  },
);
it("switchDuringStream: abort after a delta prevents any validated writes", async () => {
  const generation = new AbortController();
  const cache = await AnalysisCache.open({ accountId: id() });
  const oldWrites = vi.spyOn(cache, "putCore");
  const requestId = id();
  const content = JSON.stringify({ sentences: [valid] });
  const frames = [
    { requestId, seq: 0, type: "delta", data: { content } },
    { requestId, seq: 1, type: "done", data: {} },
  ];
  const official = new OfficialClient(origin, auth, () =>
    Promise.resolve(
      new Response(frames.map((e) => `data: ${JSON.stringify(e)}\n\n`).join(""), {
        headers: { "Content-Type": "text/event-stream" },
      }),
    ),
  );
  const service = new CachedAnalysisService({
    cache,
    official,
    generation: generation.signal,
    adapter: new OpenAiCompatibleAdapter(),
    scheduler: { schedule: (r) => r.input.run(signal), cancelDocument: vi.fn() },
  });
  await expect(
    service.analyzeCore(
      {
        profile: officialProfile,
        documentId: "d",
        sentences: [sentence],
        onStreamedComponent: () => generation.abort(),
      },
      signal,
    ),
  ).rejects.toMatchObject({ code: "REQUEST_CANCELLED" });
  expect(oldWrites.mock.calls.length).toBe(0);
});
it("accepts fixture sequence alias and rejects truncated streams without replay", async () => {
  for (const length of [1, 2]) {
    const http = vi.fn(() =>
      Promise.resolve(
        new Response(
          vectors.sse
            .slice(0, length)
            .map((e) => `data: ${JSON.stringify(e)}\n\n`)
            .join(""),
          { headers: { "Content-Type": "text/event-stream" } },
        ),
      ),
    );
    const result = new OfficialClient(origin, auth, http).execute(job, signal, vi.fn());
    if (length === 1) await expect(result).rejects.toThrow("可能已扣费");
    else await expect(result).resolves.toMatchObject({ text: "文本" });
    expect(http).toHaveBeenCalledTimes(1);
  }
});
it("routes detail, prefetch, correction and flat repair without custom metadata or generic detail repairs", async () => {
  const requests: unknown[] = [];
  const requestId = id();
  const texts = ["{}", "{}", " {} ", JSON.stringify({ sentences: [valid] })];
  const official = new OfficialClient(origin, auth, (url, init) => {
    requests.push([url, JSON.parse(init.body as string) as unknown]);
    return Promise.resolve(Response.json({ requestId, text: texts.shift() }));
  });
  const service = new CachedAnalysisService({
    cache: await AnalysisCache.open({ accountId: id() }),
    official,
    adapter: new OpenAiCompatibleAdapter(),
    scheduler: { schedule: (r) => r.input.run(signal), cancelDocument: vi.fn() },
  });
  const core = {
    ...valid,
    schemaVersion: 3,
    modelProfileId: "official",
  } as import("../shared/grammar").CoreAnalysis;
  const input = { sentence, core, profile: officialProfile, documentId: "d" };
  const focus = { startToken: 0, endToken: 0 };
  await expect(service.analyzeDetail({ ...input, focus }, signal)).rejects.toMatchObject({
    code: "INVALID_MODEL_OUTPUT",
  });
  expect(await service.analyzeSentenceDetails(input, signal)).toEqual({ succeeded: 0, failed: 1 });
  const correction = { sentence, core, feedback: "请检查" };
  expect(
    (
      await service.reanalyzeWithFeedback(
        {
          ...input,
          feedback: correction.feedback,
          pageUrl: "private",
          sentenceInstanceId: "private",
        },
        signal,
      )
    ).result.components,
  ).toEqual(valid.components);
  expect(requests).toEqual(
    [
      ["detail", 10, { sentence, core, focus }],
      ["sentence-details", 10, { sentence, core, focuses: [focus] }],
      ["correction", 21, correction],
      [
        "repair",
        21,
        {
          correction,
          raw: " {} ",
          previousRequestId: requestId,
          originalRequestId: requestId,
          errors: expect.any(Array) as unknown,
        },
      ],
    ].map(([task, templateVersion, payload]) => [
      `${origin}/api/v1/ai/${task as string}`,
      { contract: 1, templateVersion, payload },
    ]),
  );
});
const auth = { access: vi.fn(() => Promise.resolve("access")) };
const signal = new AbortController().signal;
it("does not report AI_PAUSED as possible billing or bad credentials", async () => {
  const client = new OfficialClient(origin, auth, () =>
    Promise.resolve(Response.json({ code: "AI_PAUSED", dispatched: false }, { status: 503 })),
  );
  await expect(client.execute(job, signal, vi.fn())).rejects.toThrow(/暂停/);
});
it.each([
  ["QUOTA_EXHAUSTED", 429, "个人"],
  ["RATE_LIMITED", 429, "限流"],
  ["QUOTA_PAUSED", 503, "暂停"],
  ["SITE_BUDGET", 503, "全站"],
] as const)("explains %s before dispatch", async (code, status, hint) => {
  const client = new OfficialClient(origin, auth, () =>
    Promise.resolve(Response.json({ code, dispatched: false }, { status })),
  );
  await expect(client.execute(job, signal, vi.fn())).rejects.toThrow(hint);
});
it("shows only the short ledger number on a dispatched stream failure", async () => {
  const event = {
    requestId: crypto.randomUUID(),
    seq: 0,
    type: "error",
    data: { code: "UPSTREAM_ERROR", dispatched: true },
  };
  const client = new OfficialClient(origin, auth, () =>
    Promise.resolve(
      new Response(`data: ${JSON.stringify(event)}\n\n`, {
        headers: { "Content-Type": "text/event-stream" },
      }),
    ),
  );
  await expect(client.execute(job, signal, vi.fn())).rejects.toThrow(
    `#${event.requestId.slice(0, 8)}…`,
  );
});
const id = () => crypto.randomUUID();
const valid = {
  sentenceId: "s",
  components: [{ startToken: 0, endToken: 0, role: "PREDICATE", translation: "走" }],
};
it.each([
  [401, false, 2],
  [401, true, 1],
  [429, false, 1],
] as const)("status %i dispatched %s", async (status, dispatched, count) => {
  const http = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(() =>
    Promise.resolve(Response.json({ dispatched, code: "DENIED" }, { status })),
  );
  await expect(
    new OfficialClient(origin, auth, http).execute(job, signal, vi.fn()),
  ).rejects.toMatchObject({ retryable: false });
  expect(http).toHaveBeenCalledTimes(count);
  expect(http.mock.calls[0]![1]).toMatchObject({ redirect: "error", credentials: "omit" });
  expect(
    new Set(http.mock.calls.map(([, init]) => new Headers(init.headers).get("Idempotency-Key")))
      .size,
  ).toBe(1);
});
it("switchDuringStream: rejects late writes and isolates transfer from other accounts and custom", async () => {
  const generation = new AbortController();
  const accountId = id();
  const cache = await AnalysisCache.open({ accountId, signal: generation.signal });
  await cache.putCore("a".repeat(64), "official", valid);
  const file = await exportCacheFile(cache);
  for (const other of [await AnalysisCache.open({ accountId: id() }), await AnalysisCache.open()]) {
    expect((await exportCacheFile(other)).core).toEqual([]);
    expect((await importCacheFile(other, JSON.stringify(file))).ok).toBe(false);
  }
  generation.abort();
  await expect(cache.putCore("b", "official", valid)).rejects.toBeDefined();
  expect((await exportCacheFile(await AnalysisCache.open({ accountId }))).core).toHaveLength(1);
});
it("sends exact previous raw, previous input batch and only failed groups on each repair; cache hits cost nothing", async () => {
  const second = {
    ...sentence,
    sentenceId: "t",
    text: "Run",
    tokens: [{ ...sentence.tokens[0]!, text: "Run", end: 3 }],
  };
  const texts = [
    " " + JSON.stringify({ sentences: [valid] }) + "\n",
    " non-json ",
    JSON.stringify({ sentences: [{ ...valid, sentenceId: "t" }] }),
  ];
  const ids = [id(), id(), id()];
  const requests: unknown[] = [];
  const official = new OfficialClient(origin, auth, (url, init) => {
    const i = requests.length;
    requests.push([url, JSON.parse(init.body as string) as unknown]);
    return Promise.resolve(Response.json({ requestId: ids[i], text: texts[i] }));
  });
  const service = new CachedAnalysisService({
    cache: await AnalysisCache.open({ accountId: id() }),
    official,
    adapter: new OpenAiCompatibleAdapter(),
    scheduler: { schedule: (r) => r.input.run(signal), cancelDocument: vi.fn() },
  });
  const input = { profile: officialProfile, documentId: "d", sentences: [sentence, second] };
  expect((await service.analyzeCore(input, signal)).result).toHaveLength(2);
  expect((await service.analyzeCore(input, signal)).cacheHit).toBe(true);
  expect(requests).toHaveLength(3);
  for (const i of [1, 2])
    expect(requests[i]).toMatchObject([
      origin + "/api/v1/ai/repair",
      {
        contract: 1,
        templateVersion: 21,
        payload: {
          originalRequestId: ids[0],
          previousRequestId: ids[i - 1],
          raw: texts[i - 1],
          sentences: i === 1 ? input.sentences : [second],
          groups: [{ sentenceId: "t", kind: "missing" }],
        },
      },
    ]);
});
