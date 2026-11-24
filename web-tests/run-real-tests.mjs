import { spawn } from "node:child_process";
import { createWriteStream, promises as fs } from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const repository = path.resolve(here, "..");
const scriptFile = path.join(here, "fixtures", "real-service-script.json");

function createInstances(root) {
  return [
    { name: "A", state: path.join(root, "a-state"), workspace: path.join(root, "a-workspace") },
    { name: "B", state: path.join(root, "b-state"), workspace: path.join(root, "b-workspace") },
  ];
}

function run(command, args, options) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, options);
    child.on("error", reject);
    child.on("exit", (code) => resolve(code ?? 1));
  });
}

function waitForExit(child) {
  return new Promise((resolve) => child.on("exit", (code) => resolve(code ?? 1)));
}

async function buildClasspath() {
  const code = await run("mvn", ["-q", "-DskipTests", "test-compile", "dependency:build-classpath",
    "-Dmdep.outputFile=target/test-classpath.txt"], { cwd: repository, stdio: "inherit" });
  if (code !== 0) {
    throw new Error("Maven 测试类路径构建失败");
  }
  const dependencies = (await fs.readFile(path.join(repository, "target/test-classpath.txt"), "utf8")).trim();
  return `${path.join(repository, "target/classes")}:${path.join(repository, "target/test-classes")}:${dependencies}`;
}

async function startService(instance, classpath) {
  await fs.mkdir(instance.workspace, { recursive: true });
  await fs.mkdir(instance.state, { recursive: true });
  const configFile = path.join(instance.state, "service.json");
  const logFile = path.join(instance.state, "service.log");
  const config = {
    stateDirectory: instance.state,
    port: 0,
    model: { type: "scripted", scriptFile },
    defaultSandboxImage: "jadecodeii-sandbox:dev",
    workspaces: {
      [instance.workspace]: {
        image: "jadecodeii-sandbox:dev",
        cacheMounts: [],
        preapprovedShellCommands: [],
      },
    },
  };
  await fs.writeFile(configFile, JSON.stringify(config, null, 2));
  const log = createWriteStream(logFile);
  const child = spawn("java", ["-cp", classpath, "com.jadecode.app.LocalServiceMain", configFile],
    { cwd: repository, env: process.env });
  instance.logFile = logFile;
  instance.process = child;
  child.stdout.pipe(log);
  child.stderr.pipe(log);
  const url = await new Promise((resolve, reject) => {
    let output = "";
    const timer = setTimeout(() => reject(new Error(`服务 ${instance.name} 启动超时；日志 ${logFile}`)), 120_000);
    child.stdout.on("data", (chunk) => {
      output += chunk.toString();
      const match = output.match(/JADECODEII_SERVICE_URL=(http:\/\/[^\s]+)/);
      if (match) {
        clearTimeout(timer);
        resolve(match[1]);
      }
    });
    child.on("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`服务 ${instance.name} 提前退出，码 ${code}；日志 ${logFile}`));
    });
  });
  instance.url = url;
  return child;
}

async function stopService(instance) {
  if (!instance.process || instance.process.exitCode !== null) {
    return;
  }
  instance.process.kill("SIGTERM");
  const exited = await Promise.race([
    waitForExit(instance.process).then(() => true),
    new Promise((resolve) => setTimeout(() => resolve(false), 30_000)),
  ]);
  if (!exited) {
    instance.process.kill("SIGKILL");
    await waitForExit(instance.process);
  }
}

async function cleanupDatabase(instance, classpath) {
  const database = path.join(instance.state, "jadecodeii.db");
  return run("java", ["-cp", classpath, "com.jadecode.acceptance.RegisteredResourceCleanup", database],
    { cwd: repository, stdio: "inherit" });
}

async function runBrowserSpecs(instances) {
  const specs = [
    ["tests/real-service-a.spec.js", instances[0]],
    ["tests/real-service-b.spec.js", instances[1]],
  ];
  let failed = false;
  for (const [file, instance] of specs) {
    const code = await run("npx", ["playwright", "test", "-c", "playwright.real.config.js", file],
      { cwd: here, env: {
        ...process.env,
        JADECODEII_SERVICE_URL: instance.url,
        JADECODEII_REAL_WORKSPACE: instance.workspace,
      }, stdio: "inherit" });
    failed = failed || code !== 0;
  }
  return failed ? 1 : 0;
}

function evidenceLines(root, instances) {
  const lines = [`真实服务验收证据保留在 ${root}`];
  for (const instance of instances) {
    lines.push(`服务 ${instance.name}: url=${instance.url ?? "未启动"} `
      + `workspace=${instance.workspace} db=${path.join(instance.state, "jadecodeii.db")} `
      + `日志=${instance.logFile ?? path.join(instance.state, "service.log")}`);
  }
  return lines;
}

/**
 * 运行真实服务浏览器验收，并在服务退出后按 SQLite 登记清理 Docker 资源。
 * 浏览器用例与资源清理都成功时才删除临时目录；任一环节失败时保留 SQLite 和日志并返回非零。
 *
 * 依赖项可作为选项注入，供清理失败探针在不启动真实浏览器时验证收尾路径。
 *
 * @param {object} options 可选依赖和预创建资源
 * @returns {Promise<number>} 成功为 0，失败为 1
 */
export async function runSuite(options = {}) {
  const root = options.root ?? await fs.mkdtemp(path.join(os.tmpdir(), "jadecodeii-real-"));
  const instances = options.instances ?? createInstances(root);
  const prepare = options.prepare ?? buildClasspath;
  const start = options.start ?? startService;
  const stop = options.stop ?? stopService;
  const cleanup = options.cleanup ?? cleanupDatabase;
  const runBrowser = options.runBrowser ?? runBrowserSpecs;
  const removeRoot = options.removeRoot ?? ((target) => fs.rm(target, { recursive: true, force: true }));
  const logger = options.logger ?? console;

  let classpath;
  let failed = false;
  try {
    classpath = await prepare();
    for (const instance of instances) {
      await start(instance, classpath);
    }
    if (instances[0].url === instances[1].url
        || instances[0].workspace === instances[1].workspace
        || instances[0].state === instances[1].state) {
      throw new Error("两个真实服务用例的资源目录或端口未隔离");
    }
    logger.log(`真实服务 A: ${instances[0].url} workspace=${instances[0].workspace}`);
    logger.log(`真实服务 B: ${instances[1].url} workspace=${instances[1].workspace}`);
    const browserCode = await runBrowser(instances);
    failed = failed || browserCode !== 0;
  } catch (error) {
    failed = true;
    logger.error(error instanceof Error ? error.message : String(error));
  }

  let allStopped = true;
  for (const instance of instances) {
    try {
      await stop(instance);
    } catch (error) {
      allStopped = false;
      failed = true;
      logger.error(`服务 ${instance.name} 停止失败: ${error instanceof Error ? error.message : String(error)}`);
    }
  }

  if (allStopped && classpath) {
    for (const instance of instances) {
      try {
        const cleanupCode = await cleanup(instance, classpath);
        if (cleanupCode !== 0) {
          failed = true;
          logger.error(`服务 ${instance.name} 资源清理失败，退出码 ${cleanupCode}`);
        }
      } catch (error) {
        failed = true;
        logger.error(`服务 ${instance.name} 资源清理异常: ${error instanceof Error ? error.message : String(error)}`);
      }
    }
  } else if (!allStopped) {
    failed = true;
    logger.error("服务未全部确认退出，跳过 Docker 资源清理并保留证据");
  }

  if (failed) {
    for (const line of evidenceLines(root, instances)) {
      logger.error(line);
    }
    return 1;
  }

  try {
    await removeRoot(root);
  } catch (error) {
    logger.error(`真实服务验收通过，但删除临时目录失败: ${error instanceof Error ? error.message : String(error)}`);
    for (const line of evidenceLines(root, instances)) {
      logger.error(line);
    }
    return 1;
  }
  logger.log(`真实服务验收和资源清理通过，已删除 ${root}`);
  return 0;
}

const invokedPath = process.argv[1] ? path.resolve(process.argv[1]) : "";
if (invokedPath === fileURLToPath(import.meta.url)) {
  try {
    process.exitCode = await runSuite();
  } catch (error) {
    console.error(error instanceof Error ? error.stack : String(error));
    process.exitCode = 1;
  }
}
