package com.membershipflow.subscription.scheduler;

import com.membershipflow.subscription.service.PaddleCancellationService;
import com.membershipflow.subscription.service.PaddleCancellationStateService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaddleCancellationScheduler {

    private final PaddleCancellationStateService stateService;
    private final PaddleCancellationService      cancellationService;

    @Scheduled(cron = "0 15 * * * *")
    public void retryRequestedCancellations() {
        List<String> subscriptionIds = stateService.findRequested();
        if (subscriptionIds.isEmpty()) return;

        log.info("Paddle 구독 해지 재시도 대상: {}건", subscriptionIds.size());
        for (String subscriptionId : subscriptionIds) {
            try {
                cancellationService.cancel(subscriptionId);
                log.info("Paddle 구독 해지 재시도 완료: subscriptionId={}", subscriptionId);
            } catch (Exception e) {
                log.error("Paddle 구독 해지 재시도 실패: subscriptionId={}", subscriptionId, e);
            }
        }
    }
}
