package com.membershipflow.collect.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.membershipflow.collect.collector.CollectedPrice;
import com.membershipflow.collect.collector.CourseNameNormalizer;
import com.membershipflow.collect.collector.DongaHistoryCollector;
import com.membershipflow.collect.collector.DongaInfoCollector;
import com.membershipflow.collect.collector.RegionExtractor;
import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CourseAlias;
import com.membershipflow.collect.entity.CourseSourceMapping;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.repository.CollectRunRepository;
import com.membershipflow.collect.repository.CourseAliasRepository;
import com.membershipflow.collect.repository.CourseSourceMappingRepository;
import com.membershipflow.course.entity.CourseInfo;
import com.membershipflow.course.entity.CourseType;
import com.membershipflow.course.entity.MembershipCourse;
import com.membershipflow.course.entity.MembershipType;
import com.membershipflow.course.repository.CourseInfoRepository;
import com.membershipflow.course.repository.MembershipCourseRepository;
import com.membershipflow.price.entity.PriceHistory;
import com.membershipflow.price.repository.PriceHistoryRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class CollectPersistenceService {

    private static final String PARSER_VERSION = "1.0";

    private final CourseAliasRepository courseAliasRepository;
    private final CollectRunRepository collectRunRepository;
    private final MembershipCourseRepository membershipCourseRepository;
    private final CourseInfoRepository courseInfoRepository;
    private final PriceHistoryRepository priceHistoryRepository;
    private final CourseSourceMappingRepository courseSourceMappingRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Transactional
    public CollectRun startRun(CrawlSource source) {
        return collectRunRepository.save(
                CollectRun.builder()
                        .source(source)
                        .parserVersion(PARSER_VERSION)
                        .build());
    }

    @Transactional
    public void failRun(CollectRun run, String errorMessage) {
        run.fail(errorMessage);
        collectRunRepository.save(run);
    }

    @Transactional
    public CollectRun saveCollectedPrices(CrawlSource source, CollectRun run,
                                           List<CollectedPrice> prices) {
        int successCount = 0;
        int failCount = 0;
        int skippedCount = 0;
        int excludedCount = 0;
        int nonPositiveCount = 0;
        int sourceKeyMatchedCount = 0;
        List<PriceHistory> toSave = new ArrayList<>();
        Map<String, CourseAlias> aliases = loadAliases();
        Map<String, MembershipCourse> coursesBySourceKey = loadCoursesBySourceKey(source);

        List<MatchedPrice> matched = new ArrayList<>();
        for (CollectedPrice cp : prices) {
            if (cp.price() <= 0) {
                log.warn("[{}] 0 이하 가격 저장 제외: {} price={}원", source.getName(), cp.courseName(), cp.price());
                nonPositiveCount++;
                continue;
            }
            try {
                MembershipCourse course = cp.sourceKey() == null ? null : coursesBySourceKey.get(cp.sourceKey());
                if (course != null) {
                    sourceKeyMatchedCount++;
                } else {
                    course = findOrRegisterCourse(
                            cp.courseName(), cp.productName(), cp.region(), cp.courseType(),
                            cp.membershipType(), cp.holes(), aliases,
                            source.isAllowNewCourses());
                }
                if (course == null) {
                    skippedCount++;
                    continue;
                }
                matched.add(new MatchedPrice(cp, course));
            } catch (Exception e) {
                log.warn("[{}] 종목 저장 실패: {} - {}", source.getName(), cp.courseName(), e.getMessage());
                failCount++;
            }
        }

        Map<Long, List<Long>> otherSourcePrices = loadOtherSourcePrices(source, matched);

        List<MatchedPrice> accepted = new ArrayList<>();
        for (MatchedPrice m : matched) {
            CollectedPrice cp = m.price();
            MembershipCourse course = m.course();
            List<Long> referencePrices = course.getId() == null ? List.of()
                    : otherSourcePrices.getOrDefault(course.getId(), List.of());
            OptionalDouble median = PriceOutlierRule.referenceMedian(referencePrices);
            if (median.isPresent() && PriceOutlierRule.isOutlier(cp.price(), median.getAsDouble())) {
                log.warn("[이상탐지] 가격 이상치 저장 제외: source={} courseId={} courseName={} price={}원 다른출처중앙값={}원",
                        source.getName(), course.getId(), course.getName(), cp.price(),
                        Math.round(median.getAsDouble()));
                excludedCount++;
                continue;
            }
            accepted.add(m);
        }

        Collection<MatchedPrice> lowestPrices = keepLowestPerCourse(source, accepted);
        int duplicateCount = accepted.size() - lowestPrices.size();

        for (MatchedPrice m : lowestPrices) {
            CollectedPrice cp = m.price();
            MembershipCourse course = m.course();
            try {
                PriceHistory priceHistory = PriceHistory.builder()
                        .course(course)
                        .source(source)
                        .price(cp.price())
                        .collectRun(run)
                        .build();
                toSave.add(priceHistory);

                // 관리 상태의 MembershipCourse 변경은 저장 트랜잭션 커밋 시 반영
                course.updateLatestPrice(cp.price(), source.getName(), priceHistory.getCollectedAt());
                if (cp.sourceKey() != null) {
                    upsertSourceMapping(course, source, cp.sourceKey());
                }
                successCount++;
            } catch (Exception e) {
                log.warn("[{}] 종목 저장 실패: {} - {}", source.getName(), cp.courseName(), e.getMessage());
                failCount++;
            }
        }

        priceHistoryRepository.saveAll(toSave);
        run.complete(successCount, failCount);
        CollectRun savedRun = collectRunRepository.save(run);

        log.info("[{}] 저장 완료: 성공={}, 실패={}, 미매칭 건너뜀={}, 이상치 제외={}, 0 이하 가격 제외={}, 중복 행 제외={}, 링크 코드 매칭={}",
                source.getName(), successCount, failCount, skippedCount, excludedCount,
                nonPositiveCount, duplicateCount, sourceKeyMatchedCount);
        return savedRun;
    }

    private Collection<MatchedPrice> keepLowestPerCourse(CrawlSource source, List<MatchedPrice> prices) {
        Map<MembershipCourse, MatchedPrice> lowestByCourse = new LinkedHashMap<>();
        for (MatchedPrice m : prices) {
            lowestByCourse.merge(m.course(), m,
                    (lowest, next) -> next.price().price() < lowest.price().price() ? next : lowest);
        }
        List<String> duplicates = prices.stream()
                .filter(m -> lowestByCourse.get(m.course()) != m)
                .map(m -> m.price().courseName() + " courseId=" + m.course().getId()
                        + " price=" + m.price().price() + "원")
                .toList();
        if (!duplicates.isEmpty()) {
            log.warn("[{}] 같은 코스 중복 행 저장 제외: {}건 {}", source.getName(), duplicates.size(), duplicates);
        }
        return lowestByCourse.values();
    }

    private Map<String, MembershipCourse> loadCoursesBySourceKey(CrawlSource source) {
        if (!source.isMatchBySourceKey()) {
            return Map.of();
        }
        return courseSourceMappingRepository.findActiveCourseMappingsBySource(source).stream()
                .collect(Collectors.groupingBy(
                        CourseSourceMapping::getSourceKey,
                        Collectors.mapping(CourseSourceMapping::getCourse, Collectors.toList())))
                .entrySet().stream()
                .filter(entry -> entry.getValue().size() == 1)
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().get(0)));
    }

    private Map<Long, List<Long>> loadOtherSourcePrices(CrawlSource source, List<MatchedPrice> matched) {
        List<Long> courseIds = matched.stream()
                .map(m -> m.course().getId())
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (courseIds.isEmpty()) {
            return Map.of();
        }
        return priceHistoryRepository.findLatestPerSourceByCourseIds(courseIds).stream()
                .filter(row -> !source.getName().equals(row[1]))
                .collect(Collectors.groupingBy(
                        row -> ((Number) row[0]).longValue(),
                        Collectors.mapping(row -> ((Number) row[2]).longValue(), Collectors.toList())));
    }

    @Transactional
    public int saveHistory(CrawlSource source,
                           List<DongaHistoryCollector.HistoricalPrice> histories) {
        List<PriceHistory> toSave = new ArrayList<>();
        Map<String, CourseAlias> aliases = loadAliases();
        int nonPositiveCount = 0;

        for (DongaHistoryCollector.HistoricalPrice hp : histories) {
            if (hp.price() <= 0) {
                nonPositiveCount++;
                continue;
            }
            try {
                MembershipCourse course = findOrRegisterCourse(
                        hp.courseName(), null, null, hp.courseType(),
                        hp.membershipType(), null, aliases, true);

                boolean exists = priceHistoryRepository
                        .existsByCourseAndSourceAndCollectedAt(course, source, hp.collectedAt());
                if (!exists) {
                    toSave.add(PriceHistory.builder()
                            .course(course)
                            .source(source)
                            .price(hp.price())
                            .collectedAt(hp.collectedAt())
                            .build());
                }
            } catch (Exception e) {
                log.warn("[동아히스토리] 저장 실패: {} - {}", hp.courseName(), e.getMessage());
            }
        }

        if (nonPositiveCount > 0) {
            log.warn("[동아히스토리] 0 이하 가격 저장 제외: {}건", nonPositiveCount);
        }
        priceHistoryRepository.saveAll(toSave);
        log.info("[동아히스토리] 저장 완료: {}건", toSave.size());
        return toSave.size();
    }

    /**
     * 동아 상세페이지 골프장 부가정보 저장 (#141).
     * 코스 매칭은 alias → normalizer 정규화 후 기존 코스 조회만 수행 — 신규 등록 없음.
     */
    @Transactional
    public int saveCourseInfo(List<DongaInfoCollector.CollectedCourseInfo> infos) {
        Map<String, CourseAlias> aliases = loadAliases();
        int upserted = 0;
        int unmatched = 0;

        for (DongaInfoCollector.CollectedCourseInfo info : infos) {
            try {
                String canonicalName = resolveCanonicalName(info.courseName(), aliases);
                List<MembershipCourse> courses = membershipCourseRepository
                        .findAllByNameAndCourseType(canonicalName, CourseType.GOLF);
                if (courses.isEmpty()) {
                    log.debug("[동아부가정보] 매칭 코스 없음: {} (정규명: {})", info.courseName(), canonicalName);
                    unmatched++;
                    continue;
                }

                String region = RegionExtractor.extract(info.address());
                String greenFeesJson = info.greenFees() == null ? null
                        : objectMapper.writeValueAsString(info.greenFees());

                for (MembershipCourse course : courses) {
                    if (course.getRegion() == null && region != null) {
                        course.updateRegion(region);
                    }
                    upsertCourseInfo(course.getId(), info, greenFeesJson);
                    upserted++;
                }
            } catch (Exception e) {
                log.warn("[동아부가정보] 저장 실패: {} - {}", info.courseName(), e.getMessage());
            }
        }

        log.info("[동아부가정보] 저장 완료: upsert={}건, 미매칭 골프장={}곳", upserted, unmatched);
        return upserted;
    }

    private void upsertCourseInfo(Long courseId, DongaInfoCollector.CollectedCourseInfo info,
                                  String greenFeesJson) {
        courseInfoRepository.findByCourseId(courseId).ifPresentOrElse(
                existing -> existing.update(
                        info.address(), info.membershipIntro(), info.courseIntro(),
                        info.priceOutlook(), greenFeesJson, info.caddieFee(), info.cartFee()),
                () -> courseInfoRepository.save(CourseInfo.builder()
                        .courseId(courseId)
                        .address(info.address())
                        .membershipIntro(info.membershipIntro())
                        .courseIntro(info.courseIntro())
                        .priceOutlook(info.priceOutlook())
                        .greenFees(greenFeesJson)
                        .caddieFee(info.caddieFee())
                        .cartFee(info.cartFee())
                        .build()));
    }

    private MembershipCourse findOrRegisterCourse(String rawName, String productName, String region,
                                                  CourseType courseType, MembershipType collectedType,
                                                  Integer holes, Map<String, CourseAlias> aliases,
                                                  boolean allowNewCourses) {
        String trimmed = rawName == null ? "" : rawName.trim();

        String baseName;
        MembershipType extractedType;
        CourseAlias alias = aliases.get(trimmed);
        if (alias != null) {
            baseName = alias.getCanonicalName();
            extractedType = alias.getMembershipType();
        } else {
            CourseNameNormalizer.NormalizedCourse normalized = CourseNameNormalizer.normalize(trimmed);
            alias = aliases.get(normalized.name());
            baseName = alias != null ? alias.getCanonicalName() : normalized.name();
            extractedType = alias != null && alias.getMembershipType() != null
                    ? alias.getMembershipType()
                    : normalized.type();
        }
        String name = productName == null ? baseName : baseName + productName;

        MembershipType membershipType = alias != null && alias.getMembershipType() != null
                ? alias.getMembershipType()
                : collectedType != null ? collectedType
                : extractedType != null ? extractedType
                : MembershipType.REGULAR;

        return membershipCourseRepository
                .findByNameAndCourseTypeAndMembershipType(name, courseType, membershipType)
                .orElseGet(() -> {
                    if (!allowNewCourses) {
                        log.debug("미매칭 종목 건너뜀: {} (원본: {})", name, trimmed);
                        return null;
                    }
                    log.debug("신규 종목 등록: {} (원본: {})", name, trimmed);
                    return membershipCourseRepository.save(
                            MembershipCourse.builder()
                                    .name(name)
                                    .region(region)
                                    .courseType(courseType)
                                    .membershipType(membershipType)
                                    .holes(holes)
                                    .build());
                });
    }

    private void upsertSourceMapping(MembershipCourse course, CrawlSource source, String sourceKey) {
        courseSourceMappingRepository.findByCourseAndSource(course, source)
                .ifPresentOrElse(
                        existing -> existing.updateSourceKey(sourceKey),
                        () -> courseSourceMappingRepository.save(
                                CourseSourceMapping.builder()
                                        .course(course)
                                        .source(source)
                                        .sourceKey(sourceKey)
                                        .build()));
    }

    private String resolveCanonicalName(String rawName, Map<String, CourseAlias> aliases) {
        String trimmed = rawName == null ? "" : rawName.trim();
        CourseAlias alias = aliases.get(trimmed);
        if (alias != null) {
            return alias.getCanonicalName();
        }
        String normalizedName = CourseNameNormalizer.normalize(trimmed).name();
        CourseAlias normalizedAlias = aliases.get(normalizedName);
        return normalizedAlias != null ? normalizedAlias.getCanonicalName() : normalizedName;
    }

    private record MatchedPrice(CollectedPrice price, MembershipCourse course) {}

    private Map<String, CourseAlias> loadAliases() {
        return courseAliasRepository.findAll().stream()
                .collect(Collectors.toMap(CourseAlias::getAliasName, Function.identity()));
    }
}
