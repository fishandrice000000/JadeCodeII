import { spawn } from "node:child_process";
import { createWriteStream, promises as fs } from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const repository = path.resolve(here, "..");
const root = await fs.mkdtemp(path.join(os.tmpdir(), "jadecodeii-real-"));
const scriptFile = path.join(here, "fixtures", "real-service-script.json");
const instances = [
  { name: "A", state: path.join(root, "a-state"), workspace: path.join(root, "a-workspace") },
  { name: "B", state: path.join(root, "b-state"), workspace: path.join(root, "b-workspace") },
];
const services = [];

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
  instance.process = child;
  instance.logFile = logFile;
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
  await run("java", ["-cp", classpath, "com.jadecode.acceptance.RegisteredResourceCleanup", database],
    { cwd: repository, stdio: "inherit" });
}

let failed = false;
let classpath;
try {
  classpath = await buildClasspath();
  for (const instance of instances) {
    services.push(await startService(instance, classpath));
  }
  if (instances[0].url === instances[1].url
      || instances[0].workspace === instances[1].workspace
      || instances[0].state === instances[1].state) {
    throw new Error("两个真实服务用例的资源目录或端口未隔离");
  }
  console.log(`真实服务 A: ${instances[0].url} workspace=${instances[0].workspace}`);
  console.log(`真实服务 B: ${instances[1].url} workspace=${instances[1].workspace}`);
  const specs = [
    ["tests/real-service-a.spec.js", instances[0]],
    ["tests/real-service-b.spec.js", instances[1]],
  ];
  for (const [file, instance] of specs) {
    const code = await run("npx", ["playwright", "test", "-c", "playwright.real.config.js", file],
      { cwd: here, env: {
        ...process.env,
        JADECODEII_SERVICE_URL: instance.url,
        JADECODEII_REAL_WORKSPACE: instance.workspace,
      }, stdio: "inherit" });
    failed = failed || code !== 0;
  }
  await Promise.all(instances.map((instance) => stopService(instance)));
  await Promise.all(instances.map((instance) => cleanupDatabase(instance, classpath)));
  if (failed) {
    console.error(`真实服务验收失败，证据保留在 ${root}`);
    for (const instance of instances) {
      console.error(`服务 ${instance.name}: ${instance.url} 工作区 ${instance.workspace} 日志 ${instance.logFile}`);
    }
  } else {
    await fs.rm(root, { recursive: true, force: true });
  }
  process.exitCode = failed ? 1 : 0;
} catch (error) {
  failed = true;
  console.error(error instanceof Error ? error.message : String(error));
  console.error(`真实服务验收未完成，证据保留在 ${root}`);
  await Promise.all(instances.map((instance) => stopService(instance).catch(() => {})));
  if (classpath) {
    await Promise.all(instances.map((instance) => cleanupDatabase(instance, classpath).catch(() => {})));
  }
  process.exitCode = 1;
}
