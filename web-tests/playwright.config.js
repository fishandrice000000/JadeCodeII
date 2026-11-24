import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./tests",
  testIgnore: "real-service-*.spec.js",
  timeout: 30_000,
  expect: {
    timeout: 6_000,
  },
  fullyParallel: false,
  workers: 1,
  reporter: [["list"]],
  use: {
    baseURL: "http://127.0.0.1:34567",
    headless: true,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  webServer: {
    command: "bash scripts/run-web-fixture.sh 34567 34568",
    url: "http://127.0.0.1:34567/",
    reuseExistingServer: false,
    timeout: 120_000,
    cwd: "..",
  },
});
