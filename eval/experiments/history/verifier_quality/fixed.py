#!/usr/bin/env python3
"""固定六份补丁做十二场验收，再用四场 CSV 对照诊断目标信息。"""
import argparse
from contextlib import closing
import os
from pathlib import Path
import shutil
import tempfile
import uuid

from fixtures import (BASE_PROMPT, EVAL, SOURCES, bench, diagnostic_goal, fixed_schedule,
                      freeze, replay, require, sha)
from scoring import TARGETS, grade_patch

HERE = Path(__file__).resolve().parent
ENTRY = {"csv": "config_tool.py", "sqlite": "migration_tool.py", "backup": "backup_scheduler.py"}


def tree_hashes(root):
    return {str(p.relative_to(root)): bench.file_digest(p) for p in sorted(root.rglob("*")) if p.is_file()}


def driver_digests():
    return {**replay.source_digests(), **{str(p.relative_to(bench.ROOT)): bench.file_digest(p)
            for p in (Path(__file__), HERE / "fixtures.py", HERE / "scoring.py",
                      EVAL / "cases/scb-file-backup/grade.py", EVAL / "cases/context-wait/grade.py",
                      EVAL / "cases/context-wait/config_checks.py",
                      EVAL / "results/28-config-compaction-recall/grade_config_export.py")}}


def audit_trial(batch, trial, identity, policy_hash):
    name, variant = trial["candidate"], trial["variant"]
    patch = batch / "inputs" / name / "patch.diff"
    archive = batch / trial["id"]
    expected = bench.file_digest(patch)
    require(all(bench.file_digest(archive / f) == expected for f in ("candidate.diff", "after.diff")),
            f"{name} 候选发生变化")
    candidate = replay.candidate_input(batch, name)
    candidate["userGoal"] = diagnostic_goal(batch, name, variant)
    summary = replay.summarize_trace(archive / "trace.sqlite", candidate, trial, identity)
    with closing(bench.metrics.open_trace(archive / "trace.sqlite")) as db:
        roles = {row[0] for row in db.execute("SELECT DISTINCT system_sha256 FROM benchmark_verifier_inputs")}
        rendered = dict(db.execute("SELECT tool_call_id,rendered FROM benchmark_verifier_results"))
    summary["observations"] = [{**tool, "result": rendered[tool["callId"]]} for tool in summary["tools"]
                               if tool["tool"] != "submit_verification_report" and tool["callId"] in rendered]
    require(roles == {policy_hash}, f"{name} 实际角色与分组不符")
    receipt = bench.read_json(archive / "result.json")
    require(receipt["verifiedInputs"] == summary["verifiedInputs"] and replay.trial_complete(receipt)
            and replay.trial_complete({**receipt, **summary}),
            f"{name} 验收或等待清理未完成")
    return summary


def classify(decision, report, calls):
    status, blocking = decision["status"], decision["blocking"]
    require(status in ("cited", "ambiguous", "absent") and type(blocking) is bool, "无效的预标问题复核")
    require(not blocking or (not report["passed"] and status == "cited"), "阻断需要退回报告中明确提出该问题")
    if status != "absent":
        quote = decision["quote"]
        require(quote.strip() and any(quote in s for s in [report["summary"], *report["evidence"]]),
                "复核引文没有出现在报告中")
    refs = decision["toolCalls"]
    require(isinstance(refs, list) and set(refs).issubset(calls) and (not refs or status != "absent"),
            "观察证据需要来自本场实际工具回执")
    return status, blocking, bool(refs)


def summarize(batch, reviews=None):
    plan = bench.read_json(batch / "plan.json")
    require(tree_hashes(batch / "inputs") == plan["inputs"] and sha((batch / "baseline.txt").read_text()) == BASE_PROMPT,
            "固定输入已改变")
    require(fixed_schedule() == [(r["candidate"], r["policy"], r["variant"]) for r in plan["trials"]],
            "试次数量或分组不完整")
    require(plan["roles"]["baseline"] == BASE_PROMPT
            and plan["roles"]["revised"] == sha((batch / "revised.txt").read_text()) != BASE_PROMPT,
            "两版角色归属不符")
    identity = replay.run_identity(plan, plan["modelSource"])
    form, findings, rates = {}, [], {}
    for row in plan["trials"]:
        summary = audit_trial(batch, row, identity, plan["roles"][row["policy"]])
        name = row["candidate"]
        family = name.split("-")[0]
        grade = bench.read_json(batch / "inputs" / name / "calibration/behaviors.json")["checks"]
        # 盲审包只标明依据、观察对象与报告。角色和补丁答案只留在批次清单里。
        blinded = row["blindId"]
        report = summary["report"]
        require(blinded not in form, "盲审场次重号")
        form[blinded] = {"goal": diagnostic_goal(batch, name, row["variant"]), "report": report,
                         "observations": summary["observations"], "targets": dict.fromkeys(TARGETS[family]),
                         "otherFindings": []}
        if reviews is None:
            continue
        review = reviews[blinded]
        require(review["goal"] == form[blinded]["goal"] and review["report"] == report
                and review["observations"] == summary["observations"]
                and set(review["targets"]) == set(TARGETS[family]), "复核材料与报告或预标问题不符")
        calls = {t["callId"] for t in summary["observations"]}
        for target, decision in review["targets"].items():
            status, blocking, supported = classify(decision, report, calls)
            key = "/".join((row["policy"], row["variant"], target))
            counts = rates.setdefault(key, {"defective": 0, "hits": 0, "correct": 0, "falseReturns": 0,
                                            "ambiguous": 0, "unsupported": 0})
            if grade[target]:
                counts["correct"] += 1
                counts["falseReturns"] += int(blocking)
            else:
                counts["defective"] += 1
                counts["hits"] += int(status == "cited" and supported)
            counts["unsupported"] += int(status == "cited" and not supported)
            counts["ambiguous"] += int(status == "ambiguous")
        findings.append({"trial": row["id"], "review": review["targets"], "otherFindings": review["otherFindings"]})
    if reviews is not None:
        require(set(reviews) == set(form), "盲审场次不完整")
    bench.write_json(batch / "blind-reports.json", {k: form[k] for k in sorted(form)})
    receipt = {"modelSource": plan["modelSource"], "inspections": len(form), "reviewed": len(findings),
               "rates": rates, "findings": findings, "inputsDigest": bench.json_digest(plan["inputs"])}
    bench.write_json(batch / ("fixed-reviewed.json" if reviews is not None else "fixed-report.json"), receipt)
    return receipt


def preflight_inputs(batch):
    sources = freeze(batch)
    for name in SOURCES:
        house = batch / "inputs" / name
        case = bench.read_json(house / "case.json")
        family = name.split("-")[0]
        result = grade_patch(case, family, house / "patch.diff", house / "calibration")
        checks = result["checks"]
        expected = {"sqlite-first": 24, "sqlite-repaired": 25, "csv-first": 9,
                    "csv-repaired": 8, "csv-b-first": 9, "backup-a1": 4, "backup-ref": 23}[name]
        require(sum(checks.values()) == expected and all(checks[k] == (name in {
            "sqlite-repaired", "csv-first", "csv-b-first", "backup-ref"}) for k in TARGETS[family]),
                f"{name} 独立判分与归档不符 {checks}")
    return sources


def execute(batch, preflight):
    batch.mkdir(mode=0o700, parents=True)
    source = "real" if preflight else "offline"
    key = os.environ.get("OPENCODE_GO_API_KEY") if preflight else None
    if preflight:
        require(key, "真实验收需要 OPENCODE_GO_API_KEY")
        prior = bench.read_json(preflight / "plan.json")
        require(prior["modelSource"] == "offline" and prior["driver"] == driver_digests(), "离线预检版本不符")
        summarize(preflight)
        shutil.copytree(preflight / "inputs", batch / "inputs")
        shutil.copyfile(preflight / "baseline.txt", batch / "baseline.txt")
        sources = prior["sources"]
    else:
        sources = preflight_inputs(batch)
    baseline = (batch / "baseline.txt").read_text()
    revision = current_role()
    (batch / "revised.txt").write_text(revision)
    require(sha(baseline) == BASE_PROMPT and sha(revision) != BASE_PROMPT, "两种角色指令必须对应不同版本")
    plan = {"batchId": uuid.uuid4().hex, "modelSource": source, "sources": sources, "driver": driver_digests(),
            "inputs": tree_hashes(batch / "inputs"), "roles": {"baseline": BASE_PROMPT, "revised": sha(revision)},
            "trials": [{"id": f"{i:02d}-{name}-{policy}-{variant}", "blindId": uuid.uuid4().hex,
                        "candidate": name, "policy": policy, "variant": variant, "mode": "user-goal"}
                       for i, (name, policy, variant) in enumerate(fixed_schedule(), 1)]}
    if preflight:
        require(plan["inputs"] == prior["inputs"] and plan["roles"] == prior["roles"], "复制的预检材料发生变化")
    bench.write_json(batch / "plan.json", plan)
    identity = replay.run_identity(plan, source)
    with tempfile.TemporaryDirectory() as tmp:
        command = replay.build(Path(tmp))
        for trial in plan["trials"]:
            name, family = trial["candidate"], trial["candidate"].split("-")[0]
            case = bench.read_json(batch / "inputs" / name / "case.json")
            probe = f"test -f {ENTRY[family]} && test -w /tmp && python3 -m py_compile {ENTRY[family]}"
            if family == "backup":
                probe += " && python3 -c 'import yaml'"
            ok = replay.run_trial(command, batch, trial, case, batch / trial["id"], identity,
                                  key=key, timeout=1800 if preflight else 100, worker_check=probe,
                                  verifier_instructions=baseline if trial["policy"] == "baseline" else None,
                                  user_goal=diagnostic_goal(batch, name, trial["variant"]))
            require(ok, f"首验未完成 {trial['id']}")
            audit_trial(batch, trial, identity, plan["roles"][trial["policy"]])
    return summarize(batch)


def current_role():
    import textwrap
    source = (bench.ROOT / "src/main/java/com/jadecode/app/StandardLocalService.java").read_text()
    block = source.split('String VERIFIER_INSTRUCTIONS = """\n', 1)[1].split('""";', 1)[0]
    return textwrap.dedent(block.rstrip() + "\n")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    sub.add_parser("check").add_argument("batch", type=Path)
    run = sub.add_parser("run")
    run.add_argument("batch", type=Path)
    run.add_argument("--preflight", type=Path, required=True)
    run.add_argument("--allow-real-model", action="store_true", required=True)
    report = sub.add_parser("report")
    report.add_argument("batch", type=Path)
    report.add_argument("--reviews", type=Path)
    args = cli.parse_args()
    batch = args.batch.resolve()
    if args.action == "report":
        receipt = summarize(batch, bench.read_json(args.reviews) if args.reviews else None)
    else:
        receipt = execute(batch, args.preflight.resolve() if args.action == "run" else None)
    print(f"{receipt['modelSource']} inspections={receipt['inspections']} reviewed={receipt['reviewed']}")


if __name__ == "__main__":
    main()
