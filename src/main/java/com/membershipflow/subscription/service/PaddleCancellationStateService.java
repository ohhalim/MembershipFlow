package com.membershipflow.subscription.service;

import com.membershipflow.subscription.entity.PaddleCancellationRequest;
import com.membershipflow.subscription.entity.Subscription;
import com.membershipflow.subscription.entity.SubscriptionStatus;
import com.membershipflow.subscription.repository.PaddleCancellationRequestRepository;
import com.membershipflow.subscription.repository.SubscriptionRepository;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaddleCancellationStateService {

    private static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");

    private final PaddleCancellationRequestRepository requestRepository;
    private final SubscriptionRepository subscriptionRepository;

    @Transactional
    public void request(String externalSubscriptionId) {
        if (!isRequested(externalSubscriptionId)) {
            requestRepository.save(new PaddleCancellationRequest(
                    externalSubscriptionId, LocalDateTime.now(SERVICE_ZONE)));
        }
    }

    @Transactional(readOnly = true)
    public boolean isRequested(String externalSubscriptionId) {
        return requestRepository.existsByExternalSubscriptionId(externalSubscriptionId);
    }

    @Transactional(readOnly = true)
    public List<String> findRequested() {
        return requestRepository.findAll().stream()
                .map(PaddleCancellationRequest::getExternalSubscriptionId)
                .toList();
    }

    @Transactional(readOnly = true)
    public boolean hasPaidPeriod(String externalSubscriptionId) {
        return subscriptionRepository.findByExternalSubscriptionId(externalSubscriptionId)
                .filter(subscription -> !subscription.getMember().isWithdrawn())
                .filter(subscription -> subscription.isActiveAt(LocalDateTime.now(SERVICE_ZONE)))
                .isPresent();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void complete(String externalSubscriptionId) {
        subscriptionRepository.findByExternalSubscriptionIdForUpdate(externalSubscriptionId)
                .filter(subscription -> subscription.getStatus() == SubscriptionStatus.ACTIVE)
                .ifPresent(Subscription::cancel);
        requestRepository.deleteByExternalSubscriptionId(externalSubscriptionId);
    }

    @Transactional
    public void confirmCanceled(String externalSubscriptionId) {
        requestRepository.deleteByExternalSubscriptionId(externalSubscriptionId);
    }

    @Transactional
    public void confirmScheduled(String externalSubscriptionId, LocalDateTime occurredAt) {
        requestRepository.deleteRequestedUntil(externalSubscriptionId, occurredAt);
    }
}
