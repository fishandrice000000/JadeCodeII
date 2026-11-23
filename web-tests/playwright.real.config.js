import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./tests",
  testMatch: "real-service.spec.js",
  timeout: 120_000,
  expect: {
    timeout: 20_000,
  },
  fullyParallel: false,
  workers: 1,
  reporter: [["list"]],
  use: {
    baseURL: "http://127.0.0.1:34570",
    headless: true,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  webServer: {
    command: "bash scripts/run-real-service.sh",
    url: "http://127.0.0.1:34570/",
    reuseExistingServer: false,
    timeout: 240_000,
    cwd: "..",
  },
});
