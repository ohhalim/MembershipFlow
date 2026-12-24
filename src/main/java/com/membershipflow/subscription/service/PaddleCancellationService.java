package com.membershipflow.subscription.service;

import com.membershipflow.subscription.client.PaddlePaymentsClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaddleCancellationService {

    private final PaddleCancellationStateService stateService;
    private final PaddlePaymentsClient paymentsClient;

    public void cancel(String externalSubscriptionId) {
        if (stateService.hasPaidPeriod(externalSubscriptionId)) {
            paymentsClient.ensureRenewalStopped(externalSubscriptionId);
        } else {
            paymentsClient.ensureSubscriptionCanceled(externalSubscriptionId);
        }
        stateService.complete(externalSubscriptionId);
    }
}
