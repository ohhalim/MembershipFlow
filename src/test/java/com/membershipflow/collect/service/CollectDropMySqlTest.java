package com.membershipflow.collect.service;

import com.membershipflow.collect.entity.CollectRun;
import com.membershipflow.collect.entity.CrawlSource;
import com.membershipflow.collect.repository.CollectRunRepository;
import com.membershipflow.collect.repository.CrawlSourceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
class CollectDropMySqlTest {

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("membershipflow");

    @Autowired
    AnomalyDetectionService anomalyDetectionService;
    @Autowired
    CollectRunRepository collectRunRepository;
    @Autowired
    CrawlSourceRepository crawlSourceRepository;

    @AfterEach
    void tearDown() {
        collectRunRepository.deleteAll();
    }

    @Test
    @DisplayName("직전 실행이 실패했으면 그 앞에서 저장에 성공한 실행과 수집량을 비교한다")
    void comparesWithLastRunThatSavedPrices(CapturedOutput output) {
        CrawlSource source = source("시세닷컴");
        completedRun(source, 100);
        failedRun(source);
        CollectRun current = completedRun(source, 40);

        anomalyDetectionService.checkCollectDrop(source, current);

        assertThat(output).contains("[이상탐지] 수집량 급감: source=시세닷컴 이전=100건 → 이번=40건");
    }

    @Test
    @DisplayName("다른 출처의 실행이나 저장 성공 이력이 없는 출처는 비교하지 않는다")
    void ignoresOtherSourcesAndEmptyHistory(CapturedOutput output) {
        completedRun(source("동아골프"), 300);
        CrawlSource source = source("시세닷컴");
        failedRun(source);
        CollectRun current = completedRun(source, 40);

        anomalyDetectionService.checkCollectDrop(source, current);

        assertThat(output).doesNotContain("수집량 급감");
    }

    private CrawlSource source(String name) {
        return crawlSourceRepository.findByName(name).orElseThrow();
    }

    private CollectRun completedRun(CrawlSource source, int successCount) {
        CollectRun run = CollectRun.builder().source(source).parserVersion("1.0").build();
        run.complete(successCount, 0);
        return collectRunRepository.save(run);
    }

    private void failedRun(CrawlSource source) {
        CollectRun run = CollectRun.builder().source(source).parserVersion("1.0").build();
        run.fail("HTML 요청 실패");
        collectRunRepository.save(run);
    }
}
