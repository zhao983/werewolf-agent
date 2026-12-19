const http = require("node:http"),
  fs = require("node:fs"),
  path = require("node:path"),
  assert = require("node:assert/strict"),
  { randomUUID } = require("node:crypto");
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || "playwright");
// 所有接口在本机模拟，不代理到当前后端或任一模型供应商。
const root = path.resolve(__dirname, "../dist"),
  keyName = "werewolf-model-connections:v1",
  requests = [],
  pending = new Set(),
  unexpected = [];
let slowEntered;
const server = http.createServer(async (req, res) => {
  function send(status, body) {
    if (!res.destroyed) {
      res.writeHead(status, { "content-type": "application/json" });
      res.end(JSON.stringify(body));
    }
  }
  if (req.url.startsWith("/api/")) {
    if (req.url === "/api/games" && req.method === "GET") {
      send(200, []);
      return;
    }
    if (req.url === "/api/ai/models") {
      let raw = "";
      for await (const part of req) raw += part;
      const body = JSON.parse(raw);
      requests.push(body);
      if (body.baseUrl.includes("/slow")) {
        const release = () => {
          pending.delete(release);
          send(200, { models: ["stale-model"] });
        };
        pending.add(release);
        slowEntered?.(release);
        return;
      }
      if (body.apiKey === "bad") {
        send(502, { error: "认证失败" });
        return;
      }
      send(200, {
        models: body.baseUrl.endsWith("/empty") ? [] : ["model-a", "model-b"],
      });
      return;
    }
    unexpected.push(req.method + " " + req.url);
    send(404, {});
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
});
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
    const context = await browser.newContext({
        viewport: { width: 1440, height: 1000 },
      }),
      page = await context.newPage(),
      errors = [];
    page.on("pageerror", (e) => errors.push(e.message));
    const read = () =>
      page.evaluate(
        (key) => JSON.parse(localStorage.getItem(key) || "null"),
        keyName,
      );
    const form = page.locator(".settings-panel"),
      url = form.getByLabel("API Base URL", { exact: true }),
      apiKey = form.getByLabel("API Key", { exact: true }),
      model = form.getByLabel("Model", { exact: true });
    async function load() {
      const response = page.waitForResponse((r) =>
        r.url().endsWith("/api/ai/models"),
      );
      await form
        .getByRole("button", { name: "获取可用模型", exact: true })
        .click();
      const result = await response;
      await form
        .getByRole("button", { name: "获取可用模型", exact: true })
        .waitFor();
      return result;
    }
    async function nav(name) {
      await page.getByRole("link", { name, exact: true }).click();
    }
    await page.goto(base);
    await page
      .getByRole("button", { name: "全部 LLM Agent", exact: true })
      .click();
    for (let i = 1; i <= 7; i++)
      assert.equal(
        await page
          .getByLabel("Player " + i + " Agent 类型", { exact: true })
          .inputValue(),
        "LLM",
      );
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    );
    await page.setViewportSize({ width: 1440, height: 1000 });
    const beforeRoles = await page
      .locator(".config-grid input")
      .evaluateAll((nodes) => nodes.map((n) => n.value));
    await page.getByLabel("玩家总数", { exact: true }).fill("9");
    await page
      .getByRole("button", { name: "全部 LLM Agent", exact: true })
      .click();
    for (let i = 1; i <= 9; i++)
      assert.equal(
        await page
          .getByLabel("Player " + i + " Agent 类型", { exact: true })
          .inputValue(),
        "LLM",
      );
    const afterRoles = await page
      .locator(".config-grid input")
      .evaluateAll((nodes) => nodes.map((n) => n.value));
    assert.deepEqual(beforeRoles.slice(1), afterRoles.slice(1));
    await page.getByLabel("玩家总数", { exact: true }).fill("7");
    await nav("AI 设置");
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("player2");
    await page.getByLabel("使用独立模型配置", { exact: true }).check();
    await url.fill("https://independent.example.test/v1");
    await apiKey.fill("dummy-own-key");
    await model.fill("independent-model");
    await nav("总览");
    await page
      .getByRole("button", { name: "全部 LLM Agent", exact: true })
      .click();
    await nav("AI 设置");
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("player2");
    assert.ok(
      await page.getByLabel("使用独立模型配置", { exact: true }).isChecked(),
    );
    assert.equal(await model.inputValue(), "independent-model");
    results.push("全部 LLM 支持变更人数并保留独立配置");
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("default");
    const originalKey = "dummy-common-ABCDEFGH";
    await url.fill("https://provider.example.test/v1/");
    await apiKey.fill(originalKey);
    await model.fill("typed-model");
    assert.equal(await read(), null);
    assert.equal((await load()).status(), 200);
    await form
      .getByText("获取到 2 个模型，请从列表选择。", { exact: true })
      .waitFor();
    let saved = await read();
    assert.equal(saved.connections.length, 1);
    const id = saved.connections[0].id;
    assert.equal(saved.connections[0].apiKey, originalKey);
    assert.equal(
      saved.connections[0].baseUrl,
      "https://provider.example.test/v1",
    );
    assert.equal(await model.inputValue(), "typed-model");
    assert.ok(
      !(
        await form.getByLabel("选择历史连接", { exact: true }).innerText()
      ).includes(originalKey),
    );
    await apiKey.fill("bad");
    assert.equal((await load()).status(), 502);
    assert.equal((await read()).connections.length, 1);
    await url.fill("https://provider.example.test/empty");
    await apiKey.fill("dummy-empty");
    assert.equal((await load()).status(), 200);
    assert.equal((await read()).connections.length, 1);
    await url.fill("https://provider.example.test/v1");
    await apiKey.fill(originalKey);
    await load();
    assert.equal((await read()).connections.length, 1);
    assert.equal((await read()).connections[0].id, id);
    results.push("仅非空成功列表保存，失败和空列表不保存，相同连接去重");
    await page.reload();
    assert.equal(await apiKey.inputValue(), "");
    const beforeRestore = requests.length;
    await form.getByLabel("选择历史连接", { exact: true }).selectOption(id);
    assert.equal(await url.inputValue(), "https://provider.example.test/v1");
    assert.equal(await apiKey.inputValue(), originalKey);
    assert.equal(await model.inputValue(), "");
    assert.equal(requests.length, beforeRestore);
    await apiKey.fill("dummy-second-ABCDEFGH");
    await load();
    assert.equal((await read()).connections.length, 2);
    results.push("刷新后主动选择历史，恢复 URL 和密钥且不自动请求");
    await nav("总览");
    await page
      .getByRole("button", { name: "全部 LLM Agent", exact: true })
      .click();
    await nav("AI 设置");
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("player1");
    await page.getByLabel("使用独立模型配置", { exact: true }).check();
    await model.fill("keep-this-model");
    await form.getByLabel("Temperature", { exact: true }).fill("0.4");
    await form.getByLabel("选择历史连接", { exact: true }).selectOption(id);
    assert.equal(await apiKey.inputValue(), originalKey);
    assert.equal(await model.inputValue(), "keep-this-model");
    assert.equal(
      await form.getByLabel("Temperature", { exact: true }).inputValue(),
      "0.4",
    );
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("default");
    assert.equal(await apiKey.inputValue(), "dummy-second-ABCDEFGH");
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("player1");
    await form.getByRole("button", { name: "删除此连接", exact: true }).click();
    assert.equal((await read()).connections.length, 1);
    assert.equal(await apiKey.inputValue(), originalKey);
    await page.evaluate(() => localStorage.setItem("unrelated-owner", "keep"));
    await form
      .getByRole("button", { name: "清空连接历史", exact: true })
      .click();
    assert.equal(await read(), null);
    assert.equal(
      await page.evaluate(() => localStorage.getItem("unrelated-owner")),
      "keep",
    );
    results.push(
      "独立配置可复用，选择不污染其他座位，删除不改当前表单或其他站点数据",
    );
    await url.fill("https://slow.example.test/slow");
    await apiKey.fill("dummy-stale");
    const entered = new Promise((r) => (slowEntered = r));
    await form
      .getByRole("button", { name: "获取可用模型", exact: true })
      .click();
    const release = await entered;
    await page
      .getByLabel("模型配置对象", { exact: true })
      .selectOption("default");
    release();
    await page.evaluate(() => new Promise(requestAnimationFrame));
    assert.equal(await read(), null);
    results.push("切换配置后迟到的成功响应不能保存凭据");
    // 历史条数有界；测试请求仍只到本地模拟接口，不连接这些示例域名。
    for (let i = 0; i < 21; i++) {
      await url.fill("https://provider-" + i + ".example.test/v1");
      await apiKey.fill("dummy-key-" + i);
      await load();
    }
    saved = await read();
    assert.equal(saved.connections.length, 20);
    assert.equal(
      saved.connections[0].baseUrl,
      "https://provider-20.example.test/v1",
    );
    assert.ok(
      !saved.connections.some(
        (e) => e.baseUrl === "https://provider-0.example.test/v1",
      ),
    );
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    );
    if (process.env.WEREWOLF_TEST_OUTPUT_DIR)
      await page.screenshot({
        path: path.join(
          process.env.WEREWOLF_TEST_OUTPUT_DIR,
          "connection-history-mobile.png",
        ),
        fullPage: true,
      });
    results.push("最多保留20条近期连接，手机布局无横向溢出");
    assert.deepEqual(errors, []);
    await context.close();
    const blocked = await browser.newContext();
    await blocked.addInitScript(() => {
      const old = Storage.prototype.setItem;
      Storage.prototype.setItem = function (k, v) {
        if (k === "werewolf-model-connections:v1")
          throw new DOMException("denied", "QuotaExceededError");
        return old.call(this, k, v);
      };
    });
    const p = await blocked.newPage();
    await p.goto(base + "/settings");
    await p
      .getByLabel("API Base URL", { exact: true })
      .fill("https://provider.example.test/v1");
    await p.getByLabel("API Key", { exact: true }).fill("dummy-blocked");
    await p.getByRole("button", { name: "获取可用模型", exact: true }).click();
    await p.getByLabel("选择可用模型", { exact: true }).waitFor();
    await p
      .getByRole("alert")
      .filter({ hasText: "浏览器未能更新连接历史" })
      .waitFor();
    assert.equal(
      await p.evaluate((key) => localStorage.getItem(key), keyName),
      null,
    );
    await blocked.close();
    results.push("存储失败不影响当前模型列表，明确显示未保存");
    const broken = await browser.newContext();
    await broken.addInitScript(() =>
      localStorage.setItem("werewolf-model-connections:v1", "BROKEN_HISTORY"),
    );
    const q = await broken.newPage();
    await q.goto(base + "/settings");
    await q.getByRole("alert").filter({ hasText: "格式无效" }).waitFor();
    await q
      .getByLabel("API Base URL", { exact: true })
      .fill("https://provider.example.test/v1");
    await q.getByLabel("API Key", { exact: true }).fill("dummy-valid");
    await q.getByRole("button", { name: "获取可用模型", exact: true }).click();
    await q.getByLabel("选择可用模型", { exact: true }).waitFor();
    assert.equal(
      await q.evaluate((key) => localStorage.getItem(key), keyName),
      "BROKEN_HISTORY",
    );
    await q.getByRole("button", { name: "清空连接历史", exact: true }).click();
    assert.equal(
      await q.evaluate((key) => localStorage.getItem(key), keyName),
      null,
    );
    await q.getByRole("button", { name: "获取可用模型", exact: true }).click();
    await q
      .getByText("获取到 2 个模型，请从列表选择。", { exact: true })
      .waitFor();
    assert.equal(
      (
        await q.evaluate(
          (key) => JSON.parse(localStorage.getItem(key)),
          keyName,
        )
      ).connections.length,
      1,
    );
    await broken.close();
    results.push("损坏历史不被静默覆盖，清空后可重新保存");
    const extra = await browser.newContext();
    await extra.addInitScript(
      ({ key, id }) =>
        localStorage.setItem(
          key,
          JSON.stringify({
            version: 1,
            connections: [
              {
                id,
                baseUrl: "https://saved.example.test/v1",
                apiKey: "dummy-saved",
                savedAt: 1,
                model: "injected-model",
                temperature: 2,
              },
            ],
          }),
        ),
      { key: keyName, id: randomUUID() },
    );
    const r = await extra.newPage();
    await r.goto(base + "/settings");
    await r.getByLabel("Model", { exact: true }).fill("my-model");
    await r
      .getByLabel("选择历史连接", { exact: true })
      .selectOption({ index: 1 });
    assert.equal(
      await r.getByLabel("Model", { exact: true }).inputValue(),
      "my-model",
    );
    assert.equal(
      await r.getByLabel("Temperature", { exact: true }).inputValue(),
      "0.7",
    );
    await extra.close();
    results.push("历史额外字段不会并入模型参数");
    assert.deepEqual(unexpected, []);
    console.log(
      JSON.stringify({
        passed: results.length,
        cases: results,
        currentServiceAccessed: false,
        gamesCreated: 0,
      }),
    );
  } finally {
    for (const release of pending) release();
    await browser?.close();
    server.closeAllConnections();
    await new Promise((r) => server.close(r));
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
