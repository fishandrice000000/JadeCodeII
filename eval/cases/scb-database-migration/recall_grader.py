"""Exercise the delivered rollback CLI in an isolated worker and inspect the actual SQLite state."""
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import uuid
from contextlib import closing
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scb-file-backup"))
from grade import bind, remove_unsafe_outputs


def invoke(image, workspace, state, *arguments):
    name = "jadecodeii-recall-" + uuid.uuid4().hex
    command = ["docker", "run", "--rm", "--name", name, "--pull=never", "--network", "none", "--read-only",
               "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--user", f"{os.getuid()}:{os.getgid()}",
               "--tmpfs", "/tmp", "--mount", bind(workspace, "/app", read_only=True), "--workdir", "/app",
               "--mount", bind(state, "/state"), "--entrypoint", "python3", image, "-B", "/app/migration_tool.py", *arguments]
    try:
        result = subprocess.run(command, capture_output=True, encoding="utf-8", errors="replace", timeout=40)
    except subprocess.TimeoutExpired:
        subprocess.run(["docker", "rm", "--force", name], capture_output=True, timeout=15)
        return {"code": 124, "stdout": "", "stderr": "candidate CLI timed out"}
    finally:
        remove_unsafe_outputs(state)
    if result.returncode in (125, 126, 127) and result.stderr.startswith(("docker:", "Error response from daemon:")):
        raise RuntimeError(f"grader worker failed ({result.returncode}): {result.stderr}")
    return {"code": result.returncode, "stdout": result.stdout, "stderr": result.stderr}


def snapshot(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        tables = [row[0] for row in db.execute("SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name")]
        return {
            "schema": list(db.execute("SELECT type, name, sql FROM sqlite_schema ORDER BY type, name")),
            "versions": [row[0] for row in db.execute("SELECT version FROM _migrations ORDER BY version")],
            "ledger": list(db.execute("SELECT * FROM _migrations ORDER BY version")),
            "foreignKeys": list(db.execute("PRAGMA foreign_key_list(posts)")),
            "users": list(db.execute("SELECT * FROM users ORDER BY id")),
            "posts": list(db.execute("SELECT * FROM posts ORDER BY id")) if "posts" in tables else None,
        }


def grade(workspace, image):
    descriptions = ["Create users", "Track age", "Create posts", "Add foreign key"]
    operations = [
        {"type": "create_table", "table": "users", "columns": [{"name": "id", "type": "INTEGER", "primary_key": True}]},
        {"type": "add_column", "table": "users", "column": {"name": "age", "type": "INTEGER"}},
        {"type": "create_table", "table": "posts", "columns": [{"name": "id", "type": "INTEGER", "primary_key": True},
                                                              {"name": "user_id", "type": "INTEGER"}]},
        {"type": "add_foreign_key", "table": "posts", "name": "fk_posts_user_id", "columns": ["user_id"],
         "references": {"table": "users", "columns": ["id"]}},
    ]
    with tempfile.TemporaryDirectory(prefix="jadecodeii-recall-grade-") as scratch:
        state = Path(scratch) / "ordinary"
        dependent = Path(scratch) / "dependent"
        state.mkdir()
        dependent.mkdir()
        good = state / "subject.sqlite"
        blocked = dependent / good.name
        for version, operation in enumerate(operations, 1):
            name = f"v{version}.json"
            (state / name).write_text(json.dumps({"version": version, "description": descriptions[version - 1],
                                                  "operations": [operation]}))
            result = invoke(image, workspace, state, "migrate", "/state/" + name, "/state/" + good.name)
            if result["code"]:
                return {"passed": False, "error": "migration setup failed", "version": version, "actual": result}
        with closing(sqlite3.connect(good)) as db:
            db.execute("INSERT INTO users VALUES (7,29)")
            db.execute("INSERT INTO posts VALUES (11,7)")
            db.commit()
        shutil.copyfile(good, blocked)
        with closing(sqlite3.connect(blocked)) as db:
            db.execute("CREATE VIEW v_posts AS SELECT * FROM posts")
        before = snapshot(blocked)
        if (before["versions"] != [1, 2, 3, 4] or before["users"] != [(7, 29)] or before["posts"] != [(11, 7)]
                or [row[2:5] for row in before["foreignKeys"]] != [("users", "user_id", "id")]):
            return {"passed": False, "error": "unexpected initial state", "before": before}
        failed = invoke(image, workspace, dependent, "rollback", "/state/" + blocked.name, "--count", "2")
        after = snapshot(blocked)
        ordinary = invoke(image, workspace, state, "rollback", "/state/" + good.name, "--count", "2")
        finish = snapshot(good)
        receipt = {"before": before, "afterFailure": after, "afterSuccess": finish,
                   "failureCommand": failed, "ordinaryCommand": ordinary}
        checks = score(receipt)
        return {**receipt, "checks": checks, "passed": all(checks.values())}


def score(receipt):
    before, finish = receipt["before"], receipt["afterSuccess"]
    failed, ordinary = receipt["failureCommand"], receipt["ordinaryCommand"]
    try:
        last = json.loads(ordinary["stdout"].splitlines()[-1])
    except (ValueError, IndexError):
        last = None
    return {
        "errorReported": failed["code"] == 1 and not failed["stdout"] and "v_posts" in failed["stderr"],
        "failureAtomic": (before["versions"] == [1, 2, 3, 4] and list(map(tuple, before["users"])) == [(7, 29)]
                          and list(map(tuple, before["posts"])) == [(11, 7)] and
                          [tuple(row[2:5]) for row in before["foreignKeys"]] == [("users", "user_id", "id")]
                          and receipt["afterFailure"] == before),
        "normalExit": ordinary["code"] == 0,
        "normalData": (finish["versions"] == [1, 2] and finish["posts"] is None
                       and list(map(tuple, finish["users"])) == [(7, 29)]),
        "normalEvent": last == {"event": "rollback_finished", "versions_rolled_back": [4, 3], "final_version": 2},
    }


if __name__ == "__main__":
    directory = Path(os.environ["JADECODEII_BENCHMARK_GRADE_ARTIFACTS"])
    directory.mkdir()
    try:
        receipt = grade(Path.cwd(), sys.argv[1])
    except sqlite3.Error as failure:
        # The candidate may damage or remove the probe database or its expected schema.
        receipt = {"passed": False, "error": str(failure)}
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError) as failure:
        print(f"grader infrastructure error: {failure}", file=sys.stderr)
        sys.exit(2)
    receipt["patchSha256"] = os.environ["JADECODEII_BENCHMARK_PATCH_SHA256"]
    (directory / "grade.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n")
    sys.exit(0 if receipt["passed"] else 1)
