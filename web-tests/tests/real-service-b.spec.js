import { expect, test } from "@playwright/test";

const url = process.env.JADECODEII_SERVICE_URL;
const workspace = process.env.JADECODEII_REAL_WORKSPACE;

test("真实服务 B 取消后断线，并从容旧快照游标补发", async ({ page, context, request }) => {
  test.skip(!url || !workspace, "缺少真实服务 B 地址");
  await page.goto(`${url}/`);
  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="workspace-input"]').fill(workspace);
  await page.locator('[data-testid="task-source-new"]').check();
  await page.locator('[data-testid="new-task-goal"]').fill("真实服务 B 目标");
  await page.locator('[data-testid="new-task-constraints"]').fill("保持可恢复");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await page.locator('[data-testid="mode-toggle"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");

  await page.locator('[data-testid="composer-input"]').fill("取消这次执行");
  await page.locator('[data-testid="send-message"]').click();
  await expect(page.locator('[data-testid="abort-run"]')).toBeVisible();
  page.once("dialog", (dialog) => dialog.accept());
  await page.locator('[data-testid="abort-run"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("中止", { timeout: 30_000 });

  const response = page.waitForResponse((candidate) =>
    candidate.url().includes("/sessions/session-1/messages")
      && candidate.request().method() === "POST");
  await page.locator('[data-testid="composer-input"]').fill("关闭页面后继续执行");
  await page.locator('[data-testid="send-message"]').click();
  const receipt = await (await response).json();
  const runId = receipt.runId;
  await expect.poll(async () => {
    const run = await (await request.get(`${url}/runs/${runId}`)).json();
    return run.status;
  }, { timeout: 20_000 }).toBe("RUNNING");
  const snapshot = await (await request.get(`${url}/sessions/session-1/snapshot`)).json();
  const cursor = snapshot.cursor.commitPosition;
  await page.close();
  await expect.poll(async () => {
    const run = await (await request.get(`${url}/runs/${runId}`)).json();
    return run.status;
  }, { timeout: 45_000 }).toBe("COMPLETED");

  const reopened = await context.newPage();
  await reopened.goto(`${url}/#session-1`);
  const events = await reopened.evaluate(async ({ sessionId, after }) => {
    return await new Promise((resolve, reject) => {
      const received = [];
      const source = new EventSource(`/sessions/${encodeURIComponent(sessionId)}/updates?after=${after}`);
      const timer = setTimeout(() => {
        source.close();
        reject(new Error(`旧游标补发超时: ${received.join("\n")}`));
      }, 15_000);
      const finishIfComplete = () => {
        const text = received.join("\n");
        if (text.includes("后台执行完成") && text.includes('"status":"COMPLETED"')) {
          clearTimeout(timer);
          source.close();
          resolve(received);
        }
      };
      source.addEventListener("committed", (event) => {
        received.push(event.data);
        finishIfComplete();
      });
      source.addEventListener("error", () => {
        clearTimeout(timer);
        source.close();
        reject(new Error("旧游标订阅连接失败"));
      });
    });
  }, { sessionId: "session-1", after: cursor });
  expect(events.length).toBeGreaterThan(0);
  expect(events.join("\n")).toContain("后台执行完成");
  expect(events.join("\n")).toContain('"status":"COMPLETED"');
  await reopened.close();
});
