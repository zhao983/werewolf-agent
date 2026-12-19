const http = require("node:http"),
  fs = require("node:fs"),
  path = require("node:path"),
  assert = require("node:assert/strict"),
  { randomUUID } = require("node:crypto");
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || "playwright");
// 所有 /api 都由此模拟器处理；没有代理，不读取真实 Cookie，也绝不访问 8080。
const root = path.resolve(__dirname, "../dist"),
  fixtures = new Map(),
  probes = [];
const model = {
  model: "mock-reasoner",
  temperature: 0.7,
  maxTokens: 1000,
  decisionMode: "JSON",
  requestTimeoutSeconds: 120,
  tokenLimitParameter: "MAX_TOKENS",
  enableThinking: true,
  toolChoiceMode: "REQUIRED",
  thinkingStyle: "THINKING_OBJECT",
  reasoningEffort: "LOW",
  tokenBudgetScope: "TOTAL_OUTPUT",
};
function fixture(mode, terminalAfter = 1) {
  const id = randomUUID(),
    f = {
      id,
      mode,
      terminalAfter,
      posts: [],
      calls: 0,
      successes: 0,
      failures: 0,
      protected: 0,
      hold: null,
      errors: [],
      completedRequests: new Set(),
    };
  f.game = {
    summary: {
      gameId: id,
      result: "ONGOING",
      days: 2,
      eventCount: 1,
      playerCount: 7,
      phase: "DAY_DISCUSSION",
    },
    config: {
      playerCount: 7,
      werewolves: 2,
      villagers: 3,
      seers: 1,
      witches: 1,
    },
    players: Array.from({ length: 7 }, (_, i) => ({
      id: "player" + (i + 1),
      name: "Player" + (i + 1),
      role: null,
      status: "ALIVE",
    })),
    events: [
      {
        day: 2,
        phase: "DAY_DISCUSSION",
        type: "PHASE_CHANGED",
        actorId: null,
        targetId: null,
        text: "模拟第2天讨论",
      },
    ],
    manual: true,
    nextCommand: "NEXT_ACTION",
    nextActorId: "player2",
    retryBlocked: false,
    nextActionId: randomUUID(),
    actionRevision: 0,
    recovery: null,
  };
  f.actions = [];
  fixtures.set(id, f);
  return f;
}
function send(res, status, body) {
  if (!res.destroyed) {
    res.writeHead(status, { "content-type": "application/json" });
    res.end(JSON.stringify(body));
  }
}
function fail(f, res) {
  f.calls++;
  f.failures++;
  f.protected++;
  f.game.actionRevision++;
  f.game.retryBlocked = f.protected >= 3;
  f.game.recovery = {
    code: "TOKEN_LIMIT",
    consecutiveFailures: f.protected,
    tokenLimitFailures: f.failures,
    automaticRetryAvailable: f.failures === 1 && !f.game.retryBlocked,
  };
  f.actions.push({
    sequence: f.actions.length + 1,
    day: 2,
    phase: "DAY_DISCUSSION",
    playerId: "player2",
    action: null,
    targetPlayerId: null,
    status: "ERROR",
    decisionMillis: 1,
    metrics: {
      apiCalls: 1,
      apiFailures: 1,
      invalidReplies: 0,
      usageReportedCalls: 1,
      promptTokens: 20,
      completionTokens: 1000,
      totalTokens: 1020,
      requestMillis: 1,
    },
    diagnostics: [
      {
        attempt: 1,
        code: "TOKEN_LIMIT",
        httpStatus: 200,
        finishReason: "LENGTH",
        toolCallCount: 0,
        outputExceededLimit: false,
        requestMillis: 1,
        completionTokens: 1000,
        reasoningTokens: 1000,
        budget: {
          parameter: "MAX_TOKENS",
          scope: "TOTAL_OUTPUT",
          configuredLimit: 1000,
          completionTokens: 1000,
          reasoningTokens: 1000,
          estimatedAnswerTokens: 0,
          observation: "REASONING_ONLY_TRUNCATED",
          thinkingRequested: true,
          reasoningEffort: "LOW",
        },
      },
    ],
  });
  send(res, 502, {
    error: "TOKEN_LIMIT：HTTP 200，但推理占满1000，动作未提交。",
  });
}
function commit(f) {
  f.calls++;
  f.successes++;
  f.game.actionRevision++;
  f.game.nextActionId = randomUUID();
  f.game.recovery = null;
  f.game.nextActorId = "player3";
  const terminal = f.successes >= f.terminalAfter;
  f.game.events.push({
    day: 2,
    phase: terminal ? "GAME_OVER" : "DAY_DISCUSSION",
    type: terminal ? "GAME_OVER" : "PLAYER_SPEAK",
    actorId: "player2",
    targetId: null,
    text: terminal ? "模拟结束" : "模拟合法发言",
  });
  f.game.summary.eventCount = f.game.events.length;
  if (terminal) {
    f.game.summary.result = "VILLAGER_WIN";
    f.game.summary.phase = "GAME_OVER";
    f.game.nextActionId = null;
    f.game.nextCommand = "NONE";
  }
}
const server = http.createServer(async (req, res) => {
  try {
    if (req.url.startsWith("/api/")) {
      if (req.url === "/api/ai/test") {
        let raw = "";
        for await (const part of req) raw += part;
        const config = JSON.parse(raw);
        probes.push(config);
        send(res, 422, {
          success: false,
          message: "服务响应但没有完整答案，TOKEN_LIMIT",
          elapsedMillis: 1,
          decisionMode: config.decisionMode,
          budget: {
            parameter: config.tokenLimitParameter,
            scope: config.tokenBudgetScope,
            configuredLimit: config.maxTokens,
            completionTokens: 1000,
            reasoningTokens: 1000,
            estimatedAnswerTokens: 0,
            observation: "REASONING_ONLY_TRUNCATED",
            thinkingRequested: config.enableThinking,
            reasoningEffort: config.reasoningEffort,
          },
        });
        return;
      }
      if (req.url === "/api/games") {
        send(
          res,
          200,
          [...fixtures.values()].map((f) => f.game.summary),
        );
        return;
      }
      const m = req.url.match(/^\/api\/games\/([^/]+)(?:\/(.*))?$/),
        f = m && fixtures.get(m[1]);
      if (!f) {
        send(res, 404, {});
        return;
      }
      if (req.method === "GET" && !m[2]) {
        if (f.mode === "unknown" && f.posts.length) {
          send(res, 503, { error: "模拟状态读取失败" });
          return;
        }
        send(res, 200, f.game);
        return;
      }
      if (m[2] === "observer") {
        send(res, 200, {
          players: f.game.players,
          notes: [],
          knowledge: null,
          memory: null,
          models: { player2: model },
          currentDecision:
            f.game.summary.result === "ONGOING"
              ? { playerId: "player2", model, recovery: f.game.recovery }
              : null,
          actions: f.actions,
        });
        return;
      }
      if (m[2] === "retry") {
        f.protected = 0;
        f.game.retryBlocked = false;
        f.game.recovery.consecutiveFailures = 0;
        f.game.recovery.automaticRetryAvailable = false;
        send(res, 200, f.game);
        return;
      }
      if (m[2] === "advance") {
        let raw = "";
        for await (const part of req) raw += part;
        const body = JSON.parse(raw);
        f.posts.push(body);
        if (f.completedRequests.has(body.requestId)) {
          send(res, 200, f.game);
          return;
        }
        if (
          body.expectedActionId !== f.game.nextActionId ||
          body.expectedRevision !== f.game.actionRevision
        ) {
          f.errors.push("stale execution");
          send(res, 409, { error: "STALE_ACTION", code: "STALE_ACTION" });
          return;
        }
        if (f.mode === "hold-token") {
          f.hold = () => fail(f, res);
          return;
        }
        if (f.mode === "hold-transport") {
          f.hold = () => send(res, 502, { error: "gateway" });
          return;
        }
        if (f.mode === "legacy") {
          fail(f, res);
          delete f.game.nextActionId;
          delete f.game.actionRevision;
          delete f.game.recovery;
          return;
        }
        if (
          f.mode === "always-token" ||
          (f.mode === "token-then-ok" && !f.failures)
        ) {
          fail(f, res);
          return;
        }
        if (f.mode === "not-received" && f.posts.length === 1) {
          send(res, 502, { error: "gateway" });
          return;
        }
        if (f.mode === "unknown") {
          send(res, 504, { error: "结果未知" });
          return;
        }
        commit(f);
        f.completedRequests.add(body.requestId);
        if (f.mode === "lost" || f.mode === "lost-terminal") {
          if (f.posts.length === 1) {
            send(res, 502, { error: "网关丢失了已提交动作的成功响应" });
            return;
          }
        }
        if (f.mode === "storage") {
          send(res, 503, { error: "保存失败", code: "STORAGE_ERROR" });
          return;
        }
        send(res, 200, f.game);
        return;
      }
      send(res, 404, {});
      return;
    }
    let file = path.resolve(
      root,
      "." + decodeURIComponent(req.url.split("?")[0]),
    );
    if (
      !file.startsWith(root + path.sep) ||
      !fs.existsSync(file) ||
      !fs.statSync(file).isFile()
    )
      file = path.join(root, "index.html");
    res.setHeader(
      "Content-Type",
      {
        ".html": "text/html",
        ".js": "text/javascript",
        ".css": "text/css",
        ".png": "image/png",
      }[path.extname(file)] || "application/octet-stream",
    );
    fs.createReadStream(file).pipe(res);
  } catch (e) {
    console.error(e);
    send(res, 500, { error: "fixture failure" });
  }
});
async function until(check) {
  for (let i = 0; i < 300; i++) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 10));
  }
  throw Error("fixture wait timed out");
}
(async () => {
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = "http://127.0.0.1:" + server.address().port;
  let browser;
  const results = [];
  try {
    browser = await chromium.launch({
      executablePath: process.env.CHROME_PATH || undefined,
      headless: true,
    });
    async function run(mode, terminalAfter, body) {
      const f = fixture(mode, terminalAfter),
        context = await browser.newContext({
          viewport: { width: 1280, height: 950 },
        }),
        page = await context.newPage(),
        errors = [];
      if (mode === "legacy") {
        delete f.game.nextActionId;
        delete f.game.actionRevision;
        delete f.game.recovery;
      }
      page.on("pageerror", (e) => errors.push(e.message));
      try {
        await page.goto(base + "/game/" + f.id);
        await page
          .getByRole("button", { name: "自动推进", exact: true })
          .waitFor();
        await page.clock.install();
        await body(f, page);
        await page.clock.runFor(6000);
        assert.deepEqual(errors, []);
        assert.deepEqual(f.errors, []);
        results.push({ mode, requests: f.posts.length, modelCalls: f.calls });
      } finally {
        f.hold?.();
        await context.close();
      }
    }
    const start = (page) =>
      page.getByRole("button", { name: "自动推进", exact: true }).click();
    await run("token-then-ok", 1, async (f, page) => {
      await start(page);
      await page.getByText(/本次截断动作确认未提交/).waitFor();
      assert.equal(f.calls, 1);
      await page.clock.runFor(2000);
      await page
        .getByRole("heading", { name: "对局回放", exact: true })
        .waitFor();
      assert.equal(f.calls, 2);
      assert.notEqual(f.posts[0].requestId, f.posts[1].requestId);
      assert.equal(f.posts[0].expectedActionId, f.posts[1].expectedActionId);
    });
    await run("always-token", 1, async (f, page) => {
      await start(page);
      await page.getByText(/本次截断动作确认未提交/).waitFor();
      await page.clock.runFor(2000);
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      assert.equal(f.calls, 2);
      await page.clock.runFor(5000);
      assert.equal(f.calls, 2);
      await page.getByRole("button", { name: /下一名玩家发言/ }).click();
      await page
        .getByRole("button", { name: "解除重试保护", exact: true })
        .waitFor();
      assert.equal(f.calls, 3);
      await page
        .getByRole("button", { name: "解除重试保护", exact: true })
        .click();
      await start(page);
      await until(() => f.calls === 4);
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      await page.clock.runFor(5000);
      assert.equal(f.calls, 4);
      assert.ok(
        (await page.locator("body").innerText()).includes(
          "解除保护不会增加本局预算",
        ),
      );
      if (process.env.WEREWOLF_TEST_OUTPUT_DIR)
        await page.screenshot({
          path: path.join(
            process.env.WEREWOLF_TEST_OUTPUT_DIR,
            "repeated-truncation.png",
          ),
          fullPage: true,
        });
    });
    await run("lost", 2, async (f, page) => {
      await start(page);
      await until(() => f.calls === 1);
      await page.getByText("等待 player3 行动。", { exact: false }).waitFor();
      await page.clock.runFor(1200);
      await page
        .getByRole("heading", { name: "对局回放", exact: true })
        .waitFor();
      assert.equal(f.calls, 2);
      assert.notEqual(f.posts[0].expectedActionId, f.posts[1].expectedActionId);
    });
    await run("lost-terminal", 1, async (f, page) => {
      await start(page);
      await page
        .getByRole("heading", { name: "对局回放", exact: true })
        .waitFor();
      assert.equal(f.calls, 1);
    });
    await run("not-received", 1, async (f, page) => {
      await start(page);
      await page
        .getByRole("heading", { name: "对局回放", exact: true })
        .waitFor();
      assert.equal(f.posts.length, 2);
      assert.deepEqual(f.posts[0], f.posts[1]);
      assert.equal(f.calls, 1);
    });
    await run("normal", 1, async (f, page) => {
      await start(page);
      await page
        .getByRole("heading", { name: "对局回放", exact: true })
        .waitFor();
      assert.equal(f.posts.length, 1);
    });
    await run("hold-token", 1, async (f, page) => {
      await start(page);
      await until(() => !!f.hold);
      await page
        .getByRole("button", { name: "暂停自动推进", exact: true })
        .click();
      f.hold();
      f.hold = null;
      await until(() => f.failures === 1);
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      await page.clock.runFor(3000);
      assert.equal(f.calls, 1);
    });
    await run("hold-transport", 1, async (f, page) => {
      await start(page);
      await until(() => !!f.hold);
      await page
        .getByRole("button", { name: "暂停自动推进", exact: true })
        .click();
      f.hold();
      f.hold = null;
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      await page.clock.runFor(3000);
      assert.equal(f.posts.length, 1);
      assert.equal(f.calls, 0);
    });
    await run("token-then-ok", 1, async (f, page) => {
      await start(page);
      await page.getByText(/本次截断动作确认未提交/).waitFor();
      await page
        .getByRole("button", { name: "暂停自动推进", exact: true })
        .click();
      await page.clock.runFor(4000);
      assert.equal(f.calls, 1);
    });
    await run("unknown", 1, async (f, page) => {
      await start(page);
      await until(() => f.posts.length === 1);
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      await page.clock.runFor(4000);
      assert.equal(f.posts.length, 1);
    });
    await run("storage", 2, async (f, page) => {
      await start(page);
      await until(() => f.calls === 1);
      await page.getByText(/动作已提交，但存档失败/).waitFor();
      await page.clock.runFor(4000);
      assert.equal(f.calls, 1);
    });
    await run("legacy", 1, async (f, page) => {
      await start(page);
      await until(() => f.calls === 1);
      await page
        .getByRole("button", { name: "自动推进", exact: true })
        .waitFor();
      await page.clock.runFor(4000);
      assert.equal(f.calls, 1);
    });
    const probeContext = await browser.newContext(),
      probePage = await probeContext.newPage();
    try {
      await probePage.goto(base + "/settings");
      await probePage
        .getByLabel("API Base URL", { exact: true })
        .fill("http://127.0.0.1:9/v1");
      await probePage
        .getByLabel("Model", { exact: true })
        .fill("isolated-probe");
      await probePage
        .getByRole("button", { name: "DeepSeek 低推理设置", exact: true })
        .click();
      await probePage
        .getByRole("button", { name: "测试模型连接", exact: true })
        .click();
      await probePage
        .locator(".budget-details")
        .getByText(/没有留下可用答案/)
        .waitFor();
      assert.equal(probes[0].maxTokens, 1000);
      assert.equal(probes[0].thinkingStyle, "THINKING_OBJECT");
      assert.equal(probes[0].reasoningEffort, "LOW");
      await probePage
        .getByRole("button", { name: "DeepSeek 关闭思考设置", exact: true })
        .click();
      await probePage
        .getByRole("button", { name: "测试模型连接", exact: true })
        .click();
      await probePage
        .locator(".budget-details")
        .getByText(/已请求关闭思考，但服务仍报告推理用量/)
        .waitFor();
      assert.equal(probes[1].maxTokens, 1000);
      assert.equal(probes[1].enableThinking, false);
      assert.equal(probes[1].reasoningEffort, null);
      await probePage
        .getByLabel("预算计量口径", { exact: true })
        .selectOption("UNKNOWN");
      assert.equal(probes.length, 2);
    } finally {
      await probeContext.close();
    }
    console.log(
      JSON.stringify({
        passed: results.length + 1,
        cases: results,
        budgetProbeVerified: true,
        currentServiceAccessed: false,
      }),
    );
  } finally {
    await browser?.close();
    server.closeAllConnections();
    await new Promise((r) => server.close(r));
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
