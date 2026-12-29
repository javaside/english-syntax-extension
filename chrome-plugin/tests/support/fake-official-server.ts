import { createServer } from "node:http";
import { randomUUID } from "node:crypto";
export async function fakeOfficialServer() {
  const requests: { path: string; stream: boolean; body: string; auth?: string }[] = [];
  const quota = { remaining: 0, resetAt: "2026-12-29T00:00:00Z", serviceStatus: "EXHAUSTED" };
  let rotations = 0;
  const server = createServer((req, res) => {
    let body = "";
    req.setEncoding("utf8");
    req.on("data", (s: string) => {
      body += s;
    });
    req.on("end", () => {
      const path = req.url!,
        stream = req.headers.accept === "text/event-stream";
      requests.push({ path, stream, body, auth: req.headers.authorization });
      const json = (value: unknown) =>
        res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(value));
      if (path === "/oauth2/token")
        return json({
          access_token: `access${++rotations}`,
          refresh_token: `refresh${rotations}`,
          token_type: "Bearer",
          expires_in: 600,
        });
      if (path === "/api/v1/me") return json({ accountId: randomUUID() });
      if (path === "/api/v1/quota") return json(quota);
      if (path === "/oauth2/revoke") return json({});
      const { payload } = JSON.parse(body) as {
        payload: { sentences?: { sentenceId: string }[]; question?: string };
      };
      const requestId = randomUUID();
      const text = payload.question
        ? "官方回答"
        : JSON.stringify({
            sentences: payload.sentences?.map(({ sentenceId }) => ({
              sentenceId,
              components: [
                { role: "SUBJECT", startToken: 0, endToken: 1, translation: "好奇的学生" },
                { role: "PREDICATE", startToken: 2, endToken: 3, translation: "总是问" },
                { role: "OBJECT", startToken: 4, endToken: 5, translation: "问题" },
                { role: "ADVERBIAL", startToken: 6, endToken: 7, translation: "课堂上" },
              ],
            })),
          });
      if (!stream) return json({ requestId, text });
      res.writeHead(200, { "Content-Type": "text/event-stream" });
      res.write(": alive\n\n");
      res.write(
        "data: " +
          JSON.stringify({ requestId, seq: 0, type: "delta", data: { content: text } }) +
          "\n\n",
      );
      if (payload.question !== "hold")
        res.end("data: " + JSON.stringify({ requestId, seq: 1, type: "done", data: {} }) + "\n\n");
    });
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const addr = server.address();
  if (!addr || typeof addr === "string") throw Error();
  return {
    requests,
    quota,
    origin: `http://127.0.0.1:${addr.port}`,
    close() {
      server.closeAllConnections();
      server.close();
    },
  };
}
