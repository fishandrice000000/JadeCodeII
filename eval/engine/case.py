"""Resolve a case against pinned inputs before starting an agent."""
import hashlib
import json
import os
from pathlib import Path

from .files import json_digest, read_json
from .workspace import git


def resolve_path(config, value):
    return (config.parent / value).resolve(strict=True)


def swebench_instance(dataset, instance_id):
    instance = next((row for row in json.loads(dataset) if row["instance_id"] == instance_id), None)
    if instance is None:
        raise ValueError("本地 SWE-bench 数据集中没有配置的 instanceId")
    return instance


def run_count(case):
    return sum(map(len, case["sessions"]))


def read_case(path):
    path = path.resolve(strict=True)
    case = read_json(path)
    case["repository"] = str(resolve_path(path, case["repository"]))
    grader = case["grader"]
    if grader["kind"] == "swebench":
        dataset = resolve_path(path, grader["datasetFile"])
        grader["datasetFile"] = str(dataset)
        content = dataset.read_bytes()
        actual_digest = hashlib.sha256(content).hexdigest()
        if grader.get("datasetSha256", actual_digest) != actual_digest:
            raise ValueError("SWE-bench 数据与题目配置的摘要不符")
        grader["datasetSha256"] = actual_digest
        if "python" in grader:
            # 保留 venv 可执行文件自身的路径，避免解析符号链接后绕过虚拟环境。
            python = Path(os.path.abspath(path.parent / grader["python"]))
            if not python.is_file():
                raise ValueError(f"找不到 SWE-bench 的 Python: {python}")
            grader["python"] = str(python)
        instance = swebench_instance(content, grader["instanceId"])
        case["baseCommit"] = instance["base_commit"]
        case["sessions"] = [[instance["problem_statement"]]]
        case["goalRuns"] = [1]
        case["requireVerification"] = True
    elif grader["kind"] == "command":
        command = grader["command"]
        if not isinstance(command, list) or not command or not all(isinstance(arg, str) for arg in command):
            raise ValueError("grader.command 必须为非空的字符串数组")
        grader["command"] = [arg.replace("{caseDir}", str(path.parent)) for arg in command]
    else:
        raise ValueError("grader.kind 必须为 command 或 swebench")
    grader["files"] = [str(resolve_path(path, item.replace("{caseDir}", str(path.parent))))
                       for item in grader.get("files", [])]
    sessions = case["sessions"]
    if not isinstance(sessions, list) or not sessions or any(
            not isinstance(prompts, list) or not prompts
            or any(not isinstance(prompt, str) or not prompt.strip() for prompt in prompts)
            for prompts in sessions):
        raise ValueError("sessions 必须为非空的 Session 数组，每段包含非空的消息数组")
    goal_runs = case.get("goalRuns", [])
    if (not isinstance(goal_runs, list)
            or any(type(run) is not int or not 1 <= run <= run_count(case) for run in goal_runs)
            or goal_runs != sorted(set(goal_runs))):
        raise ValueError("goalRuns 必须按升序列出需要设置 /goal 的不同 Run 序号")
    checkpoints = case.get("gradeAfterRuns", [])
    if (not isinstance(checkpoints, list)
            or any(type(run) is not int or not 1 <= run < run_count(case) for run in checkpoints)
            or checkpoints != sorted(set(checkpoints))
            or (checkpoints and grader["kind"] != "command")):
        raise ValueError("gradeAfterRuns 必须按升序列出不同的中间 Run 序号，使用命令判分")
    if not isinstance(case["goal"], str) or not case["goal"].strip():
        raise ValueError("goal 必须为非空字符串")
    if "publishAfterSession" in case:
        after = case["publishAfterSession"]
        if type(after) is not int or not 1 <= after < len(sessions):
            raise ValueError("publishAfterSession 必须指向最终 Session 之前的一个 Session")
    case["baseCommit"] = git(case["repository"], "rev-parse", "--verify", "--end-of-options",
                             case["baseCommit"] + "^{commit}").decode().strip()
    if provenance := case.get("provenance"):
        if (case["baseCommit"] != provenance["starterCommit"] or case["image"] != provenance["executionImageId"]
                or json_digest(sessions) != provenance["promptsSha256"]):
            raise ValueError("起始提交、执行镜像或题面与准备清单不一致")
    return case
