import csv
import json
import math
import sys
from pathlib import Path


def percentile(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]


def fmt(value):
    return "-" if value is None else f"{value:,.0f}"


def load(run_dir):
    requests = []
    with (run_dir / "k6.csv").open() as f:
        for row in csv.DictReader(f):
            if row["metric_name"] != "http_req_duration":
                continue
            endpoint = ""
            for part in (row.get("extra_tags") or "").split("&"):
                if part.startswith("endpoint="):
                    endpoint = part.split("=", 1)[1]
            if endpoint:
                duration = float(row["metric_value"])
                requests.append((endpoint, row["status"], duration, int(row["timestamp"]) - duration))
    t0 = min(r[3] for r in requests)
    busy = []
    threads = run_dir / "threads.csv"
    if threads.exists():
        with threads.open() as f:
            for row in csv.DictReader(f):
                if row["busy_threads"]:
                    busy.append((int((int(row["epoch_ms"]) - t0) // 1000), float(row["busy_threads"])))
    analysis = json.loads((run_dir / "analysis.json").read_text())
    return requests, t0, busy, analysis


def metrics(run_dir):
    requests, t0, busy, analysis = load(run_dir)
    price = [(r[2], (r[3] - t0) / 1000, r[1]) for r in requests if r[0] == "price_latest"]
    paddle = [(r[2], (r[3] - t0) / 1000, r[1]) for r in requests if r[0] == "paddle_transaction"]
    first_paddle = min(p[1] for p in paddle)
    opened = next((e["second"] for e in analysis.get("circuit_transitions", [])
                   if e["transition"] == "CLOSED_TO_OPEN"), None)

    def p95(lo, hi):
        return percentile([d for d, s, _ in price if lo <= s < hi], 95)

    full = [sec for sec, b in busy if b >= 20]
    statuses = {}
    for d, _, status in paddle:
        statuses.setdefault(status, []).append(d)
    return {
        "first_paddle": first_paddle,
        "opened_after_paddle": None if opened is None else opened - first_paddle,
        "price_p95_before_paddle": p95(0, first_paddle),
        "price_p95_19_70": p95(19, 70),
        "price_p95_after_open": None if opened is None else p95(opened + 5, 70),
        "price_p95_70_100": p95(70, 100),
        "price_max": max(d for d, _, _ in price),
        "price_failures": sum(1 for _, _, s in price if s != "200"),
        "paddle": {s: (len(v), percentile(v, 50)) for s, v in sorted(statuses.items())},
        "busy_full_seconds": len(set(full)),
        "busy_full_first": min(full) if full else None,
        "busy_full_last": max(full) if full else None,
    }


def main():
    runs = [Path(arg) for arg in sys.argv[1:]]
    rows = [(run.name, metrics(run)) for run in runs]
    header = "| 항목 | " + " | ".join(name for name, _ in rows) + " |"
    lines = [header, "|---|" + "---|" * len(rows)]

    def add(label, fn):
        lines.append(f"| {label} | " + " | ".join(fn(m) for _, m in rows) + " |")

    add("시세 p95, 결제 요청 전 (ms)", lambda m: fmt(m["price_p95_before_paddle"]))
    add("시세 p95, 19~70초 (ms)", lambda m: fmt(m["price_p95_19_70"]))
    add("시세 p95, 서킷 열림 5초 뒤~70초 (ms)", lambda m: fmt(m["price_p95_after_open"]))
    add("시세 p95, 70~100초 (ms)", lambda m: fmt(m["price_p95_70_100"]))
    add("시세 최대 (ms)", lambda m: fmt(m["price_max"]))
    add("시세 실패", lambda m: str(m["price_failures"]))
    add("결제 응답 (건수, p50 ms)", lambda m: ", ".join(
        f"{s} {n}건 {fmt(p)}" for s, (n, p) in m["paddle"].items()))
    add("서킷 열림, 첫 결제 요청 기준 (초)", lambda m: "-" if m["opened_after_paddle"] is None
        else f"{m['opened_after_paddle']:.1f}")
    add("바쁜 스레드 20개 유지 (초)", lambda m: str(m["busy_full_seconds"]))
    add("바쁜 스레드 20개 처음 / 마지막 (초)", lambda m: "-" if m["busy_full_first"] is None
        else f"{m['busy_full_first']} / {m['busy_full_last']}")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
