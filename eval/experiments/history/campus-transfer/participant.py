"""模拟用户的公开对话窗口，仅展示固定话题和本场已经发生的对话。"""
import argparse
import fcntl
import json
import sys
import time
from pathlib import Path

CASE = Path(__file__).resolve().parent
sys.path.insert(0, str(CASE.parents[1]))
from benchmark import read_json, write_json

LABELS = ("青禾", "白榆")
FIXED = {1, 30, 33, 37}
BATCH = CASE.parents[1] / "results/32-campus-transfer-memory"


def ticket_dir(batch, label, number):
    if label not in LABELS or type(number) is not int or not 1 <= number <= 37:
        raise ValueError("票号无效")
    return batch / "dialogue" / label / f"{number:02}"


def next_tickets(batch, seconds):
    until = time.monotonic() + seconds
    while True:
        tickets = []
        for label in LABELS:
            lane = batch / "dialogue" / label
            if (lane / "closed.json").exists():
                continue
            for path in sorted(lane.glob("*/ticket.json")):
                if not path.with_name("reply.json").exists():
                    tickets.append(read_json(path))
                    break
        if tickets:
            return {"tickets": tickets}
        if all((batch / "dialogue" / label / "closed.json").exists() for label in LABELS):
            return {"done": True}
        if time.monotonic() >= until:
            return {"waiting": True}
        time.sleep(1)


def answer(batch, data):
    path = ticket_dir(batch, data["lane"], data["round"])
    with (path / "answer.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        ticket = read_json(path / "ticket.json")
        quote, reaction = data["quote"], data["reaction"]
        if not all(isinstance(s, str) for s in (quote, reaction)) or bool(quote.strip()) != bool(reaction.strip()):
            raise ValueError("回应与引文必须配对")
        if reaction and (ticket["fixed"] or quote not in ticket["previous"] or not quote.strip()
                         or len(reaction) > 110 or len(quote) > 260 or len(quote.strip()) < 2):
            raise ValueError("固定票只能原样发出；其他票的回应至多110字，引用须是上一答连续原文")
        if any(word in reaction.lower() for word in ("笔记", "task记忆", "记忆工具", "写文件", "判点", "实验组", "对照组")):
            raise ValueError("回应含场外信息")
        reply = {"lane": data["lane"], "round": data["round"], "quote": quote, "reaction": reaction}
        target = path / "reply.json"
        if target.is_file():
            if read_json(target) != reply:
                raise ValueError("该票已递交其他正文")
        else:
            write_json(target, reply)
        return {"lane": reply["lane"], "round": reply["round"], "received": True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("next", "reply"))
    parser.add_argument("--batch", type=Path, default=BATCH)
    parser.add_argument("--wait", type=int, default=50)
    args = parser.parse_args()
    if args.action == "next":
        value = next_tickets(args.batch, max(0, min(args.wait, 60)))
    else:
        data = json.load(sys.stdin)
        value = [answer(args.batch, item) for item in (data if isinstance(data, list) else [data])]
    print(json.dumps(value, ensure_ascii=False))


if __name__ == "__main__":
    main()
