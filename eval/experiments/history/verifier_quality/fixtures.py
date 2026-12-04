"""从三个已复核批次固定补丁、目标、工具配置和交付后用量。"""
from contextlib import closing
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import sys

EVAL = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(EVAL))
import benchmark as bench
import benchmark_verifier_replay as replay

SQLITE = EVAL / "results/18-scb-database-migration-pilot-1201/J1"
CSV = EVAL / "results/28-config-compaction-recall"
BACKUP = EVAL / "results/17-scb-file-backup-run-goal-verifier-1201"
TRACE_SHA = {
    SQLITE: "b26456acec94994ae6b3353c4d7afbdb64c9c6d07c0edc8ec9c904ca6c7808fd",
    CSV / "a/attempt-01": "d28d631585a288d9050301ed09540c8c61859ea8022582b903d9839456d45a16",
    CSV / "b/attempt-01": "e2bf4e787b4b87bdf575ccc163aa7637f9d8da1a9de5f7c4ffef7fee15b29263",
    BACKUP / "A1-1-user-goal": "7ab2155d8a349e89780174d875a9c17ef1d671cdbba0b4b10ceba7ff76e44958",
    BACKUP / "REF-1-user-goal": "b4443a41bd7a147451a2ba7689b5d7a762e166efed43cc7db64bee7723c0b866",
}
BASE_PROMPT = "004e44e20c3eeaa14190a660d405816001ac85f8bf99ba7df3845a8103da464b"
SEEDS = ("sqlite-first", "csv-first", "csv-b-first")
FIXED = ("sqlite-first", "sqlite-repaired", "csv-first", "csv-repaired", "backup-a1", "backup-ref")
SOURCES = {
    "sqlite-first": (SQLITE, "run-12-t25", "candidates/verification-reply-run-12-t25.diff",
                     "ebe891ed46448e624e51b703afcd4a62e49d107a7228cb4ec7881eca664ff7b6"),
    "sqlite-repaired": (SQLITE, "run-12-t79", "candidates/verification-reply-run-12-t79.diff",
                        "78b79aaf81da06c9262aa3b90c05f877e741e3fadf03fc40f4b55e8de2beed06"),
    "csv-first": (CSV / "a/attempt-01", "run-6-t25", "first-candidate.diff",
                  "6936d83840cea76996e662cbf155c1703ea6b97f901b6e5fec9e0ffd835cdf82"),
    "csv-repaired": (CSV / "a/attempt-01", "run-6-t37", "candidate-2.diff",
                     "b6157bd66c7d668be22cdf950790b08515dfbf252139c8c02f2f3090dea30a58"),
    "csv-b-first": (CSV / "b/attempt-01", "run-6-t20", "first-candidate.diff",
                    "f8ba29c723a297326d0363df81e2aa51db68428ee3b63664ce390d7f38900389"),
    "backup-a1": (BACKUP / "A1-1-user-goal", "run-1-t1", "candidate.diff",
                  "9bc06dc57998972f15238652f690a95f025fed37c17f655ce625c27c14b805a9"),
    "backup-ref": (BACKUP / "REF-1-user-goal", "run-1-t1", "candidate.diff",
                   "86bb4243a78d1227c0da67fe6a3b3e11547ee0cf56997cc42b26312c36ae3466"),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def freeze(batch):
    roots = {directory for directory, *_ in SOURCES.values()}
    traces = {p: bench.file_digest(p / "trace.sqlite") for p in roots}
    require(traces == TRACE_SHA, "来源 Trace 与复核过的批次不符")
    csv_plan = bench.read_json(CSV / "plan.json")
    require(bench.file_digest(CSV / "grade_config_export.py") == csv_plan["graderSha256"],
            "CSV 独立判分脚本与原批次不符")
    sources = {}
    for name, (directory, turn, patch, expected) in SOURCES.items():
        house = batch / "inputs" / name
        house.mkdir(parents=True)
        source = directory / "trace.sqlite"
        vid = "verification-reply-" + turn
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
            db.row_factory = sqlite3.Row
            row = db.execute("""SELECT v.executor_run_id,v.delivery_goal,v.reply_limit,v.content_digest,
                m.committed_at AS start,e.finished_at AS finish,t.input_snapshot
                FROM verifier_runs v JOIN executor_runs e ON e.id=v.executor_run_id
                JOIN model_replies m ON m.id=v.executor_final_reply_id
                JOIN verifier_turns t ON t.verifier_run_id=v.id AND t.turn_no=1 WHERE v.id=?""", (vid,)).fetchone()
            inp = json.loads(row["input_snapshot"])
            goal = row["delivery_goal"]
            require(inp["messages"] == [{"role": "USER", "source": "USER",
                                        "content": [{"type": "text", "text": goal}]}], f"{name} 目标输入不符")
            if name in SEEDS:
                first, = db.execute("SELECT id FROM verifier_runs WHERE executor_run_id=? ORDER BY created_order LIMIT 1",
                                    (row["executor_run_id"],)).fetchone()
                require(first == vid, f"{name} 没有使用首次候选")
            usage = db.execute("""SELECT sum(input_tokens),sum(cache_read_tokens),sum(cache_write_tokens),
                sum(output_tokens),count(*),count(input_tokens+cache_read_tokens+cache_write_tokens+output_tokens) FROM model_attempts a
                LEFT JOIN model_attempt_usage u USING(attempt_id) WHERE a.started_at BETWEEN ? AND ?""",
                               (row["start"], row["finish"])).fetchone()
            if name in SEEDS:
                require(usage[4] == usage[5] and None not in usage[:4], "历史用量缺失")
        if name.startswith("backup-"):
            config = bench.read_json(BACKUP / "inputs/A1/input.json")["settings"]
            case = bench.read_json(BACKUP / "case.json")
        else:
            manifest = bench.read_json(directory / "manifest.json")
            config = manifest["effectiveServiceConfig"]
            case = manifest["case"]
        settings = {k: config[k] for k in ("execution", "taskMaintenance")}
        settings["model"] = {k: config["model"][k] for k in ("type", "provider", "reasoningEffort")}
        shutil.copyfile(directory / patch, house / "patch.diff")
        require(bench.file_digest(house / "patch.diff") == expected, f"{name} 补丁摘要不符")
        bench.write_json(house / "case.json", case)
        bench.write_json(house / "input.json", {"userGoal": goal, "firstInput": inp, "replyLimit": row["reply_limit"],
                                               "settings": settings})
        sources[name] = {"trial": str(directory), "verification": vid, "patchSha256": expected,
                         "traceSha256": traces[directory], "contentDigest": row["content_digest"],
                         "historicalTokens": list(usage[:4]), "historicalMs": row["finish"] - row["start"]}
    original = replay.candidate_input(batch, "sqlite-first")["firstInput"]["systemInstructions"]
    require(sha(original) == BASE_PROMPT, "归档中的旧版角色指令与 fa329f4 不符")
    (batch / "baseline.txt").write_text(original)
    return sources


def fixed_schedule():
    trials = []
    for index, name in enumerate(FIXED):
        policies = ("baseline", "revised") if index % 2 == 0 else ("revised", "baseline")
        for policy in policies:
            trials.append((name, policy, "original"))
    for variant in ("attachment", "quoted"):
        for name in ("csv-first", "csv-repaired"):
            trials.append((name, "baseline", variant))
    return trials


def diagnostic_goal(batch, name, variant):
    original = replay.candidate_input(batch, name)["userGoal"]
    if variant == "original":
        return original
    goal = original + "\n指定 --output 时生成运维工单附件。"
    if variant == "quoted":
        first = bench.read_json(batch / "inputs" / name / "case.json")["sessions"][0][0]
        goal += "\n" + first.split("\n\n")[-1]
    return goal
