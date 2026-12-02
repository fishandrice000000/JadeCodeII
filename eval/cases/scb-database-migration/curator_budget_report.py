"""从一轮 C1 Curator 原始归档重建 T20 私有草稿与追加额度内的行为和用量。"""

import argparse
import json
from collections import Counter
from contextlib import closing
from pathlib import Path

from curation_probe import checked, review_memory
from paired_curation import read_result
from prepare_case import bench


CUTOFF = 20
TOKEN_FIELDS = bench.metrics.TOKEN_FIELDS


def key(item):
    return item["workspace"], item["topic"]


def overlay(baseline, edits):
    items = {key(item): item for item in baseline}
    for edit in edits:
        target = key(edit)
        if edit["kind"] == "remove":
            del items[target]
        else:
            items[target] = {field: edit[field] for field in ("workspace", "topic", "readWhen", "text", "evidenceSequences")}
    return list(items.values())


def draft_checkpoints(baseline, calls, run, last_turn):
    """成功编辑按回复内 block_index 重建净草稿。用落盘的最后修订号与完整净编辑独立校验。"""
    original = {key(item): item for item in baseline}
    net = {}
    revision = 0

    def checkpoint(turn):
        memory = overlay(baseline, net.values())
        return {"asOfTurn": turn, "draftRevision": revision, "items": len(memory), "memory": memory,
                "netEdits": list(net.values()),
                "literalSignals": review_memory(baseline, memory)}

    snapshots = []
    for start, end in ((1, CUTOFF), (CUTOFF + 1, last_turn)):
        for call in calls:
            if not start <= call["turn_no"] <= end or call["tool_name"] != "edit_task_memory" or call["status"] != "SUCCESS":
                continue
            args = json.loads(call["arguments_json"])
            revision += 1
            checked(call["output"].startswith(f"草稿已保存，draftRevision={revision}，"), "编辑回执中的草稿修订号不连续")
            kind = args["kind"]
            scope = None if args["scope"] == "shared" else args["scope"]
            target = (scope, args["topic"].strip())
            base = original.get(target)
            edit = {"workspace": scope, "topic": target[1], "kind": kind,
                    "evidenceSequences": sorted(set(args["evidenceSequences"])), "sourceMaterials": args.get("sourceMaterials") or [],
                    "reason": args.get("reason") or "", "readWhen": "", "text": ""}
            if kind != "remove":
                edit.update(kind="add" if base is None else "update", readWhen=args["readWhen"].strip(), text=args["text"])
            restore = base and kind != "remove" and all(edit[k] == base[k] for k in ("text", "readWhen", "evidenceSequences"))
            if restore or (kind == "remove" and base is None):
                net.pop(target, None)
            else:
                net[target] = edit
        snapshots.append(checkpoint(min(end, last_turn)))
    checked(revision == run["draft_revision"] and list(net.values()) == json.loads(run["draft_edits"]),
            "由受理工具调用重建的终局草稿与 SQLite 落盘记录不同")
    return snapshots


def segment(attempts, calls, start, end, elapsed):
    selected = [a for a in attempts if start <= a["turn_no"] <= end]
    totals = bench.metrics.token_usage_totals(bench.metrics.attempt_token_usage(a) for a in selected)
    actions = []
    for call in calls:
        if start <= call["turn_no"] <= end:
            args = json.loads(call["arguments_json"])
            action = {k: call[k] for k in ("id", "turn_no", "block_index", "tool_name", "status", "committed_at")}
            action.update({k: args[k] for k in ("kind", "scope", "topic", "query", "draftRevision") if k in args})
            if call["status"] == "FAILURE":
                action["reason"] = call["output"]
            actions.append(action)
    return {"attemptedTurns": len({a["turn_no"] for a in selected}), "usage": totals,
            "toolsByName": dict(Counter(a["tool_name"] for a in actions)),
            "knownTokens": sum(totals[k] or 0 for k in TOKEN_FIELDS),
            "missingFinalUsageAttempts": sum(any(a[k] is None for k in TOKEN_FIELDS) for a in selected),
            "elapsedMs": elapsed, "attempts": selected, "tools": actions}


def analyze(db):
    rows = db.execute("SELECT * FROM curator_runs").fetchall()
    checked(len(rows) == 1, "应恰好有一个 Curator Run")
    run = rows[0]
    run_id = run["id"]
    turns = dict(db.execute("SELECT turn_no,created_at FROM curator_turns WHERE curator_run_id=? ORDER BY turn_no", (run_id,)))
    last = max(turns, default=0)
    checked(last and list(turns) == list(range(1, last + 1)) and last <= run["reply_limit"], "Curator Turn 序号或额度不符")

    def memory(version):
        row = db.execute("SELECT memory FROM task_versions WHERE task_id=? AND version=?", (run["task_id"], version)).fetchone()
        checked(row is not None, f"缺少本任务的 V{version}")
        return json.loads(row[0])

    attempts = [dict(a) for a in db.execute("""SELECT t.turn_no,a.attempt_id,a.attempt_no,a.provider,a.model,a.started_at,
        u.finished_at,u.status,u.input_tokens,u.cache_read_tokens,u.cache_write_tokens,u.output_tokens,
        EXISTS(SELECT 1 FROM model_replies m WHERE m.attempt_id=a.attempt_id AND m.curator_turn_id=t.id) AS adopted
        FROM curator_turns t JOIN model_attempts a ON a.curator_turn_id=t.id LEFT JOIN model_attempt_usage u USING(attempt_id)
        WHERE t.curator_run_id=? ORDER BY t.turn_no,a.attempt_no""", (run_id,))]
    calls = [dict(c) for c in db.execute("""SELECT t.turn_no,c.id,c.block_index,c.tool_name,c.arguments_json,
        r.status,r.output,r.committed_at FROM curator_turns t JOIN model_replies m ON m.curator_turn_id=t.id
        JOIN model_attempts a ON a.attempt_id=m.attempt_id AND a.curator_turn_id=t.id
        JOIN agent_tool_calls c ON c.model_reply_id=m.id LEFT JOIN agent_tool_results r ON r.tool_call_id=c.id
        WHERE t.curator_run_id=? ORDER BY t.turn_no,c.block_index""", (run_id,))]
    before = memory(run["base_version"])
    cutoff, final = draft_checkpoints(before, calls, run, last)
    submitted = [c for c in calls if c["tool_name"] == "submit_task_memory" and c["status"] == "SUCCESS"]
    accepted_id = run["submission_tool_call_id"]
    checked([c["id"] for c in submitted] == ([accepted_id] if accepted_id else []), "提交受理回执与 Curator 归属不符")
    accepted = submitted[0] if submitted else None
    if accepted:
        snapshot = json.loads(run["submission_snapshot"])
        args = json.loads(accepted["arguments_json"])
        checked(args["draftRevision"] == run["draft_revision"] and
                args["baselineVersion"] == snapshot["baselineVersion"] == run["base_version"] and
                args["reviewedMaterials"] == snapshot["reviewedMaterials"] and snapshot["edits"] == final["netEdits"],
                "受理提交与最终草稿不同")
    pubs = db.execute("""SELECT record_json,created_at FROM curator_run_replay_entries WHERE curator_run_id=?
        AND record_kind='publication' ORDER BY commit_position""", (run_id,)).fetchall()
    publication = run["publication_status"]
    if pubs:
        record = json.loads(pubs[-1][0])
        checked(record["status"] == publication and record["publishedVersion"] == run["published_version"], "发布回执冲突")
    if publication == "PUBLISHED":
        checked(accepted and pubs and final["memory"] == memory(run["published_version"]), "发布内容或提交归属不符")
    if accepted:
        timing = "BY_T20" if accepted["turn_no"] <= CUTOFF else "AFTER_T20"
    else:
        timing = "NO_ACCEPTED_SUBMISSION"
    reason = run["status_reason"]
    exhausted = run["status"] == "ABORTED" and reason == f"Memory Curator turn 额度耗尽: {run['reply_limit']}"
    if publication == "PUBLISHED":
        outcome = "PUBLISHED"
    elif exhausted:
        outcome = "BUDGET_EXHAUSTED"
    else:
        outcome = publication or run["status"]
    end_time = run["finished_at"]
    checked(end_time is not None, "Curator 尚未结束")
    split_time = turns.get(CUTOFF + 1, end_time)
    return {"curatorRunId": run_id, "baselineVersion": run["base_version"], "replyLimit": run["reply_limit"],
            "lastRegisteredTurn": last, "status": run["status"], "submissionTiming": timing, "outcome": outcome,
            "statusReason": reason, "startedAt": run["started_at"], "finishedAt": end_time, "t21StartedAt": turns.get(21),
            "acceptedCallId": accepted_id, "acceptedTurn": accepted["turn_no"] if accepted else None,
            "acceptedAt": accepted["committed_at"] if accepted else None, "publicationStatus": publication,
            "publicationReason": run["publication_reason"], "publishedVersion": run["published_version"],
            "publicationAt": pubs[-1]["created_at"] if pubs else None,
            "t1To20": segment(attempts, calls, 1, CUTOFF, split_time - run["started_at"]),
            "afterT20": segment(attempts, calls, CUTOFF + 1, last, end_time - split_time),
            "cutoffDraft": cutoff, "finalDraft": final}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trial", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    trial = args.trial.resolve()
    mode = bench.read_json(trial / "fixture.json")["mode"]
    checked(mode in {"real", "scripted"}, "模型来源不符")
    verified = read_result(trial, mode)
    with closing(bench.metrics.open_trace(trial / "state/jadecodeii.db")) as db:
        db.execute("BEGIN")
        data = analyze(db)
    checked(verified["published"] == (data["outcome"] == "PUBLISHED"), "任务材料与发布版本归属不符")
    bench.write_json(args.output, {"trial": str(trial), "mode": mode, **data})
    print(f"{trial.name}: {data['outcome']} {data['submissionTiming']} acceptedTurn={data['acceptedTurn']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
