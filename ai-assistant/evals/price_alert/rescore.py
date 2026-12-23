from __future__ import annotations

import argparse
import json
from pathlib import Path

from scoring import score_case, summarize

CASES_PATH = Path(__file__).parent / "cases.jsonl"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("results", type=Path, nargs="+")
    args = parser.parse_args()
    lines = CASES_PATH.read_text(encoding="utf-8").splitlines()
    cases = {case["id"]: case for case in map(json.loads, lines)}
    for path in args.results:
        body = json.loads(path.read_text(encoding="utf-8"))
        for row in body["cases"]:
            if row["score"] is not None:
                row["score"] = score_case(
                    cases[row["id"]],
                    row["answer"],
                    row["calls"],
                    row["proposal"],
                    row.get("change"),
                )
        body["summary"] = summarize(body["cases"])
        path.write_text(json.dumps(body, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
        print(path.name, body["summary"]["total"])


if __name__ == "__main__":
    main()
