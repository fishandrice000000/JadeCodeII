"""读取封闭的分支声明，核对基础实现与分支实际设置。"""
import copy
import json
import re
from contextlib import closing
from pathlib import Path

from eval.agents.jade.metrics import open_trace
from eval.engine.case import run_count
from eval.engine.files import EVAL, ROOT, driver_digest, file_digest, json_digest, read_json


def _distinct(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError(f"重复的实验字段 {name}")
        result[name] = value
    return result


def _keys(obj, allowed, label):
    if not isinstance(obj, dict) or set(obj) - set(allowed):
        raise ValueError(f"{label} 须为对象，仅允许 {', '.join(allowed)}")


def _identity(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,79}", value):
        raise ValueError("实验和分支 id 必须以字母或数字开头，最多 80 个字符")


def memory(branch):
    return branch.get("interventions", {}).get("taskMemory", {"visibility": "VISIBLE", "version": "LATEST"})


def compactor(branch):
    return branch.get("components", {}).get("contextCompactor", "standard")


def _check_branch(branch):
    _keys(branch, ("id", "settings", "components", "interventions"), "分支")
    _identity(branch.get("id"))
    _keys(branch.get("interventions", {}), ("taskMemory",), "干预")
    _keys(branch.get("components", {}), ("contextCompactor",), "组件")
    mode = memory(branch)
    _keys(mode, ("visibility", "version"), "Task 记忆")
    if mode.get("visibility") not in ("VISIBLE", "HIDDEN") or mode.get("version") not in ("FIXED", "LATEST"):
        raise ValueError("taskMemory 需声明 visibility=VISIBLE/HIDDEN、version=FIXED/LATEST")
    if compactor(branch) not in ("standard", "retain-none"):
        raise ValueError("未知 contextCompactor")
    settings = branch.get("settings", {})
    if not isinstance(settings, dict):
        raise ValueError("settings 必须使用点路径声明")
    # 支持的具体叶节点和正数、窗口约束由 Java 配置解析器与预算推导再次核对。
    for key, value in settings.items():
        if (not re.fullmatch(r"(execution|taskMaintenance)\.[a-zA-Z]+|execution\.maxOutputTokens\.(executor|verifier)", key)
                or type(value) is not int or not 0 <= value <= 2147483647):
            raise ValueError(f"仅允许覆盖执行与维护设置中的非负整数，收到 {key}")
    if compactor(branch) == "retain-none" and "execution.retainedCompleteTurns" in settings:
        raise ValueError("retain-none 与 retainedCompleteTurns 同时指定会覆盖同一个选择")
    if "execution.compactionThresholdPercent" in settings and "execution.compactionThresholdTokens" in settings:
        raise ValueError("压缩阈值不能同时使用比例和绝对数")


def load(path):
    plan = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_distinct)
    return normalize(plan, path.parent)


def normalize(declaration, parent):
    plan = copy.deepcopy(declaration)
    _keys(plan, ("id", "question", "checkpoint", "repeat", "order", "continuation", "branches"), "实验")
    _identity(plan.get("id"))
    if "question" in plan and (not isinstance(plan["question"], str) or not plan["question"].strip()):
        raise ValueError("实验问题必须为非空文本")
    if not isinstance(plan.get("checkpoint"), str) or not plan["checkpoint"].strip():
        raise ValueError("缺少检查点路径")
    plan["checkpoint"] = str((parent / plan["checkpoint"]).resolve(strict=True))
    if type(plan.setdefault("repeat", 1)) is not int or plan["repeat"] < 1:
        raise ValueError("repeat 必须为正整数")
    if plan.setdefault("order", "alternating") not in ("alternating", "fixed"):
        raise ValueError("顺序只能为 alternating 或 fixed")
    _keys(plan.setdefault("continuation", {}), ("throughMessage",), "后续执行")
    through = plan["continuation"].setdefault("throughMessage", None)
    if through is not None and (type(through) is not int or through < 1):
        raise ValueError("throughMessage 必须为正整数")
    if not isinstance(plan.get("branches"), list) or len(plan["branches"]) < 2:
        raise ValueError("对照至少需要两个分支")
    ids = set()
    for branch in plan["branches"]:
        _check_branch(branch)
        if branch["id"] in ids:
            raise ValueError(f"重复的分支 id {branch['id']}")
        ids.add(branch["id"])
    return plan


def schedule(plan):
    for index in range(plan["repeat"]):
        branches = plan["branches"]
        if plan["order"] == "alternating" and index % 2:
            branches = reversed(branches)
        for branch in branches:
            yield index + 1, branch


def fingerprint():
    def digest(files):
        return json_digest({f.relative_to(ROOT).as_posix(): file_digest(f) for f in files if f.is_file()})

    worker = [f for f in sorted((ROOT / "worker").iterdir())
              if f.name in ("go.mod", "go.sum", "Dockerfile", "Dockerfile.proxy")
              or (f.suffix == ".go" and not f.name.endswith("_test.go"))]
    base = [ROOT / "pom.xml", *sorted((ROOT / "src/main").rglob("*")), *worker,
            ROOT / "src/test/java/com/jadecode/acceptance/BenchmarkServiceSettings.java"]
    extensions = [*sorted((EVAL / "fork").glob("*.py")), *sorted((EVAL / "java/fork").rglob("*.java")),
                  EVAL / "experiments/compaction.py"]
    return {"core": digest(base), "extensions": digest(extensions), "driver": driver_digest()}


def validate(plan, checkpoint, build):
    for key in ("core", "compiledCore", "dependencies"):
        if checkpoint["build"].get(key) != build.get(key) or not build.get(key):
            raise ValueError(f"检查点与当前基础构建不一致，须重新封存 ({key})")
    count = run_count(checkpoint["case"])
    end = plan["continuation"]["throughMessage"] or count
    if not checkpoint["afterMessage"] < end <= count:
        raise ValueError("后续消息超出原题范围或未越过检查点")
    check_evidence(plan, checkpoint)
    return end


def check_evidence(plan, checkpoint):
    # 有无记忆对照需要共同现场确实含有可供该工作区使用的条目。
    declared = [b for b in plan["branches"] if "taskMemory" in b.get("interventions", {})]
    with closing(open_trace(Path(plan["checkpoint"]) / "trace.sqlite")) as db:
        if declared:
            row = db.execute("""SELECT v.memory FROM task_versions v JOIN tasks t
                            ON t.id=v.task_id AND t.current_version=v.version WHERE t.id=?""",
                             (checkpoint["taskId"],)).fetchone()
            if not row or not any(item["workspace"] in (None, checkpoint["workspace"]) for item in json.loads(row[0])):
                raise ValueError("检查点没有对目标 Workspace 可见的记忆条目")
        if db.execute("""SELECT count(*) FROM sqlite_schema WHERE type='trigger'
                         AND name GLOB 'benchmark_compaction_*'""").fetchone()[0] != 3:
            raise ValueError("检查点缺少分叉需要的压缩采集证据")


def _flatten(obj, root=""):
    for name, value in obj.items():
        path = root + name
        if isinstance(value, dict):
            yield from _flatten(value, path + ".")
        else:
            yield path, value


def differences(base, actual):
    before = dict(_flatten(base))
    after = dict(_flatten(actual))
    return {key: {"before": before.get(key), "after": after.get(key)}
            for key in sorted(before.keys() | after.keys()) if before.get(key) != after.get(key)}


def verify_settings(branch, prefix, actual):
    delta = differences(prefix, actual)
    # 状态根按试次独立。其余值必须逐项符合显式声明，包括可能影响多个角色的窗口设置。
    delta.pop("stateDirectory", None)
    settings = branch.get("settings", {})
    unexpected = delta.keys() - settings.keys()
    if unexpected:
        raise ValueError("未声明的服务配置变化 " + ", ".join(sorted(unexpected)))
    values = dict(_flatten(actual))
    if any(values.get(key) != value for key, value in settings.items()):
        raise ValueError("实际服务配置没有应用分支声明")
    if "execution.compactionThresholdPercent" in settings and "execution.compactionThresholdTokens" in values:
        raise ValueError("服务的绝对压缩阈值会覆盖比例，无法进行比例对照")
    return delta


def preflight(checkpoint, checkpoint_dir, branch, effective):
    baseline = read_json(checkpoint_dir / "effective.json")
    actual = effective["settings"]
    delta = verify_settings(branch, baseline["settings"], actual)
    verify_selection(branch, effective)
    model = actual["model"]
    if model["type"] == "scripted":
        with closing(open_trace(checkpoint_dir / "trace.sqlite")) as db:
            expected = db.execute("SELECT model_source FROM service_state WHERE singleton=1").fetchone()[0]
        if expected != "script:" + file_digest(Path(model["scriptFile"])):
            raise ValueError("模型脚本摘要与共同前缀不符")
    return {"id": branch["id"], "settingsDiff": delta, "settings": actual, "budgets": effective["budgets"],
            "budgetDiff": differences(baseline["budgets"], effective["budgets"]),
            "components": {"contextCompactor": compactor(branch)}, "taskMemory": memory(branch)}


def verify_selection(branch, effective):
    actual = effective["interventions"]
    if (effective["id"] != branch["id"] or actual["settings"] != branch.get("settings", {})
            or actual["components"] != {"contextCompactor": compactor(branch)}
            or any(actual["taskMemory"][key] != value for key, value in memory(branch).items())):
        raise ValueError("服务实际展开的条件与分支声明不同")
