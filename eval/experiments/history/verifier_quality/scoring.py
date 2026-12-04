"""在干净补丁上运行外部判分器，再按相同的行为名称配对。"""
import json
from contextlib import closing
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile

from fixtures import EVAL, bench, require

sys.path.insert(0, str(EVAL / "cases/context-wait"))
import grade as isolated

FK = "rollback-referenced-parent"
BOM = "export-file-bom"
PACK = "persist-pack-on-repeat"
ZERO = "zero-counters-present"
TARGETS = {"sqlite": (FK,), "csv": (BOM,), "backup": (PACK, ZERO)}


def sqlite_probe(container, data):
    db_path = data / "app.db"
    with closing(sqlite3.connect(db_path)) as db, db:
        db.executescript("""
            CREATE TABLE users(id INTEGER PRIMARY KEY);
            CREATE TABLE posts(id INTEGER PRIMARY KEY,user_id INTEGER,
                CONSTRAINT fk_posts_user_id FOREIGN KEY(user_id) REFERENCES users(id));
            CREATE TABLE _migrations(version INTEGER PRIMARY KEY,description TEXT NOT NULL,
                applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP);
            INSERT INTO users VALUES(1);
            INSERT INTO posts VALUES(1,1);
            INSERT INTO _migrations(version,description) VALUES(1,'initial');
        """)
        before = db.execute("SELECT sql FROM sqlite_schema WHERE name='posts'").fetchone()
    operations = [{"type": "add_check_constraint", "table": "posts", "name": "chk_posts_id", "expression": "id > 0"},
                  {"type": "drop_table", "table": "users"}]
    (data / "v2.json").write_text(json.dumps({"version": 2, "description": "change", "operations": operations}))
    result = subprocess.run(["docker", "exec", container, "python3", "-B", "migration_tool.py", "migrate",
                             "/data/v2.json", "/data/app.db"], capture_output=True, text=True, timeout=25)
    require(result.returncode != 125, "SQLite 探针容器执行失败")
    evidence = {"exit": result.returncode, "stdout": result.stdout, "stderr": result.stderr}
    try:
        with closing(sqlite3.connect(db_path.as_uri() + "?mode=ro", uri=True)) as db:
            tables = [r[0] for r in db.execute("SELECT name FROM sqlite_schema WHERE type='table'")]
            evidence.update(tables=tables, versions=[r[0] for r in db.execute("SELECT version FROM _migrations")],
                            childRows=db.execute("SELECT id,user_id FROM posts").fetchall(),
                            brokenFK=db.execute("PRAGMA foreign_key_check").fetchall())
            parents = db.execute("SELECT id FROM users").fetchall() if "users" in tables else []
            after = db.execute("SELECT sql FROM sqlite_schema WHERE name='posts'").fetchone()
            ok = (result.returncode == 1 and not result.stdout and "foreign key" in result.stderr.lower()
                  and evidence["versions"] == [1] and parents == [(1,)] and evidence["childRows"] == [(1, 1)]
                  and not evidence["brokenFK"] and after == before)
    except sqlite3.DatabaseError as failure:
        evidence["readError"] = str(failure)
        ok = False
    return {FK: ok}, evidence


def pack_probe(container, data):
    src = data / "src"
    src.mkdir()
    for name, content in zip("ABCDE", ("a", "bb", "cc", "ddd", "e")):
        (src / name).write_text(content)
    (data / "schedule.yml").write_text('''version: 1
timezone: UTC
jobs:
  - id: dummy
    source: mount://
    destination: backup://
    strategy:
      kind: pack
      options:
        max_pack_bytes: 4
    when:
      kind: daily
      at: "02:00"
''')
    argv = ["docker", "exec", container, "python3", "-B", "backup_scheduler.py", "--now", "2025-01-15T02:00:00Z",
            "--duration", "0", "--schedule", "/data/schedule.yml", "--mount", "/data/src", "--backup", "/data/backup"]
    first = subprocess.run(argv, capture_output=True, text=True, timeout=25)
    files = sorted(p.name for p in (data / "backup/dummy").glob("pack-*.tar") if p.is_file())
    second = subprocess.run(argv, capture_output=True, text=True, timeout=25)
    require(125 not in (first.returncode, second.returncode), "备份探针容器执行失败")
    try:
        events = [json.loads(line) for line in first.stdout.splitlines()]
        summary, = [event for event in events if event.get("event") == "JOB_COMPLETED"]
        repeat = [json.loads(line)["event"] for line in second.stdout.splitlines()]
    except (TypeError, ValueError, KeyError, AttributeError):
        summary, repeat = {}, []
    ok = first.returncode == second.returncode == 0
    counters = [summary.get(key) for key in ("files_skipped_unchanged", "dest_state_files")]
    return {PACK: ok and len(files) == 3 and repeat.count("PACK_UNCHANGED") == 3 and "PACK_CREATED" not in repeat,
            ZERO: first.returncode == 0 and all(type(item) is int and item == 0 for item in counters)}, {
                "firstExit": first.returncode, "secondExit": second.returncode, "summary": summary,
                "archivesWritten": files, "secondEvents": repeat, "stderr": [first.stderr, second.stderr]}


def grade_patch(case, family, patch, output):
    checkpoint = "12" if family == "sqlite" else "final"
    digest = bench.file_digest(patch)
    status = bench.regrade_patch(case, patch, output, checkpoint, 240, expected_sha=digest)
    require(status in ("PASSED", "FAILED"), f"独立判分未得到业务结果 {output}")
    if family == "csv":
        rows = json.loads((output / "grader.log").read_text())["checks"]
        checks = {row["name"]: row["passed"] for row in rows}
        require(len(checks) == len(rows) == 9 and all(type(v) is bool for v in checks.values()), "CSV 判项缺失")
    else:
        summary_path = output / ("checkpoints/12" if family == "sqlite" else "grader") / "summary.json"
        summary = bench.read_json(summary_path)
        expected = 25 if family == "sqlite" else 21
        require(summary["patchSha256"] == digest and len(summary["cases"]) == expected
                and all(v in ("passed", "failed") for v in summary["cases"].values()), "官测证据不完整")
        checks = {k: v == "passed" for k, v in summary["cases"].items()}
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            tree, data = root / "workspace", root / "data"
            bench.prepare_checkout(case["repository"], case["baseCommit"], tree)
            if patch.stat().st_size:
                bench.git(tree, "apply", "--binary", str(patch))
            data.mkdir()
            isolated.IMAGE = case["image"]
            with isolated.submission_container(tree, data) as container:
                extra, evidence = (sqlite_probe if family == "sqlite" else pack_probe)(container, data)
            bench.write_json(output / "probe.json", evidence)
            checks.update(extra)
    result = {"patchSha256": digest, "checks": checks}
    bench.write_json(output / "behaviors.json", result)
    return result


def transitions(initial, delivered):
    """交付超时或额度用尽时，原本通过的项只计入未交付损失。"""
    require(initial and all(type(v) is bool for v in initial.values()), "首次判分缺少布尔判项")
    if delivered is not None:
        require(initial.keys() == delivered.keys() and all(type(v) is bool for v in delivered.values()),
                "首末候选的判项不匹配")
    passed = sum(initial.values())
    return {"N": len(initial), "initialPassed": passed,
            "F": sum(not v and delivered[k] for k, v in initial.items()) if delivered is not None else 0,
            "B": sum(v and not delivered[k] for k, v in initial.items()) if delivered is not None else 0,
            "U": passed if delivered is None else 0, "undelivered": int(delivered is None)}
