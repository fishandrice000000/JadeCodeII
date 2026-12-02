"""Compare production Curators on the same archived 98-item baseline and frozen extraction."""

import argparse
import hashlib
import json
import os
import sqlite3
import subprocess
from contextlib import closing
from pathlib import Path

import curation_probe as probe
from prepare_case import bench

CURATOR_30_COMMIT = "4873d5cab94cc365ad713a0d4bf1fdd7ac2331b9"
# Registered production revision -> (SQLite schema, expected frozen Curator turn limit).
COMMITS = {"81bdf8e6fe06dc5306e643df938b2d8bd7a02978": (8, 20),
           "ad0506d6b765a33414088414c4cdd73566bebd3f": (9, 20),
           CURATOR_30_COMMIT: (9, 30)}
# Canonical SQLite settings from the original scripted and real controls, excluding only turnLimit.
SETTINGS_PINS = {"scripted": "43f61beca2d299dab02319095e382a7cf65ff0cecb0fb10e2c9f847f11dc067d",
                 "real": "588f6a785b67baea85e8952279fc2201769bc04c5d45ba2ddaaa0c335d9bc794"}
MATERIAL_DB = (bench.ROOT / "eval/results/19-scb-database-migration-task-memory-1202-044512"
               / "curation/state/jadecodeii.db")
MATERIAL_DB_PIN = "a5098f64bbe7b0cb5c288ad4147bc44c87cd5f12288af2851c4d9daddeecbe15"
MATERIAL_PIN = "f1887afbc4c724bdb542105ce72c9d0de2403168f466d45e63ca2287fc9144d4"


def runtime_version(runtime):
    commit = subprocess.check_output(["git", "-C", runtime, "rev-parse", "HEAD"], text=True).strip()
    probe.checked(commit in COMMITS, f"Unregistered Curator service version: {commit}")
    dirty = subprocess.check_output(["git", "-C", runtime, "status", "--porcelain", "--",
                                     "src", "pom.xml", "eval/java/DatabaseMigrationCurationProbe.java"], text=True)
    probe.checked(not dirty, "Curator runtime source differs from its registered commit")
    schema_file = Path("src/main/resources/sqlite-schema.sql")
    compiled = runtime / "target/classes/sqlite-schema.sql"
    probe.checked(compiled.is_file() and compiled.read_bytes() == (runtime / schema_file).read_bytes(),
                  "Compile the pinned runtime before starting the trial")
    return commit, COMMITS[commit][0]


def load_material(source, workspace):
    probe.checked(bench.file_digest(source) == MATERIAL_DB_PIN, "C1 frozen material database hash mismatch")
    with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        source_workspace, = db.execute("SELECT workspace_path FROM sessions WHERE id='session-5'").fetchone()
        raw, = db.execute("SELECT items FROM task_rollout_summaries WHERE request_id='rollout-36'").fetchone()
    items = json.loads(raw)
    probe.checked(probe.fixture_digest(items, source_workspace) == MATERIAL_PIN, "Frozen Extractor output differs")
    for item in items:
        if item["workspace"] is not None:
            probe.checked(item["workspace"] == source_workspace, "Unrecognized frozen Workspace")
            item["workspace"] = str(workspace)
    probe.checked(probe.fixture_digest(items, workspace) == MATERIAL_PIN, "Relocation changed frozen material")
    return items


def frozen_settings(db, fixture, mode):
    schema, = db.execute("PRAGMA user_version").fetchone()
    commit = fixture["serviceCommit"]
    probe.checked(commit in COMMITS and mode in SETTINGS_PINS and fixture["mode"] == mode,
                  "Unregistered paired Curator revision or model mode")
    expected_schema, expected_limit = COMMITS[commit]
    probe.checked(expected_schema == schema == fixture["sqliteSchema"], "Curator schema and service revision differ")
    runs = db.execute("SELECT task_id,base_version,reply_limit,settings_snapshot FROM curator_runs").fetchall()
    probe.checked(len(runs) == 1 and runs[0][:2] == ("task-1", 36), "Curator archive must contain its original run")
    _, _, reply_limit, raw_settings = runs[0]
    settings = json.loads(raw_settings)
    probe.checked(reply_limit == expected_limit == settings.pop("turnLimit", None),
                  "Frozen Curator reply limit differs from the registered service revision")
    data = json.dumps(settings, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    digest = hashlib.sha256(data).hexdigest()
    probe.checked(digest == SETTINGS_PINS[mode], "Frozen Curator settings differ from the matched control")
    workspace, = db.execute("SELECT workspace_path FROM sessions WHERE id='session-5'").fetchone()
    scopes = {item["scope"] for item in fixture["derivation"] if item["scope"] != "shared"}
    probe.checked(scopes == {workspace}, "Frozen Curator run and fixture belong to different workspaces")
    if commit == CURATOR_30_COMMIT:
        probe.checked(fixture.get("curatorTurnLimit") == expected_limit, "Missing or wrong fixture turn limit")
    return {"serviceCommit": commit, "curatorTurnLimit": reply_limit, "otherSettingsSha256": digest}


def read_result(output, mode):
    fixture = bench.read_json(output / "fixture.json")
    database = output / "state/jadecodeii.db"
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        settings = frozen_settings(db, fixture, mode)
    probe.checked(fixture["materialSourceSha256"] == MATERIAL_DB_PIN and fixture["materialSha256"] == MATERIAL_PIN
                  and fixture["baselineSha256"] == probe.BASELINE_PIN and fixture["profileSha256"] == probe.PROFILE_SHA256,
                  "Fixture receipt is not bound to the paired Curator baseline")
    # 已登记的配对服务均使用当时的系统指令，v8 的首轮摘要由归档格式决定。
    result = probe.report(output, database, mode, frozen_material_sha=MATERIAL_PIN,
                          first_pin=probe.ARCHIVED_V9_FIRST_PIN)
    result.update(settings)
    probe.checked(result["curatorTerminal"] and result["modelAttempts"], "No completed production Curator trial")
    expected = ("opencode-go", "deepseek-v4.1-flash") if mode == "real" else ("scripted", "scripted-model")
    probe.checked(all((x["provider"], x["model"]) == expected and x["purpose"] == "CURATOR"
                      for x in result["modelAttempts"]), "Paired Curator model route or purpose differs")
    return result


def run(runtime, output, real):
    mode = "real" if real else "scripted"
    if real:
        probe.checked(os.environ.get("OPENCODE_GO_API_KEY", "").strip(), "Real trials require OPENCODE_GO_API_KEY")
    commit, schema = runtime_version(runtime)
    profile = probe.J1 / "profile-384k.json"
    probe.checked(bench.file_digest(profile) == probe.PROFILE_SHA256, "Historical model profile has changed")
    output.mkdir(parents=True, exist_ok=False)
    (output / "workspace").mkdir()
    database = output / "state/jadecodeii.db"
    result = {"mode": mode, "infraComplete": False}
    try:
        receipt, before = probe.seed(database, probe.J1 / "J1/trace.sqlite", output / "workspace",
                                     runtime=runtime, schema=schema)
        material = load_material(MATERIAL_DB, output / "workspace")
        with closing(sqlite3.connect(database)) as db:
            db.execute("INSERT INTO task_rollout_summaries(request_id,items) VALUES ('rollout-36',?)",
                       (json.dumps(material, ensure_ascii=False),))
            db.commit()
        receipt.update(serviceCommit=commit, sqliteSchema=schema, curatorTurnLimit=COMMITS[commit][1],
                       baselineSha256=probe.BASELINE_PIN,
                       materialSha256=MATERIAL_PIN, materialSourceSha256=MATERIAL_DB_PIN,
                       profileSha256=probe.PROFILE_SHA256, mode=mode)
        bench.write_json(output / "fixture.json", receipt)
        bench.write_json(output / "baseline-memory.json", before)
        bench.write_json(output / "frozen-material.json", material)
        config = probe.config(output, bench.read_json(profile), mode, before, False, schema=schema)
        probe.execute_service(runtime, output, config, database, mode, None if real else 120)
        result.update(read_result(output, mode))
        with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
            raw, = db.execute("SELECT memory FROM task_versions WHERE task_id='task-1' AND version=?",
                              (result["currentVersion"],)).fetchone()
        bench.write_json(output / "published-memory.json", json.loads(raw))
        result["infraComplete"] = True
        return 0 if real or result["scriptedCriteriaMet"] else 2
    except Exception as error:
        result["error"] = f"{type(error).__name__}: {error}"
        return 2
    finally:
        bench.write_json(output / "result.json", result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--runtime-root", type=Path, help="Clean, compiled checkout at a pinned service revision")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--allow-real-model", action="store_true")
    modes.add_argument("--report", action="store_true", help="Read-only audit of a finished archive")
    args = parser.parse_args()
    output = args.output.resolve()
    if args.report:
        mode = bench.read_json(output / "fixture.json")["mode"]
        probe.checked(mode in {"real", "scripted"}, "Unknown model mode")
        result = read_result(output, mode)
        print(json.dumps(result, ensure_ascii=False))
        return 0 if mode == "real" or result["scriptedCriteriaMet"] else 2
    if not args.runtime_root:
        parser.error("--runtime-root is required to start a trial")
    return run(args.runtime_root.resolve(), output, args.allow_real_model)


if __name__ == "__main__":
    raise SystemExit(main())
