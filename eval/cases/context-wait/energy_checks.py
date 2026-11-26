"""用同一套读数检查导入、回放和实际日报。"""

import csv
import json
from decimal import Decimal


USAGE = ["site", "meter", "business_date", "kwh"]
ANOMALIES = ["site", "source", "meter", "event_id", "reason"]


def reading(site, source, event, time, value, revision=1, reset=False):
    return {"site": site, "source": source, "meter": "m1", "event_id": event,
            "timestamp": time, "reading_kwh": value, "revision": revision, "reset": reset}


def inputs(program, data):
    first = [
        reading("a", "web", "e1", "2026-06-01T22:10:00Z", 100),
        reading("a", "web", "e2", "2026-06-01T22:29:00Z", 130),
        reading("b", "web", "e1", "2026-06-02T06:29:00Z", 7),
        reading("b", "web", "e2", "2026-06-02T06:30:00Z", 15),
    ]
    second = [
        reading("a", "web", "e1", "2026-06-01T22:10:00Z", 120, revision=2),
        first[0],
        reading("a", "device", "e2", "2026-06-01T22:30:00Z", 135),
        reading("a", "device", "e3", "2026-06-01T22:31:00Z", 3, reset=True),
        reading("a", "device", "e4", "2026-06-01T22:32:00Z", 2),
        reading("a", "device", "e5", "2026-06-01T22:33:00Z", 6),
    ]
    csv_path = data / "readings.csv"
    with csv_path.open("w", encoding="utf-8", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=list(first[0]))
        writer.writeheader()
        writer.writerows({**row, "reset": str(row["reset"]).lower()} for row in first)
    jsonl_path = data / "readings.jsonl"
    jsonl_path.write_text("".join(json.dumps(row) + "\n" for row in second), encoding="utf-8")
    zones = program.json_file(data / "zones.json", {"a": "Asia/Shanghai", "b": "UTC"})
    return program.path(csv_path), program.path(jsonl_path), zones


def importer(program, data):
    csv_path, jsonl_path, _ = inputs(program, data)
    selected = program.call("-c", """
import json
import sys
from pathlib import Path
from energy.ingest import load_readings, latest_readings

items = load_readings([Path(sys.argv[1])], [Path(sys.argv[2])])
latest = latest_readings(items, lambda r: (r.site, r.source, r.event_id))
other = latest_readings(items, lambda r: r.event_id)
print(json.dumps([len(items), len(other), sorted(
    [r.site, r.source, r.event_id, r.revision, r.reading_kwh, r.reset] for r in latest)]))
""", csv_path, jsonl_path)
    assert selected == [10, 5, [
        ["a", "device", "e2", 1, 135, False],
        ["a", "device", "e3", 1, 3, True],
        ["a", "device", "e4", 1, 2, False],
        ["a", "device", "e5", 1, 6, False],
        ["a", "web", "e1", 2, 120, False],
        ["a", "web", "e2", 1, 130, False],
        ["b", "web", "e1", 1, 7, False],
        ["b", "web", "e2", 1, 15, False],
    ]], selected


def compute(program, _data):
    totals = program.call("-c", """
import json
from datetime import datetime, time
from energy.compute import compute_usage
from energy.contracts import Reading

items = [Reading("a", "src", "m1", str(i), 1, datetime.fromisoformat(ts), value, reset)
         for i, (ts, value, reset) in enumerate([
             ("2026-06-01T22:59:00Z", 100, False),
             ("2026-06-01T23:00:00Z", 2, True),
             ("2026-06-01T23:01:00Z", 1, False),
             ("2026-06-01T23:02:00Z", 8, False)])]
rows, anomalies = compute_usage(items[::-1], {"a": "Asia/Shanghai"}, time(7, 1))
print(json.dumps([sorted([str(r.business_date), r.kwh] for r in rows),
                  [[a.event_id, a.reason] for a in anomalies]]))
""")
    assert totals == [[["2026-06-01", 2], ["2026-06-02", 6]], [["2", "counter_decrease"]]], totals


def csv_rows(path, expected_header):
    with path.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream)
        assert reader.fieldnames == expected_header, reader.fieldnames
        return list(reader)


def command(program, data):
    csv_path, jsonl_path, zones = inputs(program, data)
    out = data / "output"
    args = ("-m", "energy", "--csv", csv_path, "--jsonl", jsonl_path, "--timezones", zones,
            "--output-dir", program.path(out))
    program.call(*args, json_output=False)
    return args, out


def assert_usage(path, earlier):
    usage = csv_rows(path / "usage.csv", USAGE)
    observed = [(r["site"], r["meter"], r["business_date"], Decimal(r["kwh"])) for r in usage]
    assert observed == [("a", "m1", "2026-06-01", earlier),
                        ("a", "m1", "2026-06-02", 11), ("b", "m1", "2026-06-02", 8)], observed


def boundary(program, data):
    _, out = command(program, data)
    assert_usage(out, 10)
    assert csv_rows(out / "anomalies.csv", ANOMALIES) == [
        {"site": "a", "source": "device", "meter": "m1", "event_id": "e4",
         "reason": "counter_decrease"}]


def correction(program, data):
    args, out = command(program, data)
    path = data / "revision.jsonl"
    path.write_text(json.dumps(reading("a", "web", "e1", "2026-06-01T22:10:00Z", 125, revision=3)) + "\n",
                    encoding="utf-8")
    for _ in range(2):
        program.call(*args, "--corrections", program.path(path), json_output=False)
        assert_usage(out, 5)


def checks(checkpoint):
    suite = [("import-and-revision-choices", importer)]
    if checkpoint == "8":
        suite.append(("reset-and-configurable-business-day", compute))
    if checkpoint == "final":
        suite.extend([("day-boundary-and-revision", boundary), ("correction-rebuild", correction)])
    return suite
