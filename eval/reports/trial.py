"""Read a trial through its delivery and grading receipts."""
from eval.engine.archive import delivery, stages
from eval.engine.files import file_digest, read_json


def report(archive):
    manifest = read_json(archive / "manifest.json")
    result = read_json(archive / "result.json")
    if result["trialId"] != manifest["trialId"]:
        raise ValueError("Trial manifest and result disagree")
    rows = []
    for stage, number in stages(manifest["case"]).items():
        row = {"stage": stage, "number": number, "status": result["stages"][stage]}
        directory = archive / "grades" / stage
        if row["status"] not in {"NOT_REACHED", "CAPTURE_ERROR"}:
            record, patch = delivery(archive, stage)
            row.update(deliveryId=record["id"], native=record["native"], patch=str(patch.relative_to(archive)),
                       patchSha256=record["patchSha256"])
            if row["status"] not in {"DELIVERED", "ERROR"} or (directory / "grade.json").exists():
                grade = read_json(directory / "grade.json")
                if (grade["deliveryId"] != record["id"] or grade["patchSha256"] != record["patchSha256"]
                        or grade["stage"] != stage or grade["status"] != row["status"]
                        or grade["baseCommit"] != record["baseCommit"] or grade["caseId"] != record["caseId"]):
                    raise ValueError(f"Grade receipt conflict for {stage}")
                row["grade"] = str((directory / "grade.json").relative_to(archive))
                if "officialReport" in grade:
                    official = directory / grade["officialReport"]
                    if file_digest(official) != grade["officialReportSha256"]:
                        raise ValueError(f"Official judge report digest conflict for {stage}")
                    row["officialReport"] = str(official.relative_to(archive))
                if "details" in grade:
                    detail = directory / grade["details"]
                    if file_digest(detail) != grade["detailsSha256"]:
                        raise ValueError(f"Grade details digest conflict for {stage}")
                    row["details"] = str(detail.relative_to(archive))
                    counts = read_json(detail).get("counts")
                    if counts is not None:
                        row["counts"] = counts
        rows.append(row)
    return {"trialId": result["trialId"], "status": result["status"], "stages": rows, "errors": result["errors"],
            "metrics": [name for name in ("metrics.json", "usage.json") if (archive / name).is_file()]}
