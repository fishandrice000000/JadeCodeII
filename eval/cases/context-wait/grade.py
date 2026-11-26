"""在隔离容器中运行被评代码，在主机侧核对隐藏断言。"""

import json
import os
import signal
import subprocess
import sys
import tempfile
import uuid
from contextlib import contextmanager
from pathlib import Path


IMAGE = "jadecodeii-context-wait:local"


@contextmanager
def submission_container(workspace, inputs):
    name = f"jadecodeii-context-grade-{uuid.uuid4().hex}"
    subprocess.run([
        "docker", "run", "--detach", "--rm", "--pull", "never", "--name", name,
        "--network", "none", "--read-only", "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges", "--user", f"{os.getuid()}:{os.getgid()}",
        "--tmpfs", "/tmp:rw,mode=1777", "--workdir", "/submission",
        "--mount", f"type=bind,src={workspace},dst=/submission,readonly",
        "--mount", f"type=bind,src={inputs},dst=/data",
        "--entrypoint", "/bin/sleep", IMAGE, "infinity",
    ], check=True, stdout=subprocess.DEVNULL, timeout=25)
    try:
        yield name
    finally:
        subprocess.run(["docker", "rm", "--force", name], check=True,
                       stdout=subprocess.DEVNULL, timeout=10)


class Program:
    def __init__(self, container, data):
        self.container = container
        self.data = data

    def path(self, path):
        return str(Path("/data") / path.relative_to(self.data))

    def json_file(self, name, value):
        path = self.data / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value, ensure_ascii=False), encoding="utf-8")
        return self.path(path)

    def call(self, *argv, exit_code=0, json_output=True):
        completed = subprocess.run(["docker", "exec", self.container, "python3", "-B", *argv],
                                   capture_output=True, text=True, errors="replace", timeout=20)
        if completed.returncode == 125:
            raise RuntimeError(completed.stderr[-800:])
        assert completed.returncode == exit_code, (
            f"退出码 {completed.returncode}，预期 {exit_code}。{completed.stderr[-800:]}")
        if exit_code or not json_output:
            return completed.stdout
        return json.loads(completed.stdout)


def run_checks(checks):
    results = []
    with tempfile.TemporaryDirectory(prefix="jadecodeii-context-grade-") as directory:
        root = Path(directory)
        with submission_container(Path.cwd(), root) as container:
            for index, (name, check) in enumerate(checks, start=1):
                data = root / str(index)
                data.mkdir()
                try:
                    check(Program(container, root), data)
                except (AssertionError, OSError, LookupError, TypeError, ValueError,
                        subprocess.TimeoutExpired) as failure:
                    results.append({"name": name, "passed": False, "detail": str(failure)[:1200]})
                else:
                    results.append({"name": name, "passed": True})
    print(json.dumps({"checks": results}, ensure_ascii=False), flush=True)
    return 0 if all(check["passed"] for check in results) else 1


def main():
    import backup_checks
    import config_checks
    import energy_checks

    suites = {"config": config_checks, "energy": energy_checks, "backup": backup_checks}
    checkpoint = os.environ.get("JADECODEII_BENCHMARK_CHECKPOINT", "final")
    return run_checks(suites[sys.argv[1]].checks(checkpoint))


def stop(_signum, _frame):
    raise SystemExit(143)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop)
    sys.exit(main())
