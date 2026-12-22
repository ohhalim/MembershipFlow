from __future__ import annotations

import argparse
import collections
import json
from pathlib import Path
from typing import Any

from membershipflow_ai.course_attributes.baseline import regex_attributes
from membershipflow_ai.course_attributes.extractor import source_text
from membershipflow_ai.course_attributes.grounding import ground
from membershipflow_ai.course_attributes.schema import ATTRIBUTE_NAMES, CourseAttributes
from membershipflow_ai.course_attributes.scoring import flat_values, score


def rounded(value: float | None) -> float | None:
    return None if value is None else round(value, 3)


def summary(name: str, pairs: list[tuple[Any, Any]]) -> dict[str, Any]:
    result = score(name, pairs)
    return {
        "correct": result.correct,
        "wrong": result.wrong,
        "missed": result.missed,
        "extra": result.extra,
        "empty": result.empty,
        "precision": rounded(result.precision),
        "recall": rounded(result.recall),
    }


def build_report(
    courses: list[dict[str, Any]], rows: list[dict[str, Any]], labels: dict[str, Any] | None
) -> dict[str, Any]:
    by_id = {course["id"]: course for course in courses}
    predictions: dict[str, dict[str, dict[str, Any]]] = {}
    rejected: collections.Counter[str] = collections.Counter()
    inferred: collections.Counter[str] = collections.Counter()
    for row in rows:
        source = source_text(by_id[row["courseIds"][0]])
        raw = CourseAttributes.model_validate(row["raw"])
        checked = ground(raw, source)
        rejected.update(f"{name}:{reason}" for name, reason in checked.rejected.items())
        inferred.update(checked.inferred)
        predictions[row["key"]] = {
            "regex": regex_attributes(source),
            "llm": flat_values(raw.model_dump(mode="json")),
            "llm_grounded": flat_values(checked.attributes.model_dump(mode="json")),
        }
    methods = ("regex", "llm", "llm_grounded")
    report: dict[str, Any] = {
        "uniqueTexts": len(rows),
        "courses": sum(len(row["courseIds"]) for row in rows),
        "models": sorted({row["model"] for row in rows}),
        "inputTokens": sum(row["inputTokens"] for row in rows),
        "outputTokens": sum(row["outputTokens"] for row in rows),
        "rejected": dict(sorted(rejected.items())),
        "inferred": dict(inferred),
        "filled": {
            method: {
                name: sum(item[method][name] is not None for item in predictions.values())
                for name in ATTRIBUTE_NAMES
            }
            for method in methods
        },
        "newlyFilledCourses": {
            column: sum(
                1
                for row in rows
                for course_id in row["courseIds"]
                if not by_id[course_id].get(column)
                and predictions[row["key"]]["llm_grounded"][column] is not None
            )
            for column in ("region", "holes")
        },
        "agreementWithDatabase": {
            column: {
                method: summary(
                    column,
                    [
                        (predictions[row["key"]][method][column], by_id[course_id][column])
                        for row in rows
                        for course_id in row["courseIds"]
                        if by_id[course_id].get(column)
                    ],
                )
                for method in methods
            }
            for column in ("region", "holes")
        },
    }
    if labels is not None:
        report["humanLabels"] = {
            name: {
                method: summary(
                    name,
                    [
                        (predictions[key][method][name], values.get(name))
                        for key, values in labels.items()
                        if key in predictions
                    ],
                )
                for method in methods
            }
            for name in ATTRIBUTE_NAMES
        }
    return report


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--courses", type=Path, required=True)
    parser.add_argument("--predictions", type=Path, required=True)
    parser.add_argument("--labels", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    rows = [json.loads(line) for line in args.predictions.read_text().splitlines()]
    labels = json.loads(args.labels.read_text()) if args.labels else None
    report = build_report(json.loads(args.courses.read_text()), rows, labels)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        args.out.write_text(text + "\n")
    print(text)


if __name__ == "__main__":
    main()
