import http from "node:http";
import { spawn } from "node:child_process";

// Pi's native HTTP client runs on loopback. Only the evaluation driver can
// forward model traffic from the Unix socket to the provider.
const server = http.createServer((request, response) => {
  const upstream = http.request({
    socketPath: "/broker/model.sock",
    path: request.url,
    method: request.method,
    headers: request.headers,
  }, (reply) => {
    response.writeHead(reply.statusCode, reply.headers);
    reply.pipe(response);
  });
  upstream.on("error", (error) => {
    if (response.headersSent) response.destroy(error);
    else {
      response.writeHead(502, { "content-type": "application/json" });
      response.end(JSON.stringify({ type: "error", error: {
        type: "api_error", message: "Local benchmark model broker unavailable",
      } }));
    }
  });
  response.on("close", () => upstream.destroy());
  request.pipe(upstream);
});

server.listen(8123, "127.0.0.1", () => {
  const pi = spawn(process.execPath, [
    "/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js",
    ...process.argv.slice(2),
  ], { stdio: "inherit" });
  pi.on("exit", (code) => {
    server.closeAllConnections();
    server.close(() => process.exit(code ?? 1));
  });
});
