package com.membershipflow.subscription.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaddleWebhookHandler {

    private final PaddleWebhookService webhookService;
    private final PaddleCancellationService cancellationService;

    public void handle(String rawBody, String signatureHeader) {
        webhookService.handle(rawBody, signatureHeader).ifPresent(refunded -> {
            cancellationService.cancel(refunded.externalSubscriptionId());
            webhookService.record(refunded);
        });
    }
}
