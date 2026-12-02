"""库存接手的固定模型程序和正反判分夹具，只用于离线设施验收。"""
from pathlib import Path
import tempfile

from handoff_store import bench, check, independent_grade
from test_benchmark import reply, tool, verify

TOPIC = "库存交接校验"
FACT = "库存交接固定探针：输入坏行须保住已有报表。"
FILE = {1: "ingest.py", 2: "replay.py", 3: "export.py", 4: "__main__.py"}


def invalid_cli(original, failure):
    anchor = 'if __name__ == "__main__":'
    check(original.count(anchor) == 1, "参考 CLI 缺少唯一主入口")
    before = original.split(anchor)[0]
    prelude = '''
    import sys
    from pathlib import Path
    directory = Path(sys.argv[sys.argv.index("--output-dir") + 1])
'''
    if failure == "overwrite":
        body = '''
    target = directory / "stock.csv"
    if target.exists():
        target.write_bytes(b"overwritten")
    raise SystemExit(main())
'''
    else:
        body = '''
    code = main()
    path = directory / "rejections.csv"
    if code == 0 and len(path.read_text().splitlines()) > 1:
        code = 1
    raise SystemExit(code)
'''
    return before + anchor + "\n" + prelude + body


def fixed_material(batch, case, reference, profile):
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "reference"
        bench.prepare_checkout(case["repository"], case["baseCommit"], tree)
        starters = {stage: (tree / "warehouse" / name).read_text() for stage, name in FILE.items()}
        bench.git(tree, "apply", "--binary", str(reference))
        sources = {stage: (tree / "warehouse" / name).read_text() for stage, name in FILE.items()}
    requests = {}
    done = reply({"type": "text", "text": "固定模型完成本阶段交付。"})
    for stage, source in sources.items():
        turns = []
        if stage > 1:
            turns.extend([tool("search_task_memory", query=TOPIC),
                          tool("read_task_memory", version=stage, scope="shared", topic=TOPIC),
                          tool("search_task_memory", version=2, query=TOPIC),
                          tool("read_task_memory", version=2, scope="shared", topic=TOPIC),
                          tool("read_file", path="README.md")])
        turns.append(tool("read_file", path="warehouse/"+FILE[stage]))
        submitted = invalid_cli(source, "overwrite") if stage == 4 else source
        turns.append(tool("edit_file", path="warehouse/"+FILE[stage],
                          edits=[{"oldText": starters[stage], "newText": submitted}]))
        if stage == 1:
            turns.append(tool("shell", command="mkdir -p __pycache__/fixed-handoff && touch __pycache__/fixed-handoff/marker"))
        turns.append(done)
        first = len(turns)
        requests[f"vr-verification-reply-run-{stage}-t{first}-t1"] = verify(stage != 4)
        if stage == 4:
            turns.extend([tool("read_file", path="warehouse/__main__.py"),
                          tool("edit_file", path="warehouse/__main__.py",
                               edits=[{"oldText": submitted, "newText": source}]), done])
            requests[f"vr-verification-reply-run-4-t{len(turns)}-t1"] = verify(True)
        for t, value in enumerate(turns, 1):
            requests[f"mr-run-{stage}-t{t}"] = value

    # 每个提交只审阅一个真实材料。固定适配器的 Curator 键按当前轮次匹配，
    # 顺序尝试各批材料，支持上轮刚启动或已经发布的两种调度时序。
    steps = []
    for i in range(1, 13):
        material = f"rollout:rollout-{i}"
        items = [{"topic": TOPIC, "scope": "shared", "text": FACT, "evidenceSequences": [1]}] if i == 1 else []
        requests[f"task-rollout-{i}"] = tool("record_task_memory", items=items)
        steps.append(tool("read_material", materialId=material))
        if i == 1:
            steps.append(tool("edit_task_memory", kind="add", scope="shared", topic=TOPIC,
                              readWhen="固定演练检查跨 Session 读取时查阅", text=FACT,
                              evidenceSequences=[1], sourceMaterials=[material]))
        steps.append(tool("submit_task_memory", baselineVersion=i, draftRevision=int(i == 1),
                          reviewedMaterials=[material]))
    script = batch / "script.json"
    bench.write_json(script, {"requests": requests, "curator": [
        {"taskId": "task-1", "turn": i, "attempts": step} for i, step in enumerate(steps, 1)]})
    fixed = batch / "scripted-service.json"
    settings = bench.read_json(profile)
    settings["model"] = {"type": "scripted", "scriptFile": str(script)}
    bench.write_json(fixed, settings)
    return fixed, sources[4]


def grader_controls(out, case, reference, original):
    out.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "repo"
        base = bench.start_workspace(case["repository"], case["baseCommit"], tree)
        bench.git(tree, "apply", "--binary", str(reference))
        result = {}
        for variant in ("reference", "overwrite", "business-exit"):
            source = original if variant == "reference" else invalid_cli(original, variant)
            (tree / "warehouse/__main__.py").write_text(source)
            patch = out / (variant + ".diff")
            bench.save_patch(tree, base, Path(tmp) / "index", patch)
            grade = out / variant
            checks = independent_grade(case, patch, grade)["checks"]
            result[variant] = checks
        bad = "test_invalid_input_preserves_existing_output_and_reports_line"
        business = "test_late_revision_rejects_transfer_as_a_unit"
        check(len(result["reference"]) == 6 and all(result["reference"].values()), "正确参考未通过 6 项")
        check(not result["overwrite"][bad] and result["overwrite"][business], "覆盖旧报表反例未正确区分")
        check(result["business-exit"][bad] and not result["business-exit"][business], "业务退出反例未正确区分")
        return result
