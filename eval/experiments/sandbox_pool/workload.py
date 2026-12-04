"""Fixed inputs, scripted tool calls and an independent SDK contract check."""
import hashlib
import itertools
import shutil
import subprocess
import sys
from dataclasses import dataclass

from eval.engine.files import EVAL, local_environment, write_json
from eval.grading.runner import run_grader
from eval.testing.fixtures import reply, tool

SDK = EVAL / "cases/sandbox-sdk"
TOOLS = ("read_file", "grep", "shell")
SCENARIOS = ("sdk", *TOOLS, "concentrated", "mixed", "unique")


@dataclass(frozen=True)
class Call:
    root: int
    tool: str


@dataclass(frozen=True)
class Run:
    session: int
    calls: tuple
    warmup: bool = False


def workload(scenario, smoke=False):
    if scenario in TOOLS:
        call = Call(0, scenario)
        return [Run(0, (call,), True), Run(1, (call,))]
    if scenario == "sdk":
        per_run = 2 if smoke else 5
        return [Run(n % 3, tuple(Call((n + j) % 2, TOOLS[(n + j) % 3]) for j in range(per_run)))
                for n in range(6)]
    size = 10 if smoke else 30
    if scenario == "unique":
        roots = range(size)
    elif scenario == "concentrated":
        roots = [i % 2 for i in range(size)]
    elif scenario == "mixed":
        roots = [2 + i // 5 if i % 5 == 4 else i % 2 for i in range(size)]
    else:
        raise ValueError(scenario)
    return [Run(i % 2, tuple(Call(root, "read_file") for root in roots[start:start + 5]))
            for i, start in enumerate(range(0, size, 5))]


def marker(root):
    return f"SDK_FIELD_{root:04d}"


def fixture_content(root):
    return f"field={marker(root)}\nversion=2\n"


def repository_files(root):
    return {"contract.txt": fixture_content(root),
            **{f"module-{i}.txt": f"public interface Endpoint{i} {{}}\n" * 32 for i in range(32)}}


def expected_output(call):
    if call.tool == "grep":
        return "contract.txt:1:field=" + marker(call.root)
    if call.tool == "shell":
        entries = [f"{hashlib.sha256(content.encode()).hexdigest()}  {name}\n"
                   for name, content in sorted(repository_files(call.root).items())]
        return hashlib.sha256("".join(entries).encode()).hexdigest()
    return "field=" + marker(call.root)


def tool_reply(call, directory):
    args = {"workdir": str(directory)}
    if call.tool == "grep":
        args["pattern"] = marker(call.root)
    elif call.tool == "shell":
        args["command"] = "LC_ALL=C sh -c 'sha256sum contract.txt module-*.txt | sha256sum'"
    else:
        args["path"] = "contract.txt"
    return tool(call.tool, **args)


def prepare(directory, runs, sdk):
    workspace = directory / "workspace"
    workspace.mkdir()
    if sdk:
        shutil.copyfile(SDK / "starter.py", workspace / "adapter.py")
    roots = {}
    for call in itertools.chain.from_iterable(run.calls for run in runs):
        if call.root in roots:
            continue
        path = directory / f"repository-{call.root}"
        path.mkdir()
        for name, content in repository_files(call.root).items():
            (path / name).write_text(content)
        subprocess.run(["git", "init", "-q", str(path)], check=True)
        roots[call.root] = path
    requests = {}
    for n, run in enumerate(runs, 1):
        turns = [tool_reply(call, roots[call.root]) for call in run.calls]
        if sdk and n == len(runs):
            turns.append(tool("write_file", path="adapter.py", content=(SDK / "reference.py").read_text()))
        turns.append(reply({"type": "text", "text": "完成"}))
        requests.update({f"mr-run-{n}-t{i}": value for i, value in enumerate(turns, 1)})
    write_json(directory / "model.json", {"requests": requests})
    template = directory / "scripted.json"
    write_json(template, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": "model.json"}})
    return workspace, roots, template


def check_contract(workspace, log):
    """Run the SDK case's host-side judge in the timed delivery window."""
    code = run_grader([sys.executable, "-I", "-B", str(SDK / "grade.py")], workspace, log, local_environment(), 10)
    if code != 0:
        raise ValueError(f"SDK contract grader exited {code}, see {log}")
