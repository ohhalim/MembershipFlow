package com.membershipflow.collect.collector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RegionExtractorTest {

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("주소 접두어에서 시/도 축약 지역명을 추출한다")
    @CsvSource({
            "서울특별시 강남구 테헤란로 1,          서울",
            "경기도 용인시 기흥구 석성로521번길 169, 경기",
            "인천광역시 중구 공항로 1,              인천",
            "강원특별자치도 춘천시 남산면 1,        강원",
            "강원도 원주시 지정면 1,                강원",
            "충청북도 청주시 상당구 1,              충북",
            "충청남도 천안시 동남구 1,              충남",
            "대전광역시 유성구 1,                   대전",
            "세종특별자치시 연기면 1,               세종",
            "전북특별자치도 군산시 1,               전북",
            "전라북도 익산시 1,                     전북",
            "전라남도 순천시 1,                     전남",
            "광주광역시 북구 1,                     광주",
            "경상북도 경주시 1,                     경북",
            "경상남도 김해시 1,                     경남",
            "대구광역시 수성구 1,                   대구",
            "울산광역시 울주군 1,                   울산",
            "부산광역시 기장군 1,                   부산",
            "제주특별자치도 서귀포시 1,             제주",
    })
    void extract_knownPrefixes_returnsShortRegion(String address, String expected) {
        assertThat(RegionExtractor.extract(address)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("소재지를 말하는 문장이면 지역명을 추출한다")
    @CsvSource(delimiter = '|', value = {
            "경기도 성남시 분당에 위치하고 있으며 강남 기준 약 20-30분입니다. | 경기",
            "경기도 파주에 위치하여 서울과 가깝고                          | 경기",
            "대전 유성구에 위치하고 있으며                                  | 대전",
    })
    void extract_locationSentence_returnsRegion(String address, String expected) {
        assertThat(RegionExtractor.extract(address)).isEqualTo(expected);
    }

    @ParameterizedTest
    @DisplayName("다른 도시와의 거리를 안내하는 문장이면 null을 반환한다")
    @ValueSource(strings = {
            "서울에서 가까운 경기도 고양시에 위치하고 있으며",
            "서울 강남기준 약 30킬로미터 정도에 위치하면서",
            "서울 강남 / 서초 / 송파지역에서는 약 50~60분 이내",
            "서울 요금소 기준 1시간 이내의 접근성을 가지고 있는",
            "대구광역시에서 1시간 이내 위치",
            "대구광역시에서 30분이면 도착할 수 있으며",
            "서울에서 출발하면 1시간",
            "대구, 경주, 구미, 안동, 울산 등 어느 지역에서도 편리한 교통",
            "부산 서부 및 북부 그리고 김해 및 창원 등에서 30분",
            "경기도 안성에서 30분, 대전에서 40분",
    })
    void extract_distanceGuide_returnsNull(String address) {
        assertThat(RegionExtractor.extract(address)).isNull();
    }

    @Test
    @DisplayName("시/도로 시작하지 않는 주소는 null을 반환한다")
    void extract_unknownPrefix_returnsNull() {
        assertThat(RegionExtractor.extract("용인시 기흥구 어딘가")).isNull();
    }

    @Test
    @DisplayName("null·빈 주소는 null을 반환한다")
    void extract_nullOrBlank_returnsNull() {
        assertThat(RegionExtractor.extract(null)).isNull();
        assertThat(RegionExtractor.extract("  ")).isNull();
    }
}
