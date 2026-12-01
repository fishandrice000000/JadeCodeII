import { expect, test } from "@playwright/test";

const url = process.env.JADECODEII_SERVICE_URL;
const workspace = process.env.JADECODEII_REAL_WORKSPACE;

test("真实服务 A 创建编辑 Task 并完成审批与历史读取", async ({ page }) => {
  test.skip(!url || !workspace, "缺少真实服务 A 地址");
  await page.addInitScript(() => {
    const NativeSource = window.EventSource;
    window.EventSource = class extends NativeSource {
      constructor(...args) {
        super(...args);
        window.testSessionEvents = this;
      }
    };
  });
  await page.goto(`${url}/`);
  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="workspace-input"]').fill(workspace);
  await page.locator('[data-testid="task-source-new"]').check();
  await page.locator('[data-testid="new-task-goal"]').fill("真实服务 A 目标");
  await page.locator('[data-testid="new-task-constraints"]').fill("保持可恢复");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("真实服务 A 目标");

  await page.locator('[data-testid="task-edit"]').click();
  await page.locator('[data-testid="task-goal-input"]').fill("真实服务 A 目标（更新）");
  await page.locator('[data-testid="task-constraints-input"]').fill("保持可恢复\n补充页面回归");
  await page.locator('[data-testid="save-task-edit"]').click();
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("真实服务 A 目标（更新）");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("v2");

  await page.locator('[data-testid="composer-input"]').fill("/goal 执行审批测试并说明命令输出");
  await page.locator('[data-testid="send-message"]').click();
  await expect(page.locator('[data-testid="approval-card"]')).toBeVisible();
  await expect(page.locator('[data-testid="approval-command"]')).toHaveText("echo approved");
  await page.locator('[data-testid="approve-tool"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("完成", { timeout: 30_000 });
  await expect(page.locator('[data-testid="history"]')).toContainText("已完成审批测试");
  await expect(page.locator('[data-testid="history"]')).toContainText("approved");

  async function checkVerificationHistory() {
    const history = page.getByTestId("history");
    await expect(history.getByTestId("verification-requested")).toHaveCount(2);
    await expect(history.getByTestId("verification-result")).toHaveCount(2);
    for (const [turn, outcome] of [[2, "验收未通过"], [3, "验收通过"]]) {
      const candidate = history.locator(`[data-request-id="mr-run-1-t${turn}"]`);
      const sent = candidate.locator("+ [data-testid=verification-requested]");
      await expect(sent).toHaveAttribute("data-verification-id", `verification-reply-run-1-t${turn}`);
      await expect(sent).toContainText("执行审批测试并说明命令输出");
      await expect(sent.locator("+ [data-testid=verification-result]")).toContainText(outcome);
    }
  }

  await checkVerificationHistory();
  const reconnectedSnapshot = page.waitForResponse(response =>
    response.url().includes("/sessions/session-1/snapshot") && response.ok());
  await page.evaluate(() => window.testSessionEvents.dispatchEvent(new Event("error")));
  await reconnectedSnapshot;
  await expect(page.getByTestId("connection-state")).toHaveText("已连接");
  await checkVerificationHistory();
  await page.reload();
  await checkVerificationHistory();
});
