"""只读复核原生回执与不可变历史。对照资格、执行终态和独立判分分别展示。"""
import sqlite3
from collections import Counter
from itertools import combinations
from pathlib import Path

from eval.engine.archive import message_path
from eval.engine.files import file_digest, json_digest, read_json
from eval.reports.trial import report as trial_report

from . import checkpoint, observations, plan


def _restore(directory, source, sandbox, observed):
    receipt = read_json(directory / "restore.json")
    if (receipt["databaseId"] != observed["databaseId"] or receipt["databaseId"] == sandbox["databaseId"]
            or receipt["sourceDatabaseId"] != sandbox["databaseId"]
            or any(receipt[key] != sandbox[key] for key in ("sessionId", "taskId", "runId", "workspace", "schemaVersion"))):
        raise ValueError("数据库身份或恢复现场与原件不符")
    image = sandbox["image"]
    if bool(receipt["image"]) != bool(image) or image and any(
            receipt["image"][key] != image[key] for key in ("imageId", "baseImageId", "sha256")):
        raise ValueError("装载镜像与封存镜像不一致")
    cleanup = read_json(directory / "cleanup.json")
    if cleanup["status"] != "CLEANED" or cleanup.get("errors"):
        raise ValueError("分支物理资源未清理完成")
    environments = [(run["id"], item) for run in observed["runs"] if run["session_id"] == source["sessionId"]
                    for item in run["environments"]]
    if (directory / "seed.json").exists():
        seed = read_json(directory / "seed.json")
        if (not image or seed["status"] != "ACTIVE" or seed["sessionId"] != source["sessionId"]
                or not environments or seed["runId"] != environments[0][0] or seed["imageId"] != image["imageId"]
                or seed["baseImageId"] != image["baseImageId"]
                or seed["registrationId"] == image.get("physicalRegistrationId")
                or any(seed[key] == image[key] for key in ("dockerId", "containerName", "registrationId"))):
            raise ValueError("容器初始化回执错误")
        for _, item in environments:
            if (item["definition"] != image["definition"]
                    or any(seed[key] != item[key] for key in ("dockerId", "registrationId", "containerName"))):
                raise ValueError("试次中途丢失或替换了已恢复的容器")
        observed["seed"] = seed
    elif image and environments:
        raise FileNotFoundError("原 Session 已使用容器但没有恢复回执")


def _policy(directory, branch, prefix):
    policy = read_json(directory / "policy.json")
    memory = policy["taskMemory"]
    selected = plan.memory(branch)
    ceiling = prefix["version"] if selected["version"] == "FIXED" else None
    if (policy["id"] != branch["id"] or any(memory[key] != value for key, value in selected.items())
            or memory.get("maxVersion") != ceiling
            or policy["contextCompactor"]["component"] != plan.compactor(branch)):
        raise ValueError("实际干预与声明不符")
    hidden = selected["visibility"] == "HIDDEN"
    for event in memory["events"]:
        if event["operation"] in ("REPLAY", "READ"):
            redacted = event["operation"] == "REPLAY" and event.get("redacted") is True
            eligible = (not hidden or redacted) and (not ceiling or event["version"] <= ceiling)
            if event["allowed"] != eligible:
                raise ValueError("记忆历史重放或读取策略偏离声明")
        if event["operation"] == "SELECT" and event.get("selectedVersion") != min(
                event["version"], ceiling or event["version"]):
            raise ValueError("实际选择的 Task 版本不符合声明")
    return policy, ceiling


def _review(directory, trial, branch, source, prefix, root, through, expected):
    actual = checkpoint.artifacts(directory)
    if trial["artifacts"].keys() - actual.keys():
        raise FileNotFoundError("试次缺少已登记的文件")
    if actual != trial["artifacts"]:
        raise ValueError("试次归档摘要不一致")
    case = source["case"]
    first = source["afterMessage"] + 1
    manifest = read_json(directory / "manifest.json")
    original = read_json(root / "manifest.json")
    if (manifest["trialId"] != trial["trialId"] or manifest["case"] != case or manifest["agent"] != "jade"
            or manifest["profile"] != {"checkpointId": source["id"], "branchId": branch["id"]}
            or manifest["criteria"] != original["criteria"]):
        raise ValueError("试次身份、题目或判据发生变化")
    receipts = [read_json(message_path(root, n)) for n in range(1, first)]
    last = checkpoint.assert_messages(directory, case, first, through, source["taskId"], source["workspace"],
                                      inherited=receipts)
    suffix = [read_json(message_path(directory, n)) for n in range(first, last["number"] + 1)]
    baseline = read_json(root / "effective.json")
    effective = read_json(directory / "effective.json")
    plan.verify_selection(branch, effective)
    delta = plan.verify_settings(branch, baseline["settings"], effective["settings"])
    if (effective["budgets"] != expected["budgets"] or delta != expected["settingsDiff"]
            or effective["settings"] != read_json(directory / "service.json")):
        raise ValueError("分支生效配置或角色预算与预检不同")
    policy, ceiling = _policy(directory, branch, prefix)
    observed = observations.suffix(directory, source, prefix, effective, policy, ceiling)
    if [run["id"] for run in observed["runs"]] != [r["native"]["runId"] for r in suffix]:
        raise ValueError("新增 Run 与消息序列不一致")
    if policy["outboundNamespace"] != observed["databaseId"]:
        raise ValueError("出站命名空间与派生库身份不一致")
    _restore(directory, source, read_json(root / "sandbox.json"), observed)
    grade = _grade(directory)
    grade["stages"] = [entry for entry in grade["stages"] if first <= entry["number"] <= through]
    for row in grade["stages"]:
        if row["status"] in ("NOT_REACHED", "CAPTURE_ERROR") and any(
                m["number"] == row["number"] and m["status"] == "COMPLETED" for m in suffix):
            raise FileNotFoundError("已完成消息缺少对应阶段交付")
    inputs = [i for r in observed["runs"] for i in r["inputs"] if i["attempts"]]
    if "taskMemory" in branch.get("interventions", {}):
        if not inputs or not inputs[0]["version"]:
            raise FileNotFoundError("首个实际请求没有可核对的 Task 目录")
        if inputs[0]["version"] < prefix["version"] or ceiling and inputs[0]["version"] != ceiling:
            raise ValueError("首个实际请求没有取得约定的 Task 起点版本")
    return {**observed, "settingsDiff": delta, "budgets": effective["budgets"],
            "conditionSha256": json_digest(effective["interventions"]),
            "requestIds": [m["requestId"] for m in suffix], "outcome": grade, "policy": policy,
            "compactorInvoked": bool(policy["contextCompactor"]["calls"])}


def _grade(directory):
    result = trial_report(directory)
    criteria = read_json(directory / "manifest.json")["criteria"]
    for stage in result["stages"]:
        if "grade" in stage and read_json(directory / stage["grade"])["criteria"] != criteria:
            raise ValueError("阶段判据与试次原件不同")
    return result


def _identities(trials):
    owners = {}
    for trial in trials:
        if trial["validity"] != "VALID":
            continue
        keys = [("Trial", trial["trialId"]), ("数据库", trial["databaseId"])]
        if "policy" in trial:
            keys.append(("出站", trial["policy"]["outboundNamespace"]))
        keys.extend(("外部请求", value) for value in trial["requestIds"])
        if "seed" in trial:
            keys.extend((key, trial["seed"][key]) for key in ("dockerId", "containerName", "registrationId"))
        for key in keys:
            other = owners.setdefault(key, trial)
            if other is not trial:
                for entry in (trial, other):
                    entry.update(validity="INVALID", reason=f"多个试次复用{key[0]}身份")


def _starting_inputs(trials):
    observed = [t for t in trials if t["validity"] == "VALID" and t["firstInput"]]
    comparable = [t for t in observed if "execution.toolResultExcerptChars" not in t["settingsDiff"]
                  and not any(g["precedingTurnId"] is None for g in t["runs"][0]["executor"]["generations"])]
    conditions = {}
    for trial in observed:
        conditions.setdefault(trial["conditionSha256"], []).append(trial)
    comparisons = [(observed, "instructionsAndToolsSha256"), (comparable, "contextSha256")]
    comparisons.extend((group, "fullSha256") for group in conditions.values())
    for group, field in comparisons:
        if len({t["firstInput"][field] for t in group}) > 1:
            for trial in group:
                trial.update(validity="INVALID", reason=f"首条 Executor 输入存在未解释的差异（{field}）")


def report(output):
    output = Path(output).resolve(strict=True)
    experiment = plan.load(output / "experiment.json")
    root = Path(experiment["checkpoint"])
    source = checkpoint.inspect(root)
    run = read_json(output / "run.json")
    if (source["id"] != run["checkpointId"] or file_digest(root / checkpoint.MANIFEST) != run["checkpointSha256"]
            or file_digest(output / "experiment.json") != run["experimentSha256"]):
        raise ValueError("实验声明或检查点与实际执行记录不同")
    prefix = observations.prefix(root, source["taskId"], read_json(root / "drain.json"))
    grade = _grade(root)
    grade["stages"] = [row for row in grade["stages"] if row["number"] <= source["afterMessage"]]
    prefix["outcome"] = grade
    through = plan.validate(experiment, source, run["build"])
    checks = {}
    if run.get("preflightSha256"):
        path = output / "preflight.json"
        if file_digest(path) != run["preflightSha256"]:
            raise ValueError("预检结果摘要不一致")
        prepared = read_json(path)
        checks = {entry["id"]: entry for entry in prepared["branches"]}
        if prepared["throughMessage"] != through or list(checks) != [b["id"] for b in experiment["branches"]]:
            raise ValueError("预检条件与计划不符")
    schedule = list(plan.schedule(experiment))
    if len(run["trials"]) > len(schedule):
        raise ValueError("多出计划外的试次")
    rows = []
    for index, (number, branch) in enumerate(schedule):
        row = {"branchId": branch["id"], "round": number, "validity": "UNCONFIRMED"}
        rows.append(row)
        if index >= len(run["trials"]):
            row["reason"] = run.get("error", "尚未执行")
            continue
        trial = run["trials"][index]
        row.update(path=trial["path"], trialId=trial.get("trialId"))
        try:
            if (trial["round"], trial["branchId"]) != (number, branch["id"]):
                raise ValueError("试次实际顺序与计划不符")
            directory = output / trial["path"]
            if directory.resolve(strict=True) != directory or not directory.is_relative_to(output) or directory == output:
                raise ValueError("试次目录不属于当前实验")
            if trial.get("error"):
                row["reason"] = trial["error"]
                seed = directory / "seed.json"
                if seed.is_file() and read_json(seed)["status"] == "FAILED":
                    row.update(validity="INVALID", reason=read_json(seed).get("reason", row["reason"]))
                continue
            if "artifacts" not in trial or not checks:
                row["reason"] = "预检或试次回执尚未封存"
                continue
            row.update(_review(directory, trial, branch, source, prefix, root, through, checks[branch["id"]]))
            row["validity"] = "VALID"
        except (FileNotFoundError, KeyError, sqlite3.Error, OSError) as error:
            row["reason"] = str(error)
        except (ValueError, TypeError, IndexError) as error:
            row.update(validity="INVALID", reason=str(error))
    _identities(rows)
    _starting_inputs(rows)
    width = len(experiment["branches"])
    complete = [rows[i]["round"] for i in range(0, len(rows), width)
                if all(item["validity"] == "VALID" for item in rows[i:i + width])]
    return {"id": experiment["id"], "question": experiment.get("question"),
            "checkpointId": source["id"], "prefix": prefix, "trials": rows,
            "pairs": _pairs(experiment["branches"], rows),
            "byBranch": [_aggregate(branch["id"], rows, complete) for branch in experiment["branches"]],
            "planned": len(rows), "executed": len(run["trials"]), "validRounds": complete,
            "validity": dict(Counter(row["validity"] for row in rows))}


def _pairs(branches, rows):
    valid = {b["id"]: set() for b in branches}
    for trial in rows:
        if trial["validity"] == "VALID":
            valid[trial["branchId"]].add(trial["round"])
    return [{"left": a, "right": b, "validRounds": sorted(valid[a] & valid[b])}
            for a, b in combinations(valid, 2)]


def _aggregate(identifier, rows, complete):
    trials = [row for row in rows if row["branchId"] == identifier]
    valid = [row for row in trials if row["validity"] == "VALID"]
    paired = [row for row in valid if row["round"] in complete]
    return {"branchId": identifier, "planned": len(trials), "valid": len(valid), "paired": len(paired),
            "pairedOutcomes": dict(Counter(row["outcome"]["status"] for row in paired)),
            "pairedWorkMs": sum(row["workMs"] for row in paired),
            "pairedUsage": observations.combined_usage([row["usage"] for row in paired])}
