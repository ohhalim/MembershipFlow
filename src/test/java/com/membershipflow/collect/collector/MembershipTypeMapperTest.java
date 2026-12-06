package com.membershipflow.collect.collector;

import com.membershipflow.course.entity.MembershipType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class MembershipTypeMapperTest {

    @ParameterizedTest(name = "''{0}'' → {1}")
    @CsvSource({
            "일반,         REGULAR",
            "일반 정회원,  REGULAR",
            "정회원,       REGULAR",
            "주중,         WEEKDAY",
            "주말,         WEEKEND",
            "가족,         FAMILY",
            "부부,         FAMILY",
            "개인,         REGULAR",
            "개인회원,     REGULAR",
            "법인,         CORPORATE",
            "주주,         SHAREHOLDER",
            "우대,         PREFERRED",
            "남자,         MALE",
            "남성,         MALE",
            "'개인 남자',  MALE",
            "여자,         FEMALE",
            "여성,         FEMALE",
            "'개인 여자',  FEMALE",
    })
    @DisplayName("알려진 type2 문자열은 대응 MembershipType으로 매핑된다")
    void knownRaw_mapsToExpected(String raw, MembershipType expected) {
        // when
        MembershipType result = MembershipTypeMapper.map(raw.trim());

        // then
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest(name = "''{0}'' → REGULAR 폴백")
    @ValueSource(strings = {"알수없음", "특별회원", "", "  "})
    @DisplayName("알 수 없는 값은 REGULAR로 폴백한다")
    void unknownRaw_fallsBackToRegular(String raw) {
        // when
        MembershipType result = MembershipTypeMapper.map(raw);

        // then
        assertThat(result).isEqualTo(MembershipType.REGULAR);
    }

    @NullSource
    @ParameterizedTest
    @DisplayName("null 입력은 REGULAR를 반환한다")
    void nullRaw_returnsRegular(String raw) {
        // when
        MembershipType result = MembershipTypeMapper.map(raw);

        // then
        assertThat(result).isEqualTo(MembershipType.REGULAR);
    }

    @ParameterizedTest(name = "''{0}'' → {1}")
    @CsvSource({
            "프리빌리지,          프리빌리지",
            "프리빌리지(개인),    프리빌리지",
            "플러스,              플러스",
            "주중가족,            주중가족",
            "주중가족(분5000),    주중가족",
            "'주중가족 분5000',   주중가족",
            "주중개인,            주중개인",
            "'주중개인 분3000',   주중개인",
    })
    @DisplayName("구분 칸의 상품명은 코스명에 붙일 상품명으로 추출된다")
    void productRaw_extractsProductName(String raw, String expected) {
        assertThat(MembershipTypeMapper.productName(raw)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "''{0}'' → 상품명 없음")
    @ValueSource(strings = {"일반", "일반(개인)", "일반 분13000", "VIP(분13000)", "주중", "주중(남자)", "가족분담금", "골프텔(분3900)", ""})
    @DisplayName("회원권 종류와 분담금 표기만 있는 구분 칸은 상품명이 없다")
    void typeOnlyRaw_hasNoProductName(String raw) {
        assertThat(MembershipTypeMapper.productName(raw)).isNull();
    }

    @NullSource
    @ParameterizedTest
    @DisplayName("null 구분 칸은 상품명이 없다")
    void nullRaw_hasNoProductName(String raw) {
        assertThat(MembershipTypeMapper.productName(raw)).isNull();
    }
}
