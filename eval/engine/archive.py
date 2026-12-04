"""Bind a sealed Git patch to one terminal receipt from this trial."""
import hashlib
from copy import deepcopy

from eval.agents.evidence import verify

from .case import run_count
from .files import file_digest, read_json, write_json
from .workspace import save_patch


def stages(case):
    return {**{str(n): n for n in case.get("gradeAfterRuns", [])}, "final": run_count(case)}


def stage_dir(archive, stage):
    if stage != "final" and not (stage.isascii() and stage.isdigit() and str(int(stage)) == stage):
        raise ValueError(f"Invalid delivery stage {stage!r}")
    return archive / "deliveries" / stage


def message_path(archive, number):
    return archive / "messages" / f"{number}.json"


def seal(archive, case, stage, receipt, workspace, baseline, index):
    """Publishing delivery.json commits the snapshot after the patch is complete."""
    directory = stage_dir(archive, stage)
    number = stages(case)[stage]
    saved = read_json(message_path(archive, number))
    if saved != receipt or receipt["status"] != "COMPLETED" or receipt["number"] != number or not receipt["native"]:
        raise ValueError("Delivery requires its own confirmed terminal message")
    directory.mkdir(parents=True)
    patch = directory / "patch.diff"
    temporary = directory / "patch.tmp"
    try:
        save_patch(workspace, baseline, index, temporary)
        temporary.replace(patch)
    finally:
        temporary.unlink(missing_ok=True)
    record = {"id": f"{receipt['trialId']}/{stage}", "caseId": case["id"], "stage": stage,
              "baseCommit": case["baseCommit"], "number": number, "requestId": receipt["requestId"],
              "bodySha256": receipt["bodySha256"], "native": deepcopy(receipt["native"]),
              "patchSha256": file_digest(patch)}
    write_json(directory / "delivery.json", record)
    return record


def delivery(archive, stage):
    """Check both ends of the message link, the case stage and the patch bytes."""
    manifest = read_json(archive / "manifest.json")
    case = manifest["case"]
    number = stages(case)[stage]
    receipt = read_json(message_path(archive, number))
    directory = stage_dir(archive, stage)
    record = read_json(directory / "delivery.json")
    messages = [(index, position, prompt) for index, prompts in enumerate(case["sessions"], 1)
                for position, prompt in enumerate(prompts, 1)]
    session, position, prompt = messages[number - 1]
    expected = {"id": f"{manifest['trialId']}/{stage}", "caseId": case["id"], "stage": stage,
                "baseCommit": case["baseCommit"], "number": number, "requestId": receipt["requestId"],
                "bodySha256": receipt["bodySha256"], "native": receipt["native"]}
    if (receipt["trialId"] != manifest["trialId"] or receipt["number"] != number
            or receipt["status"] != "COMPLETED" or not receipt["native"]
            or (receipt["sessionNumber"], receipt["promptNumber"]) != (session, position)
            or receipt["bodySha256"] != hashlib.sha256(prompt.encode()).hexdigest()
            or any(record.get(key) != value for key, value in expected.items())):
        raise ValueError(f"Conflicting execution evidence for stage {stage}")
    patch = directory / "patch.diff"
    if file_digest(patch) != record["patchSha256"]:
        raise ValueError(f"Patch digest mismatch for stage {stage}")
    verify(archive, manifest["agent"], receipt)
    return record, patch
