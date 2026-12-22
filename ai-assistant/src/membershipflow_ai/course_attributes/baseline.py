from __future__ import annotations

import re
from typing import Any

from membershipflow_ai.course_attributes.grounding import minutes_in

REGION_PREFIXES: tuple[tuple[str, str], ...] = (
    ("서울", "서울"),
    ("인천", "인천"),
    ("경기", "경기"),
    ("강원", "강원"),
    ("충청북", "충북"),
    ("충북", "충북"),
    ("충청남", "충남"),
    ("충남", "충남"),
    ("대전", "대전"),
    ("세종", "세종"),
    ("전라북", "전북"),
    ("전북", "전북"),
    ("전라남", "전남"),
    ("전남", "전남"),
    ("광주광역", "광주"),
    ("경상북", "경북"),
    ("경북", "경북"),
    ("경상남", "경남"),
    ("경남", "경남"),
    ("대구", "대구"),
    ("부산", "부산"),
    ("울산", "울산"),
    ("제주", "제주"),
)
HARD_WORDS = ("난코스", "도전", "정확한", "까다로", "어려", "난이도")
EASY_WORDS = ("편안", "무난", "완만", "초보", "초급", "여성")


def regex_attributes(source: str) -> dict[str, Any]:
    head = source.lstrip()[:60].replace("주소:", "").lstrip()
    region = next((value for prefix, value in REGION_PREFIXES if head.startswith(prefix)), None)
    holes = [int(value) for value in re.findall(r"(\d+)\s*홀", source)]
    holes = [value for value in holes if value >= 9 and value % 9 == 0]
    minutes = sorted(minutes_in(source))
    hard = any(word in source for word in HARD_WORDS)
    easy = any(word in source for word in EASY_WORDS)
    difficulty = "혼합" if hard and easy else "어려움" if hard else "쉬움" if easy else None
    operator = re.search(r"([가-힣A-Za-z0-9]+(?:그룹|공단|재단|건설))", source)
    return {
        "region": region,
        "holes": max(holes) if holes else None,
        "drive": minutes[0] if minutes else None,
        "difficulty": difficulty,
        "operator": operator.group(1) if operator else None,
    }
