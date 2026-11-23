import { expect, test } from "@playwright/test";

test.describe.configure({ mode: "serial" });

const workspace = "/tmp/jadecodeii-playwright-workspace";

test("真实服务完成 Task 创建编辑、审批、取消和断线续接", async ({ page, context, request }) => {
  await page.goto("/");
  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="workspace-input"]').fill(workspace);
  await page.locator('[data-testid="task-source-new"]').check();
  await page.locator('[data-testid="new-task-goal"]').fill("真实服务目标");
  await page.locator('[data-testid="new-task-constraints"]').fill("保持可恢复");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("真实服务目标");

  await page.locator('[data-testid="task-edit"]').click();
  await page.locator('[data-testid="task-goal-input"]').fill("真实服务目标（更新）");
  await page.locator('[data-testid="task-constraints-input"]').fill("保持可恢复\n补充页面回归");
  await page.locator('[data-testid="save-task-edit"]').click();
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("真实服务目标（更新）");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("补充页面回归");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("v2");

  await page.locator('[data-testid="composer-input"]').fill("执行审批测试");
  await page.locator('[data-testid="send-message"]').click();
  await expect(page.locator('[data-testid="approval-card"]')).toBeVisible();
  await expect(page.locator('[data-testid="approval-command"]')).toHaveText("echo approved");
  await page.locator('[data-testid="approve-tool"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("完成", { timeout: 30_000 });
  await expect(page.locator('[data-testid="history"]')).toContainText("已完成审批测试");
  await expect(page.locator('[data-testid="history"]')).toContainText("approved");

  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="workspace-input"]').fill(workspace);
  await page.locator('[data-testid="existing-task-select"]').selectOption("task-1");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-2");
  await page.locator('[data-testid="mode-toggle"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
  await page.locator('[data-testid="composer-input"]').fill("请取消这次执行");
  await page.locator('[data-testid="send-message"]').click();
  await expect(page.locator('[data-testid="abort-run"]')).toBeVisible();
  page.once("dialog", (dialog) => dialog.accept());
  await page.locator('[data-testid="abort-run"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("中止", { timeout: 30_000 });
  await expect(page.locator('[data-testid="run-reason"]')).toContainText("用户取消");

  await page.locator('[data-session-id="session-1"]').click();
  await page.locator('[data-testid="mode-toggle"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
  const response = page.waitForResponse((candidate) =>
    candidate.url().includes("/sessions/session-1/messages")
      && candidate.request().method() === "POST");
  await page.locator('[data-testid="composer-input"]').fill("关闭页面后继续执行");
  await page.locator('[data-testid="send-message"]').click();
  const receipt = await (await response).json();
  await expect.poll(async () => {
    const run = await (await request.get(`/runs/${receipt.runId}`)).json();
    return run.status;
  }, { timeout: 20_000 }).toBe("RUNNING");
  await page.close();
  await new Promise((resolve) => setTimeout(resolve, 2_000));

  const reopened = await context.newPage();
  await reopened.goto("/#session-1");
  await expect(reopened.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(reopened.locator('[data-testid="run-status"]')).toContainText("完成", { timeout: 30_000 });
  await expect(reopened.locator('[data-testid="history"]')).toContainText("后台执行完成");
  await reopened.close();
});
