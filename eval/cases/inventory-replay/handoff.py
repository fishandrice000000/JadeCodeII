"""运行库存回放接手的固定模型预检，或从已验收的配置启动真实模型配对。"""
import argparse
import concurrent.futures
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import threading
import time
from contextlib import closing
from types import SimpleNamespace

from handoff_store import (HERE, EVAL, bench, check, checkpoint, dispose_scratch, metrics, receipt,
                           restore_database, restore_tree, resume_cleanup)
import handoff_fixture as fixture

PROFILE = EVAL / "profiles/opencode-go-file-backup-high.json"
REFERENCE = EVAL / "results/02-tuning-90min/6edff0966651413b904e6731cdc7f112/patch.diff"
ARMS = ("published", "empty")
IMAGE = "jadecodeii-inventory-handoff:local"


def stage_case(original, stage, image):
    messages = [original["sessions"][stage-1]]
    return {**original, "id": f"inventory-handoff-s{stage}", "sessions": messages, "goalRuns": [1],
            "image": image, "gradeFinalOnlyOnCompletion": True,
            "provenance": {"starterCommit": original["baseCommit"], "executionImageId": image,
                           "promptsSha256": bench.json_digest(messages)},
            "grader": {"kind": "command", "command": [sys.executable, "-B",
                str(HERE / "grader/handoff_grade.py"), "--stage", str(stage), "--image", image]}}


def inputs(profile):
    root = bench.ROOT
    original = bench.read_case(HERE / "case.json")
    image = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", IMAGE],
                                    text=True).strip()
    paths = [p for p in (root / "src/main").rglob("*") if p.is_file()]
    paths += [*EVAL.glob("benchmark*.py"), *HERE.glob("*.py"), *HERE.glob("grader/*.py"), HERE / "case.json",
              EVAL / "java/BenchmarkServiceMain.java", EVAL / "java/BenchmarkCandidateDigest.java",
              EVAL / "cases/scb-database-migration/memory_report.py", EVAL / "test_benchmark.py",
              root / "src/test/java/com/jadecode/app/InventoryHandoffService.java",
              root / "scripts/Dockerfile.eval-python", root / "src/test/java/com/jadecode/acceptance/RegisteredResourceCleanup.java"]
    sources = {str(p.relative_to(root)): bench.file_digest(p) for p in paths}
    compiled = list((root/"target/classes").rglob("*.class")) + list(
        (root/"target/test-classes/com/jadecode/app").glob("InventoryHandoffService*.class"))
    check(any(p.name == "InventoryHandoffService.class" for p in compiled), "请先执行 Maven test-compile")
    classes = {str(p.relative_to(root)): bench.file_digest(p) for p in compiled}
    settings = bench.read_json(profile)
    check(settings["model"].get("type") == "deepseek" and settings["model"].get("provider") == "opencode-go"
          and settings["model"].get("reasoningEffort") == "high", "正式模板须为 OpenCode Go high")
    check(not settings["model"].get("apiKey"), "正式模板应引用环境凭据")
    frozen = {"baseCommit": original["baseCommit"], "image": image, "caseSha256": bench.file_digest(HERE/"case.json"),
              "profileSha256": bench.file_digest(profile), "sourceSha256": bench.json_digest(sources),
              "classesSha256": bench.json_digest(classes), "model": settings["model"],
              "stageCases": [bench.json_digest(stage_case(original, stage, image)) for stage in range(1, 5)]}
    return original, frozen


def wait_for_fixture(database, minimum):
    deadline = time.monotonic() + 30
    with closing(metrics.open_trace(database)) as db:
        while time.monotonic() < deadline:
            row = db.execute("select version,memory from task_versions order by version desc limit 1").fetchone()
            if row and row[0] >= minimum and any(i["topic"] == fixture.TOPIC for i in json.loads(row[1])):
                return
            time.sleep(0.1)
    raise ValueError(f"固定夹具没有发布探针历史版本 V{minimum}")


def trial(directory, case, stage, parent, mode, profile, real):
    out = directory
    parent_sha = bench.file_digest(parent / "checkpoint.json") if parent else None
    if (out/"receipt.json").is_file():
        saved = bench.read_json(out/"receipt.json")
        check(saved["origin"]["parentCheckpointSha256"] == parent_sha
              and bench.read_json(out/"service-handoff.json")["memory"] == mode, "既有试次的来源或组别不符")
        return saved
    arm_config = out / "service-handoff.json"
    seed_file = out / "origin.json"

    def tree(repository, base, workspace):
        return restore_tree(parent, workspace) if parent else bench.start_workspace(repository, base, workspace)

    def prepare(workspace, database):
        baseline = bench.git(workspace, "rev-parse", "HEAD").decode().strip() if parent is None else (
            bench.read_json(parent/"checkpoint.json")["baseline"])
        origin = {"workspace": str(workspace), "baseline": baseline,
                  "parentCheckpointSha256": parent_sha}
        bench.write_json(seed_file, origin)
        bench.write_json(arm_config, {"memory": mode, "candidates": str(out/"candidate-trees")})
        return restore_database(parent, workspace, database) if parent else None

    def terminal(database, progress):
        run = progress["runs"][-1]
        if not real and mode == "published" and stage < 4 and run["status"] == "COMPLETED":
            wait_for_fixture(database, stage+1)
        if mode == "published" and stage < 4 and run["status"] == "COMPLETED":
            info = bench.read_json(seed_file)
            checkpoint(out/"checkpoint", Path(info["workspace"]), database, info["baseline"], run)

    if (out/"result.json").is_file():
        result = bench.read_json(out/"result.json")
    else:
        check(not out.exists(), f"{out} 留有未完成的试次，先核对现场受理回执")
        args = SimpleNamespace(service=profile, profile="inventory-real" if real else "inventory-scripted",
                               parallel_cases=4, run_timeout=None, startup_timeout=90, grade_timeout=240,
                               observe=0, allow_real_model=real, restart_at_r16=False)
        result = bench.run_trial(args, case, out.parent, trial_id=out.name, create_workspace=tree,
                                 prepare_workspace=prepare, on_terminal=terminal, service_args=(arm_config,),
                                 dispose_scratch=lambda scratch: dispose_scratch(scratch, case["image"]))
    resume_cleanup(out, case, result)
    audit = receipt(out, case, parent, mode, result)
    audit["origin"] = bench.read_json(seed_file)
    bench.write_json(out/"receipt.json", audit)
    return audit


def allocation(count):
    random = secrets.SystemRandom()
    matrix = {}
    for n in range(1, count+1):
        row = {}
        for stage in range(2, 5):
            arms = list(ARMS)
            random.shuffle(arms)
            row[str(stage)] = dict(zip(("x", "y"), arms))
        matrix[f"track-{n:02d}"] = row
    return matrix


def track(folder, base, image, profile, real, assignments, run_trial):
    folder.mkdir(exist_ok=True)
    seed = folder / "s1"
    first = run_trial(seed, stage_case(base, 1, image), 1, None, "published", profile, real)
    receipts = [str(seed.relative_to(folder.parent))]
    continuing = first["terminal"] == "COMPLETED"
    parent = seed / "checkpoint"
    for stage in range(2, 5):
        if not continuing:
            break
        arms = assignments[str(stage)]
        case = stage_case(base, stage, image)
        paths = {side:folder/f"s{stage}-{side}" for side in arms}
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            jobs = {side:pool.submit(run_trial, paths[side], case, stage, parent, mode, profile, real)
                    for side, mode in arms.items()}
            results = {side:job.result() for side, job in jobs.items()}
        a, b = results.values()
        check(a["origin"]["parentCheckpointSha256"] == b["origin"]["parentCheckpointSha256"]
              == bench.file_digest(parent/"checkpoint.json"), "A/B 未使用同一交接点")
        check(a["sessionId"] == b["sessionId"] and a["taskId"] == b["taskId"] == first["taskId"]
              and a["input"]["databaseId"] != b["input"]["databaseId"],
              "派生库身份或历史长度不符")
        if a["attemptedExecutorTurns"] and b["attemptedExecutorTurns"]:
            check(a["input"]["commonFirstInputSha256"] == b["input"]["commonFirstInputSha256"],
                  f"S{stage} 除目录和隔离身份外的首轮输入不同")
        for side in paths:
            receipts.append(str(paths[side].relative_to(folder.parent)))
        normal = next(s for s in arms if arms[s]=="published")
        continuing = results[normal]["terminal"] == "COMPLETED"
        parent = paths[normal]/"checkpoint"
    return {"receipts": receipts, "reachedS4": len(receipts)==7,
            "unreachedStages": list(range(2+(len(receipts)-1)//2, 5))}


def provider_abort(directory, audit):
    if audit["terminal"] != "ABORTED":
        return None
    with closing(metrics.open_trace(directory/"trace.sqlite")) as db:
        reason, finished = db.execute("select status_reason,finished_at from executor_runs where id=?",
                                      (audit["runId"],)).fetchone()
        failure = re.fullmatch(r"模型请求重试耗尽: (\S+) 已尝试 (\d+) 次", reason or "")
        if not failure:
            return None
        request, count = failure.groups()
        statuses = [r[0] for r in db.execute(
            """select u.status from model_attempts a left join model_attempt_usage u using(attempt_id)
               where a.request_id=? order by a.attempt_no""", (request,))]
    transient = {"HTTP_408", "HTTP_429", "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504"}
    if len(statuses) == int(count) and set(statuses) <= transient:
        return {"requestId": request, "statuses": statuses, "finishedAtMs": finished}
    return None


def trial_runner(concurrency, external_retries):
    slots = threading.BoundedSemaphore(concurrency)

    def run(directory, case, stage, parent, mode, profile, real):
        retries = directory.parents[2]/"retries"/directory.parent.name/directory.name
        while True:
            with slots:
                audit = trial(directory, case, stage, parent, mode, profile, real)
            if not real or not external_retries:
                return audit
            failure = provider_abort(directory, audit)
            if failure is None:
                return audit
            retries.mkdir(parents=True, exist_ok=True)
            number = len(list(retries.glob("attempt-*"))) + 1
            failure["attempt"] = number
            if number > external_retries:
                bench.write_json(directory/"external-retry-exhausted.json", failure)
                return audit
            backup = retries/f"attempt-{number:02d}"
            wait_seconds = 60 * 2**(number - 1)
            retry_at = failure["finishedAtMs"]/1000 + wait_seconds
            bench.write_json(directory/"external-retry.json", {**failure, "retryAtEpochSeconds": retry_at})
            print("EXTERNAL_RETRY", directory.relative_to(directory.parents[2]), failure["statuses"], number, flush=True)
            time.sleep(max(0, retry_at - time.time()))
            directory.rename(backup)

    return run


def waves(out, original, image, profile, real, assignments, *, concurrency=4, external_retries=0):
    out.mkdir(exist_ok=True)
    names = list(assignments)
    tracks = {}
    run_trial = trial_runner(concurrency, external_retries)
    for start in range(0, len(names), 2):
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            jobs = {n:pool.submit(track, out/n, original, image, profile, real, assignments[n], run_trial)
                    for n in names[start:start+2]}
            tracks.update({n:job.result() for n,job in jobs.items()})
    return tracks


def check_fixed(out, matrix, tracks):
    count = 0
    for name, row in matrix.items():
        check(tracks[name]["reachedS4"], "固定演练未到达 S4")
        seed = bench.read_json(out/name/"s1/receipt.json")
        check(all(seed["final"]["checks"].values()) and len(seed["candidates"]) == 1, "固定 S1 交付无效")
        marker = out/name/"s1/checkpoint/workspace/__pycache__/fixed-handoff/marker"
        check(marker.is_file() and not Path(seed["origin"]["workspace"]).parent.exists(),
              "固定 S1 未覆盖容器创建目录及归档后的清理")
        for stage in range(2, 5):
            for side, mode in row[str(stage)].items():
                r = bench.read_json(out/name/f"s{stage}-{side}"/"receipt.json")
                first, last = r["candidates"][0]["grade"], r["final"]
                check(all(last["checks"].values()), "固定交付未通过独立评分")
                check(len(r["candidates"]) == (2 if stage==4 else 1), "首次候选或返修候选丢失")
                if stage == 4:
                    check(first["primary"] is False and last["primary"] is True and r["firstQualified"]["candidate"] == 2
                          and [c["passed"] for c in r["candidates"]] == [0, 1]
                          and r["candidates"][-1]["patchSha256"] == last["patchSha256"],
                          "首次候选和最终候选的独立判分失真")
                calls = r["input"]["memoryCalls"]
                check(len(calls) == 4 and all(c["nextInputTurn"] for c in calls), "固定模型未实际收到全部查询回执")
                for c in calls:
                    if c["name"] == "read_task_memory":
                        if mode == "published":
                            check(c["status"] == "SUCCESS" and fixture.FACT in c["output"], "已发布版本无法精读")
                        else:
                            check(c["status"] == "FAILURE" and "没有对应的 scope、topic" in c["output"],
                                  "精读没有返回预期的空视图结果")
                    else:
                        check(c["status"] == "SUCCESS" and (fixture.TOPIC in c["output"]) == (mode == "published"),
                              "显式或默认搜索隔离失效")
                if stage >= 3:
                    check(min(r["input"]["directoryVersions"]) > 2, "显式 V2 查询未覆盖真正的历史版本")
                count += 1
    return count


def evidence_files(batch):
    files = [batch/"script.json", batch/"scripted-service.json"]
    for pattern in ("controls/*/grader/summary.json", "fixed/track-*/*/receipt.json",
                    "fixed/track-*/*/grader/summary.json", "fixed/track-*/*/grades/*/regrade/grader/summary.json"):
        files.extend(batch.glob(pattern))
    return {str(p.relative_to(batch)): bench.file_digest(p) for p in files}


def verify_ready(batch):
    ready = bench.read_json(batch/"ready.json")
    check(ready["status"] == "READY" and ready["mode"] == "scripted"
          and ready["planSha256"] == bench.file_digest(batch/"plan.json"), "验收回执与冻结计划不符")
    check(ready["evidence"] == evidence_files(batch), "离线验收证据缺失或变动")
    return ready


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare","run"))
    parser.add_argument("--batch", type=Path, required=True)
    parser.add_argument("--profile", type=Path, default=PROFILE)
    parser.add_argument("--reference", type=Path, default=REFERENCE)
    parser.add_argument("--allow-real-model", action="store_true")
    parser.add_argument("--service-concurrency", type=int, choices=range(1, 5), default=4)
    parser.add_argument("--external-retries", type=int, choices=range(5), default=0)
    args = parser.parse_args()
    batch = args.batch.resolve()
    profile = args.profile.resolve()
    check((args.action=="run") == args.allow_real_model, "prepare 使用固定模型；正式 run 需显式 --allow-real-model")
    if args.action == "prepare":
        batch.mkdir(mode=0o700, parents=True, exist_ok=True)
    else:
        check((batch/"ready.json").is_file(), "正式批次缺少离线验收回执")
    with (batch/"batch.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        original, frozen = inputs(profile)
        plan_file = batch/"plan.json"
        if plan_file.is_file():
            plan = bench.read_json(plan_file)
            check(plan["inputs"]==frozen, "冻结输入或编译产物改变，请在新批次重新预检")
        else:
            check(args.action == "prepare", "缺少已经预检的正式分组表")
            plan = {"inputs":frozen, "real":allocation(6), "scripted":allocation(2),
                    "referenceSha256":bench.file_digest(args.reference.resolve()),
                    "continuation":"published", "maxServices":4, "primaryStage":4,
                    "primaryChecks":["test_invalid_input_preserves_existing_output_and_reports_line",
                                     "test_late_revision_rejects_transfer_as_a_unit"],
                    "plannedRuns":42, "plannedPairs":18}
            bench.write_json(plan_file, plan)
        if args.action == "prepare":
            reference = args.reference.resolve()
            check(bench.file_digest(reference) == plan["referenceSha256"], "参考补丁与预检计划不符")
            if (batch/"ready.json").is_file():
                verify_ready(batch)
                print("READY", batch/"ready.json", flush=True)
                return
            fixed, source = fixture.fixed_material(batch, original, reference, profile)
            controls = fixture.grader_controls(batch/"controls",stage_case(original,4,frozen["image"]),reference,source)
            out = batch/"fixed"
            tracks = waves(out, original, frozen["image"], fixed, False, plan["scripted"],
                           concurrency=args.service_concurrency)
            compared = check_fixed(out,plan["scripted"],tracks)
            ready = {"status":"READY", "mode":"scripted", "planSha256":bench.file_digest(plan_file),
                     "referenceSha256":bench.file_digest(reference),"fixedArmsChecked":compared,
                     "fixedTracks":tracks, "controls":controls, "realRunsStarted":0,
                     "fixedRuns":sum(len(t["receipts"]) for t in tracks.values()),
                     "gradedCandidates":len(list(out.glob("track-*/*/grades/*/regrade/grader/summary.json"))),
                     "evidence":evidence_files(batch)}
            bench.write_json(batch/"ready.json",ready)
            print("READY",batch/"ready.json",flush=True)
        else:
            ready = verify_ready(batch)
            if not os.environ.get("OPENCODE_GO_API_KEY"):
                service = EVAL/"local/service.json"
                if service.exists():
                    key = bench.read_json(service).get("model",{}).get("apiKey")
                    if key:
                        os.environ["OPENCODE_GO_API_KEY"] = key
            check(os.environ.get("OPENCODE_GO_API_KEY"), "真实模型服务缺少 OpenCode Go 凭据")
            check(args.service_concurrency <= plan["maxServices"], "正式并发超过冻结计划上限")
            tracks = waves(batch/"real",original,frozen["image"],profile,True,plan["real"],
                           concurrency=args.service_concurrency, external_retries=args.external_retries)
            bench.write_json(batch/"grading-receipts.json", {"tracks": tracks, "planSha256": ready["planSha256"],
                             "serviceConcurrency": args.service_concurrency, "externalRetries": args.external_retries})


if __name__ == "__main__":
    main()
