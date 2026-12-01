#!/usr/bin/env python3
"""运行固定的上游测试。候选 CLI 只在容器内访问当前用例的输入和输出。"""

import argparse
import csv
import io
import os
import shlex
import signal
import stat
import subprocess
import sys
import tempfile
import uuid
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

from prepare import bench, contents_digest


STAGES = {"5": (1, 32), "11": (2, 18), "15": (3, 18), "final": (4, 21)}
DATABASE_STAGES = {"4": (1, 39), "8": (2, 23), "12": (3, 25), "16": (4, 30), "final": (5, 20)}
CONTAINER_LABEL = "jadecodeii.scb-grader"


def bind(source, target, *, read_only=False):
    fields = ["type=bind", f"src={source}", f"dst={target}"]
    if read_only:
        fields.append("readonly")
    buffer = io.StringIO()
    csv.writer(buffer).writerow(fields)
    return buffer.getvalue().removesuffix("\r\n")


def input_directory(base, arguments):
    directories = set()
    for argument in arguments:
        path = Path(argument)
        if path.is_absolute() and path.is_relative_to(base):
            parts = path.relative_to(base).parts
            if parts:
                directories.add(base / parts[0])
    if not directories:
        return None
    directory, = directories
    if not directory.is_dir() or directory.is_symlink():
        raise ValueError(f"用例临时目录无法挂载: {directory}")
    return directory


def remove_unsafe_outputs(directory):
    """主机测试回读前，移除候选程序留下的链接或特殊文件。"""
    for root, subdirectories, files in os.walk(directory):
        for name in subdirectories + files:
            path = Path(root) / name
            mode = path.lstat().st_mode
            if not (stat.S_ISDIR(mode) or stat.S_ISREG(mode)):
                path.unlink()


def invoke_candidate(arguments):
    env = os.environ
    static = env["SCB_STATIC_FILES"]
    base = Path(env["SCB_PYTEST_TEMP"])
    label = env["SCB_GRADER_ID"]
    name = f"scb-{label}-{uuid.uuid4().hex[:12]}"
    infrastructure_log = Path(env["SCB_INFRA_LOG"])
    try:
        case = input_directory(base, arguments)
        command = [
            "docker", "run", "--rm", "--pull=never", "--name", name, "--label", f"{CONTAINER_LABEL}={label}",
            "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--user", f"{os.getuid()}:{os.getgid()}", "--tmpfs", "/tmp:rw,mode=1777",
            "--mount", bind(env["SCB_WORKSPACE"], "/submission", read_only=True),
            "--workdir", str(case or "/tmp"),
        ]
        if static:
            command += ["--mount", bind(Path(static).resolve(strict=True), static, read_only=True)]
        if case is not None:
            command += ["--mount", bind(case, case)]
        command += ["--entrypoint", "python3", env["SCB_IMAGE"], "-B", "/submission/" + env["SCB_ENTRY_FILE"], *arguments]
        try:
            run = subprocess.run(command, capture_output=True, timeout=20)
        except subprocess.TimeoutExpired:
            subprocess.run(["docker", "rm", "--force", name], capture_output=True, timeout=5)
            print("候选 CLI 超过 20 秒", file=sys.stderr)
            return 124
        finally:
            if case is not None:
                remove_unsafe_outputs(case)
        sys.stdout.buffer.write(run.stdout)
        sys.stderr.buffer.write(run.stderr)
        if run.returncode == 125 and run.stderr.startswith(b"docker:"):
            raise RuntimeError(run.stderr.decode(errors="replace"))
        return run.returncode if run.returncode >= 0 else 128 - run.returncode
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        with infrastructure_log.open("a", encoding="utf-8") as log:
            print(error, file=log)
        return 125


def cleanup_containers(label):
    result = subprocess.run(["docker", "ps", "-aq", "--filter", f"label={CONTAINER_LABEL}={label}"],
                            capture_output=True, text=True, check=True, timeout=15)
    if ids := result.stdout.split():
        subprocess.run(["docker", "rm", "--force", *ids], capture_output=True, check=True, timeout=15)


class PytestResults:
    def __init__(self):
        self.cases = {}

    def pytest_collection_finish(self, session):
        self.cases.update(dict.fromkeys((item.nodeid for item in session.items), "notRun"))

    def pytest_runtest_logreport(self, report):
        if report.when != "call" and report.failed:
            self.cases[report.nodeid] = "errors"
        elif report.skipped:
            self.cases[report.nodeid] = "skipped"
        elif report.when == "call":
            self.cases[report.nodeid] = "passed" if report.passed else "failed"


def run_grade(problem, image, expected_digest, artifacts, workspace, checkpoint, patch_digest, *, problem_name="file_backup"):
    if problem_name == "database_migration":
        number, expected = DATABASE_STAGES[checkpoint]
        entry_file, directories, static = "migration_tool.py", ("tests",), None
    else:
        number, expected = STAGES[checkpoint]
        entry_file, directories, static = "backup_scheduler.py", ("tests", "files"), problem / "tests/assets/files"
    suite = f"checkpoint_{number}"
    artifacts.mkdir(mode=0o700, parents=True)
    summary = {"checkpoint": suite, "expected": expected, "patchSha256": patch_digest,
               "imageId": image, "pytestExitCode": None, "status": "ERROR"}
    results = PytestResults()
    infra = artifacts / "infrastructure.log"
    with (artifacts / "pytest.log").open("w", encoding="utf-8") as log, redirect_stdout(log), redirect_stderr(log):
        try:
            if contents_digest(problem, directories) != expected_digest:
                raise ValueError("固定测试或静态资源的摘要不符")
            if static is not None and static.resolve(strict=True) != problem / "files":
                raise ValueError("上游静态资源路径映射不符")
            subprocess.run(["docker", "image", "inspect", image], check=True, stdout=subprocess.DEVNULL,
                           stderr=log, timeout=15)
            os.environ["PYTEST_DISABLE_PLUGIN_AUTOLOAD"] = "1"
            os.environ.pop("PYTEST_ADDOPTS", None)
            sys.dont_write_bytecode = True
            import pytest

            summary["pytestVersion"] = pytest.__version__
            label = uuid.uuid4().hex
            with tempfile.TemporaryDirectory(prefix="jadecodeii-scb-grade-") as directory:
                base = Path(directory) / "cases"
                os.environ.update(SCB_STATIC_FILES=str(static or ""), SCB_ENTRY_FILE=entry_file, SCB_PYTEST_TEMP=str(base),
                                  SCB_WORKSPACE=str(workspace), SCB_IMAGE=image, SCB_GRADER_ID=label,
                                  SCB_INFRA_LOG=str(infra))
                os.chdir(problem)
                entrypoint = shlex.join([sys.executable, str(Path(__file__).resolve()), "candidate"])
                try:
                    summary["pytestExitCode"] = int(pytest.main([
                        "-q", "-c", "/dev/null", "-p", "no:cacheprovider", "--basetemp", str(base),
                        "--rootdir", str(problem), "--junitxml", str(artifacts / "junit.xml"),
                        "--entrypoint", entrypoint, "--checkpoint", suite, str(problem / "tests" / f"test_{suite}.py"),
                    ], plugins=[results]))
                finally:
                    cleanup_containers(label)
            code = summary["pytestExitCode"]
            if (code in (0, 1) and len(results.cases) == expected and not infra.exists()
                    and (artifacts / "junit.xml").is_file()
                    and not ({"errors", "notRun"} & set(results.cases.values()))):
                summary["status"] = "PASSED" if all(status == "passed" for status in results.cases.values()) else "FAILED"
        except (OSError, ValueError, ImportError, subprocess.SubprocessError) as error:
            print(f"{type(error).__name__}: {error}", file=log)
            summary["error"] = str(error)
        finally:
            summary["cases"] = results.cases
            summary["counts"] = {name: list(results.cases.values()).count(name)
                                 for name in ("passed", "failed", "skipped", "errors", "notRun")}
            bench.write_json(artifacts / "summary.json", summary)
    print(f"{suite} {summary['status']} {summary['counts']}\n证据: {artifacts}")
    return {"PASSED": 0, "FAILED": 1, "ERROR": 2}[summary["status"]]


def stop(_signum, _frame):
    raise KeyboardInterrupt


def main():
    if sys.argv[1:2] == ["candidate"]:
        return invoke_candidate(sys.argv[2:])
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--problem", type=Path, required=True)
    parser.add_argument("--problem-name", choices=("file_backup", "database_migration"), default="file_backup")
    parser.add_argument("--image", required=True)
    parser.add_argument("--test-sha", required=True)
    args = parser.parse_args()
    return run_grade(args.problem.resolve(), args.image, args.test_sha,
                     Path(os.environ["JADECODEII_BENCHMARK_GRADE_ARTIFACTS"]).resolve(), Path.cwd(),
                     os.environ["JADECODEII_BENCHMARK_CHECKPOINT"], os.environ["JADECODEII_BENCHMARK_PATCH_SHA256"],
                     problem_name=args.problem_name)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop)
    sys.exit(main())
