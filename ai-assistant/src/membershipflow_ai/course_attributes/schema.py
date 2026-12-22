from __future__ import annotations

from enum import StrEnum

from pydantic import BaseModel, Field


class Region(StrEnum):
    SEOUL = "서울"
    INCHEON = "인천"
    GYEONGGI = "경기"
    GANGWON = "강원"
    CHUNGBUK = "충북"
    CHUNGNAM = "충남"
    DAEJEON = "대전"
    SEJONG = "세종"
    JEONBUK = "전북"
    JEONNAM = "전남"
    GWANGJU = "광주"
    GYEONGBUK = "경북"
    GYEONGNAM = "경남"
    DAEGU = "대구"
    BUSAN = "부산"
    ULSAN = "울산"
    JEJU = "제주"


class Difficulty(StrEnum):
    EASY = "쉬움"
    MIXED = "혼합"
    HARD = "어려움"


class RegionFact(BaseModel):
    value: Region = Field(description="골프장이 실제로 있는 시도")
    evidence: str = Field(description="원문에서 그대로 옮긴 근거 구절")


class HolesFact(BaseModel):
    total: int = Field(description="회원제와 퍼블릭을 합한 전체 홀 수")
    evidence: str = Field(description="원문에서 그대로 옮긴 근거 구절")


class DriveFact(BaseModel):
    origin: str = Field(description="출발지. 원문에 적힌 지명이나 IC 이름")
    minutes: int = Field(description="걸리는 시간(분). 1시간은 60, 범위면 큰 값")
    evidence: str = Field(description="원문에서 그대로 옮긴 근거 구절")


class DifficultyFact(BaseModel):
    value: Difficulty = Field(
        description="쉬움: 편안함, 초급자도 무난. 어려움: 난코스, 정확한 샷 요구. "
        "혼합: 코스마다 다르거나 둘 다 언급"
    )
    evidence: str = Field(description="원문에서 그대로 옮긴 근거 구절")


class OperatorFact(BaseModel):
    name: str = Field(description="운영하거나 소유한 기업, 기관 이름. 원문 표기 그대로")
    evidence: str = Field(description="원문에서 그대로 옮긴 근거 구절")


class CourseAttributes(BaseModel):
    """골프장 소개 글에서 뽑은 속성. 원문에 없으면 null로 둔다."""

    region: RegionFact | None = None
    holes: HolesFact | None = None
    drive: DriveFact | None = None
    difficulty: DifficultyFact | None = None
    operator: OperatorFact | None = None


ATTRIBUTE_NAMES: tuple[str, ...] = tuple(CourseAttributes.model_fields)
