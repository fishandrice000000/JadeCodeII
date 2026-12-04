import { expect, test } from "@playwright/test";

test.describe.configure({ mode: "serial" });

const control = "http://127.0.0.1:34568";

test("工作台按快照、补发和固定数据展示状态", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接");

  const headers = page.locator('[data-testid="run-header"]');
  await expect(headers).toHaveCount(3);
  await expect(headers.nth(0)).toContainText("run 1");
  await expect(headers.nth(0)).toContainText("完成");
  await expect(headers.nth(1)).toContainText("run 2");
  await expect(headers.nth(1)).toContainText("中止");
  await expect(headers.nth(2)).toContainText("run 3");
  await expect(headers.nth(2)).toContainText("进行中");
  await expect(headers.nth(2)).toContainText("等待授权决定");

  await expect(page.locator('[data-testid="message"][data-unprocessed="true"]')
    .filter({ hasText: "再补一个测试" })).toBeVisible();
  await expect(page.locator('[data-testid="history"]')).toContainText("快照之后补发的提交");

  const approval = page.locator('[data-testid="approval-card"]');
  await expect(approval).toBeVisible();
  await expect(approval).toContainText("shell");
  await expect(page.locator('[data-testid="approval-command"]')).toHaveText("make test");

  const reports = page.locator('[data-testid="report"]');
  await expect(reports).toHaveCount(1);
  await expect(reports.first()).toContainText("未通过");
  await expect(reports.first()).toContainText("测试失败");

  const task = page.locator('[data-testid="task-panel"]');
  await expect(task).toContainText("接入支付");
  await expect(task).toContainText("不修改支付网关协议");
  await expect(task).toContainText("接口约定");
  await expect(task).toContainText("版本 v2");
  await expect(task).toContainText("内容版本 v2");
  await expect(task).toContainText("选择历史版本只读查看");
});

test("详情按钮可收起和展开右侧面板", async ({ page }) => {
  await page.goto("/");
  const inspector = page.locator("#inspector");
  const toggle = page.locator('[data-testid="toggle-inspector"]');
  await expect(inspector).toBeVisible();
  await expect(toggle).toHaveText("收起详情");
  await toggle.click();
  await expect(inspector).toBeHidden();
  await expect(toggle).toHaveText("详情");
  await toggle.click();
  await expect(inspector).toBeVisible();
  await expect(toggle).toHaveText("收起详情");
});

test("SSE 断开后重新读取快照且不重复补发", async ({ page, request }) => {
  await page.goto("/");
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(page.locator('[data-testid="history"]')).toContainText("快照之后补发的提交");
  await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接");

  await request.post(`${control}/close-sse`);
  await expect(page.locator('[data-testid="connection-state"]')).toHaveText("重连中", {
    timeout: 5_000,
  });
  await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接", {
    timeout: 15_000,
  });
  await expect(page.locator('[data-testid="history"]')).toContainText("快照之后补发的提交");
  await expect(page.getByText("快照之后补发的提交")).toHaveCount(1);
});

test("切换 Session 后丢弃迟到的旧快照", async ({ page, request }) => {
  await request.post(`${control}/gate-snapshot`);
  try {
    await page.goto("/");
    await page.locator('[data-session-id="session-3"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-3");
    await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接");
    await request.post(`${control}/release-snapshot`);
    await page.waitForTimeout(400);
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-3");
    await expect(page.locator('[data-testid="history"]')).toContainText("等待执行");
    await expect(page.locator('[data-testid="history"]')).not.toContainText("完成支付回调测试");
    await expect(page.locator('[data-testid="run-status"]')).toContainText("排队");
  } finally {
    await request.post(`${control}/release-snapshot`);
  }
});

test("重连发出的旧快照不覆盖当前 Session", async ({ page, request }) => {
  await page.goto("/");
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接");
  await request.post(`${control}/gate-snapshot`);
  try {
    await request.post(`${control}/close-sse`);
    await expect(page.locator('[data-testid="connection-state"]')).toHaveText("重连中", {
      timeout: 5_000,
    });
    await page.waitForTimeout(1_400);
    await page.locator('[data-session-id="session-3"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-3");
    await expect(page.locator('[data-testid="connection-state"]')).toHaveText("已连接");
    await request.post(`${control}/release-snapshot`);
    await page.waitForTimeout(400);
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-3");
    await expect(page.locator('[data-testid="history"]')).toContainText("等待执行");
  } finally {
    await request.post(`${control}/release-snapshot`);
  }
});

test("空闲 Session 切换 YOLO，Task 历史版本和编辑立即生效", async ({ page }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
  await page.locator('[data-testid="mode-toggle"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");

  await page.locator('[data-session-id="session-1"]').click();
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("接入支付");
  const versionSelect = page.locator('[data-testid="task-version-select"]');
  const historicalBadge = page.locator('[data-testid="task-panel"] .badge')
    .filter({ hasText: "历史版本" });
  const versionMemory = page.locator('.task-section').filter({
    has: page.getByRole("heading", { name: "语义记忆", exact: true }),
  });
  await versionSelect.selectOption("1");
  await expect(historicalBadge).toHaveCount(1);
  await expect(versionMemory).not.toContainText("核对公共接口时读");
  await versionSelect.selectOption("2");
  await expect(historicalBadge).toHaveCount(0);
  await expect(versionMemory).toContainText("核对公共接口时读");

  await page.locator('[data-testid="task-edit"]').click();
  await page.locator('[data-testid="task-goal-input"]').fill("接入支付（更新）");
  await page.locator('[data-testid="task-constraints-input"]').fill("不修改支付网关协议\n补充回归测试");
  await page.locator('[data-testid="save-task-edit"]').click();
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("接入支付（更新）");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("补充回归测试");
  await expect(page.locator('[data-testid="task-panel"]')).toContainText("v3");
  await expect(page.locator('[data-testid="task-changes"]')).toContainText("用户更新共享目标与约束");
});

test("发送消息时预览被新尝试替换并接替为正式回复", async ({ page }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
  await page.locator('[data-testid="composer-input"]').fill("执行测试");
  await page.locator('[data-testid="send-message"]').click();

  await expect(page.locator('[data-testid="preview"]')).toContainText("第二次尝试", {
    timeout: 5_000,
  });
  await expect(page.locator('[data-testid="history"]')).toContainText("第二次尝试完成", {
    timeout: 8_000,
  });
  await expect(page.locator('[data-testid="history"]')).toContainText("read_file", {
    timeout: 8_000,
  });
  await expect(page.locator('[data-testid="history"]')).toContainText("README.md 内容", {
    timeout: 8_000,
  });
  await expect(page.locator('[data-testid="history"]')).toContainText("第二次尝试完成");
  await expect(page.locator('[data-testid="preview"]')).toHaveCount(0);
  await expect(page.locator('[data-testid="run-status"]')).toContainText("完成");
});

test("发送新消息后跟随 202 回执的 run", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  await expect(page.locator('[data-testid="run-id"]')).toHaveText("run-session-2-1");
  const messageUrl = "/sessions/session-2/messages";

  let response = page.waitForResponse((candidate) => candidate.url().includes(messageUrl)
    && candidate.request().method() === "POST");
  await page.locator('[data-testid="composer-input"]').fill("第二次执行");
  await page.locator('[data-testid="send-message"]').click();
  let receipt = await (await response).json();
  await expect(page.locator('[data-testid="run-id"]')).toHaveText(receipt.runId);
  await expect(page.locator('[data-testid="run-status"]')).toContainText("完成", {
    timeout: 8_000,
  });

  await request.post(`${control}/defer-message-commit`);
  response = page.waitForResponse((candidate) => candidate.url().includes(messageUrl)
    && candidate.request().method() === "POST");
  await page.locator('[data-testid="composer-input"]').fill("第三次执行");
  await page.locator('[data-testid="send-message"]').click();
  receipt = await (await response).json();
  await expect(page.locator('[data-testid="run-id"]')).not.toHaveText(receipt.runId);
  await expect(page.locator('[data-testid="run-id"]')).toHaveText(receipt.runId, {
    timeout: 5_000,
  });
  await expect(page.locator('[data-testid="run-status"]')).toContainText("完成", {
    timeout: 8_000,
  });
});

test("消息正文保留缩进和换行", async ({ page }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  const body = "    return value\n\t// 保留缩进";
  const response = page.waitForResponse((candidate) =>
    candidate.url().includes("/sessions/session-2/messages")
      && candidate.request().method() === "POST");
  await page.locator('[data-testid="composer-input"]').fill(body);
  await page.locator('[data-testid="send-message"]').click();
  await response;
  const message = page.locator('[data-testid="message-body"]')
    .filter({ hasText: "return value" }).last();
  await expect(message).toBeVisible();
  await expect.poll(() => message.evaluate((node) => node.textContent)).toBe(body);
});

test("批准原调用并取消进行中的 run", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
  const root = page.getByRole("combobox", { name: "允许读取的目录" });
  const scope = page.getByRole("combobox", { name: "授权期限" });
  await expect(root).toHaveValue("DIRECTORY");
  await expect(scope).toHaveValue("ONCE");
  await root.selectOption("WORKTREE");
  await scope.selectOption("TASK");
  await page.locator('[data-testid="approve-tool"]').click();
  await expect(page.locator('[data-testid="approval-card"]')).toHaveCount(0);

  await page.getByTestId("task-refresh").click();
  await expect(page.getByText("/repos/platform", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "撤销", exact: true }).click();
  await expect(page.getByText("/repos/platform", { exact: true })).toHaveCount(0);
  page.once("dialog", (dialog) => dialog.accept());
  await page.locator('[data-testid="abort-run"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("中止", {
    timeout: 8_000,
  });
  await expect(page.locator('[data-testid="run-reason"]')).toContainText("用户取消");
});

test("创建 Session 时选择已有 Task 或新建 Task", async ({ page }) => {
  await page.goto("/");
  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="workspace-input"]').fill("/work/new-existing");
  await page.locator('[data-testid="existing-task-select"]').selectOption("task-1");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-4", {
    timeout: 8_000,
  });

  await page.locator('[data-testid="new-session"]').click();
  await page.locator('[data-testid="task-source-new"]').check();
  await page.locator('[data-testid="workspace-input"]').fill("/work/new-task");
  await page.locator('[data-testid="new-task-goal"]').fill("新的共享目标");
  await page.locator('[data-testid="new-task-constraints"]').fill("约束一");
  await page.locator('[data-testid="create-session"]').click();
  await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-5", {
    timeout: 8_000,
  });
});

test("排队状态和忙碌 Session 的模式切换限制", async ({ page }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-3"]').click();
  await expect(page.locator('[data-testid="run-status"]')).toContainText("排队");
  await expect(page.locator('[data-testid="run-reason"]')).toContainText("等待 Workspace");
  await expect(page.locator('[data-testid="mode-toggle"]')).toBeDisabled();

  await page.locator('[data-session-id="session-2"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toBeEnabled();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
});

test("迟到的模式成功回执不覆盖当前 Session", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  if ((await page.locator('[data-testid="mode-toggle"]').textContent()).includes("普通")) {
    await page.locator('[data-testid="mode-toggle"]').click();
  }
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");

  await page.locator('[data-session-id="session-1"]').click();
  if ((await page.locator('[data-testid="mode-toggle"]').textContent()).includes("普通")) {
    await page.locator('[data-testid="mode-toggle"]').click();
  }
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");

  await request.post(`${control}/gate-mode?session=session-1`);
  try {
    const sent = page.waitForRequest((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.method() === "PUT");
    await page.locator('[data-testid="mode-toggle"]').click();
    await sent;
    await page.locator('[data-session-id="session-2"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-2");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
    await request.post(`${control}/release-mode`);
    await page.waitForTimeout(300);
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-2");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
    const server = await (await request.get("/sessions/session-2")).json();
    expect(server.mode).toBe("YOLO");
  } finally {
    await request.post(`${control}/release-mode`);
  }
});

test("迟到的 409 详情刷新不覆盖当前 Session", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
  await request.post(`${control}/conflict-next-mode`);
  await request.post(`${control}/gate-details?session=session-2`);
  try {
    const conflict = page.waitForResponse((candidate) =>
      candidate.url().includes("/sessions/session-2/mode") && candidate.status() === 409);
    const details = page.waitForRequest((candidate) =>
      candidate.url().endsWith("/sessions/session-2") && candidate.method() === "GET");
    await page.locator('[data-testid="mode-toggle"]').click();
    await conflict;
    await details;
    await page.locator('[data-session-id="session-1"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
    await request.post(`${control}/release-details`);
    await page.waitForTimeout(300);
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
    const server = await (await request.get("/sessions/session-2")).json();
    expect(server.mode).toBe("YOLO");
  } finally {
    await request.post(`${control}/release-details`);
  }
});

test("旧消息回执不清空返回会话后输入的新草稿", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  const oldBody = "旧消息回执";
  await request.post(`${control}/gate-message-response`);
  const response = page.waitForResponse((candidate) =>
    candidate.url().includes("/sessions/session-2/messages")
      && candidate.request().method() === "POST");
  try {
    const sent = page.waitForRequest((candidate) =>
      candidate.url().includes("/sessions/session-2/messages")
        && candidate.method() === "POST");
    await page.locator('[data-testid="composer-input"]').fill(oldBody);
    await page.locator('[data-testid="send-message"]').click();
    await sent;
    await page.locator('[data-session-id="session-3"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-3");
    await page.locator('[data-session-id="session-2"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-2");
    await page.locator('[data-testid="composer-input"]').fill("新的草稿");
    await request.post(`${control}/release-message-response`);
    await response;
    await page.waitForTimeout(300);
    await expect(page.locator('[data-testid="composer-input"]')).toHaveValue("新的草稿");
    await expect(page.locator('[data-testid="history"]')).toContainText(oldBody);
  } finally {
    await request.post(`${control}/release-message-response`);
  }
});

test("晚到 202 不覆盖用户手动选中的历史 run", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-2"]').click();
  const headers = page.locator('[data-testid="run-header"]');
  await expect(headers.first()).toBeVisible();
  const historicalId = await headers.first().getAttribute("data-run-id");
  await request.post(`${control}/gate-message-response`);
  const response = page.waitForResponse((candidate) =>
    candidate.url().includes("/sessions/session-2/messages")
      && candidate.request().method() === "POST");
  try {
    const sent = page.waitForRequest((candidate) =>
      candidate.url().includes("/sessions/session-2/messages")
        && candidate.method() === "POST");
    await page.locator('[data-testid="composer-input"]').fill("晚到跟随");
    await page.locator('[data-testid="send-message"]').click();
    await sent;
    await expect(page.locator('[data-testid="history"]')).toContainText("晚到跟随");
    await headers.first().click();
    await expect(page.locator('[data-testid="run-id"]')).toHaveText(historicalId);
    await request.post(`${control}/release-message-response`);
    await response;
    await page.waitForTimeout(300);
    await expect(page.locator('[data-testid="run-id"]')).toHaveText(historicalId);
    await expect(page.locator('[data-testid="history"]')).toContainText("晚到跟随");
  } finally {
    await request.post(`${control}/release-message-response`);
  }
});

test("同一 Session 连续切换只允许一条在途请求", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-1"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
  let putCount = 0;
  const countPut = (candidate) => {
    if (candidate.url().includes("/sessions/session-1/mode")
      && candidate.method() === "PUT") {
      putCount += 1;
    }
  };
  page.on("request", countPut);
  await request.post(`${control}/gate-mode?session=session-1`);
  try {
    const sent = page.waitForRequest((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.method() === "PUT");
    const response = page.waitForResponse((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.status() === 200);
    await page.locator('[data-testid="mode-toggle"]').click();
    await sent;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("切换中…");
    await expect(page.locator('[data-testid="mode-toggle"]')).toBeDisabled();
    await page.locator('[data-testid="mode-toggle"]').dispatchEvent("click");
    await page.waitForTimeout(200);
    expect(putCount).toBe(1);

    await request.post(`${control}/release-mode`);
    await response;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
    await expect(page.locator('[data-testid="mode-toggle"]')).toBeEnabled();

    const reverse = page.waitForResponse((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.status() === 200);
    await page.locator('[data-testid="mode-toggle"]').click();
    await reverse;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
    const server = await (await request.get("/sessions/session-1")).json();
    expect(server.mode).toBe("NORMAL");
  } finally {
    page.off("request", countPut);
    await request.post(`${control}/release-mode`);
  }
});

test("模式请求写入前切走再返回会重新读取服务端模式", async ({ page, request }) => {
  await page.goto("/");
  await page.locator('[data-session-id="session-1"]').click();
  await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");
  await request.post(`${control}/hold-mode?session=session-1`);
  try {
    const sent = page.waitForRequest((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.method() === "PUT");
    const response = page.waitForResponse((candidate) =>
      candidate.url().includes("/sessions/session-1/mode")
        && candidate.status() === 200);
    await page.locator('[data-testid="mode-toggle"]').click();
    await sent;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("切换中…");
    await expect(page.locator('[data-testid="mode-toggle"]')).toBeDisabled();

    await page.locator('[data-session-id="session-2"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-2");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO");
    await expect(page.locator('[data-testid="mode-toggle"]')).toBeEnabled();

    const bResponse = page.waitForResponse((candidate) =>
      candidate.url().includes("/sessions/session-2/mode")
        && candidate.status() === 200);
    await page.locator('[data-testid="mode-toggle"]').click();
    await bResponse;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：普通");

    await page.locator('[data-session-id="session-1"]').click();
    await expect(page.locator('[data-testid="session-title"]')).toHaveText("session-1");
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("切换中…");
    await expect(page.locator('[data-testid="mode-toggle"]')).toBeDisabled();

    await request.post(`${control}/release-mode`);
    await response;
    await expect(page.locator('[data-testid="mode-toggle"]')).toHaveText("模式：YOLO", {
      timeout: 5_000,
    });
    const serverA = await (await request.get("/sessions/session-1")).json();
    const serverB = await (await request.get("/sessions/session-2")).json();
    expect(serverA.mode).toBe("YOLO");
    expect(serverB.mode).toBe("NORMAL");
  } finally {
    await request.post(`${control}/release-mode`);
  }
});
