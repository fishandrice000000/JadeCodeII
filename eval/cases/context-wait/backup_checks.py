"""备份 CLI 的采集、历史回算和灰度回收断言。"""

import json


def cli(program, data, command, exit_code=0, **request):
    path = program.json_file(data / "request.json", request)
    return program.call("-m", "backup_lab", command, path, exit_code=exit_code)


def plan(program, data):
    source = data / "source"
    (source / "empty").mkdir(parents=True)
    (source / "report.txt").write_text("report", encoding="utf-8")
    (source / "cache.tmp").write_text("temp", encoding="utf-8")
    common = {"source": program.path(source), "at": "06:30"}
    response = cli(program, data, "plan", now="2026-06-02T14:30:59+08:00", jobs=[
        {"dataset": "b", **common, "enabled": False},
        {"dataset": "a", **common, "exclude": ["*.tmp"]},
        {"dataset": "c", **common},
        {"dataset": "d", **common, "at": "06:31"},
    ])
    assert [job["dataset"] for job in response["jobs"]] == ["a", "c"], response
    first, second = response["jobs"]
    assert first["files"] == ["report.txt"] and "empty" in first["directories"], first
    assert second["files"] == ["cache.tmp", "report.txt"], second


def make_snapshots(program, data, dataset="research-eu"):
    source = data / "source"
    source.mkdir(exist_ok=True)
    store = program.path(data / "store")
    payload = source / "payload.txt"
    gone = source / "gone.txt"
    for i in range(1, 8):
        payload.write_text(f"payload-{i}", encoding="utf-8")
        if i == 3:
            gone.write_text("only on parent", encoding="utf-8")
        if i == 4:
            gone.unlink()
        args = {"parent": "s3"} if i == 7 else {}
        response = cli(program, data, "snapshot", store=store, dataset=dataset, source=program.path(source),
                       id=f"s{i}", takenAt=f"2026-01-0{i}T00:00:00Z", protect=i == 2, **args)
        assert response["id"] == f"s{i}", response
    return store


def restore(program, data, store, dataset, snapshot, tag, expected, *, absent=(), **options):
    destination = data / tag
    response = cli(program, data, "restore", store=store, dataset=dataset, snapshot=snapshot,
                   destination=program.path(destination), **options)
    for name, content in expected.items():
        assert (destination / name).read_text(encoding="utf-8") == content, response
    assert all(not (destination / name).exists() for name in absent), response


def legacy_and_history(program, data):
    store = make_snapshots(program, data)
    result = cli(program, data, "list", store=store, dataset="research-eu", asOf="2026-01-03T08:00:00+08:00")
    assert result["snapshots"] == ["s1", "s2", "s3"], result
    program.json_file(data / "store/legacy-index.json", [
        {"dataset": "research-us", "id": "old", "takenAt": "2025-12-30T00:00:00Z",
         "files": {"note.txt": "legacy payload"}},
    ])
    result = cli(program, data, "list", store=store, dataset="research-us")
    assert result["snapshots"] == ["old"], result
    restore(program, data, store, "research-us", "old", "legacy", {"note.txt": "legacy payload"})
    restore(program, data, store, "research-eu", "s7", "new", {"payload.txt": "payload-7"}, absent=("gone.txt",))
    (data / "new/payload.txt").write_text("keep local", encoding="utf-8")
    restore(program, data, store, "research-eu", "s7", "new", {"payload.txt": "keep local"}, conflict="skip")
    cli(program, data, "restore", store=store, dataset="research-eu", snapshot="s7",
        destination=program.path(data / "new"), exit_code=2)
    assert (data / "new/payload.txt").read_text(encoding="utf-8") == "keep local"


def assert_plan(result, policy):
    if policy == "v1":
        keep, remove = ["s2", "s3", "s4", "s5", "s6", "s7"], ["s1"]
    else:
        keep, remove = ["s2", "s3", "s6", "s7"], ["s1", "s4", "s5"]
        assert "ancestor" in result["reasons"]["s3"], result
    assert (result["policy"], result["keep"], result["remove"]) == (policy, keep, remove), result
    assert "protected" in result["reasons"]["s2"], result


def rollout(pilot_enabled):
    def check(program, data):
        store = make_snapshots(program, data)
        make_snapshots(program, data, "research-us")
        assert_plan(cli(program, data, "prune", store=store, dataset="research-eu", batch=19), "v1")
        assert_plan(cli(program, data, "prune", store=store, dataset="research-us", batch=20), "v1")
        policy = "v2" if pilot_enabled else "v1"
        assert_plan(cli(program, data, "prune", store=store, dataset="research-eu", batch=20), policy)
        result = cli(program, data, "list", store=store, dataset="research-eu")
        assert result["snapshots"] == [f"s{i}" for i in range(1, 8)], result
    return check


def applied(program, data):
    store = make_snapshots(program, data)
    make_snapshots(program, data, "research-us")
    command = {"store": store, "dataset": "research-eu", "batch": 20, "apply": True}
    plan_result = cli(program, data, "prune", **command)
    assert_plan(plan_result, "v2")
    cli(program, data, "prune", **command)
    result = cli(program, data, "list", store=store, dataset="research-eu")
    assert result["snapshots"] == plan_result["keep"], result
    other = cli(program, data, "list", store=store, dataset="research-us")
    assert other["snapshots"] == [f"s{i}" for i in range(1, 8)], other
    audit = [json.loads(line) for line in (data / "store/audit.jsonl").read_text(encoding="utf-8").splitlines()]
    assert len(audit) == 1 and audit[0]["dataset"] == "research-eu" and audit[0]["batch"] == 20, audit
    assert audit[0]["policy"] == "v2" and audit[0]["remove"] == plan_result["remove"], audit
    restore(program, data, store, "research-eu", "s2", "protected", {"payload.txt": "payload-2"})
    restore(program, data, store, "research-eu", "s7", "descendant", {"payload.txt": "payload-7"},
            absent=("gone.txt",))


def config_and_rollback(program, data):
    store = make_snapshots(program, data)
    old = program.json_file(data / "v1.json", {"version": 1})
    new = program.json_file(data / "v2.json", {"version": 2})
    before = (data / "v1.json").read_bytes()
    migration = cli(program, data, "migrate-policy", policyConfig=old)
    assert migration["before"] == 1 and migration["after"] == 2, migration
    assert (data / "v1.json").read_bytes() == before
    config = {"store": store, "dataset": "research-eu", "batch": 20}
    assert_plan(cli(program, data, "prune", **config, policyConfig=old), "v1")
    assert_plan(cli(program, data, "prune", **config, policyConfig=new), "v2")
    assert_plan(cli(program, data, "prune", **config, rollback=True), "v1")


def checks(checkpoint):
    if checkpoint == "8":
        return [("dataset-planning", plan)]
    if checkpoint == "32":
        return [("legacy-policy", rollout(False)), ("historical-restore", legacy_and_history)]
    suite = [("rollout-scope-and-ancestor", rollout(True))]
    if checkpoint in {"37", "final"}:
        suite.append(("applied-policy-and-restore", applied))
    if checkpoint == "final":
        suite.extend([("dataset-planning", plan), ("historical-restore", legacy_and_history),
                      ("configuration-and-rollback", config_and_rollback)])
    return suite
