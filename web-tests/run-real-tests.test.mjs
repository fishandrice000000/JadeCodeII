import assert from "node:assert/strict";
import { promises as fs } from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { runSuite } from "./run-real-tests.mjs";

test("浏览器通过但 Docker 清理失败时返回非零并保留证据", async () => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "jadecodeii-cleanup-probe-"));
  const instances = [
    { name: "A", state: path.join(root, "a-state"), workspace: path.join(root, "a-workspace") },
    { name: "B", state: path.join(root, "b-state"), workspace: path.join(root, "b-workspace") },
  ];
  for (const instance of instances) {
    await fs.mkdir(instance.state, { recursive: true });
    await fs.writeFile(path.join(instance.state, "jadecodeii.db"), "probe-db");
    await fs.writeFile(path.join(instance.state, "service.log"), "probe-log");
  }
  const errors = [];
  let removed = false;
  try {
    const code = await runSuite({
      root,
      instances,
      prepare: async () => "probe-classpath",
      start: async (instance) => {
        instance.url = `http://127.0.0.1:${instance.name === "A" ? "41001" : "41002"}`;
        instance.logFile = path.join(instance.state, "service.log");
      },
      stop: async () => {},
      runBrowser: async () => 0,
      cleanup: async (instance) => {
        errors.push(`资源清理失败: ${instance.name} 容器 jcii-cleanup-failure-${instance.name}`);
        return 1;
      },
      removeRoot: async () => {
        removed = true;
      },
      logger: {
        log: () => {},
        error: (line) => errors.push(String(line)),
      },
    });

    assert.equal(code, 1, "浏览器通过但清理失败时必须返回非零");
    assert.equal(removed, false, "清理失败时不能删除临时目录");
    for (const instance of instances) {
      await fs.access(path.join(instance.state, "jadecodeii.db"));
      await fs.access(path.join(instance.state, "service.log"));
    }
    assert.ok(errors.some((line) => line.includes("jcii-cleanup-failure-A")),
      "错误信息应能定位失败的 Docker 资源");
    assert.ok(errors.some((line) => line.includes(root)),
      "错误信息应打印保留的证据目录");
  } finally {
    await fs.rm(root, { recursive: true, force: true });
  }
});
