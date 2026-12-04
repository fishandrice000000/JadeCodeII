"""Aggregate completed trial reports and keep unfinished trials visible."""
from collections import Counter

from eval.engine.files import read_json
from .trial import report


def report_batch(directory):
    rows = []
    for path in sorted(directory.iterdir()):
        if not (path / "manifest.json").is_file():
            continue
        manifest = read_json(path / "manifest.json")
        row = {"archive": path.name, "trialId": manifest["trialId"], "agent": manifest["agent"],
               "caseId": manifest["case"]["id"], "profile": manifest.get("profile"), "status": "RUNNING"}
        try:
            if (path / "result.json").is_file():
                result = read_json(path / "result.json")
                if result["status"] != "RUNNING":
                    row.update(report(path))
                    row["elapsedMs"] = result["finishedAtMs"] - manifest["startedAtMs"]
        except (OSError, ValueError, KeyError) as error:
            row.update(status="EVIDENCE_ERROR", error=str(error))
        rows.append(row)
    return {"trials": rows, "counts": dict(Counter(row["status"] for row in rows))}
