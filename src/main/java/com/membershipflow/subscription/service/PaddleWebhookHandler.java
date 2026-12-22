package com.membershipflow.subscription.service;

import com.membershipflow.subscription.client.PaddlePaymentsClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaddleWebhookHandler {

    private final PaddleWebhookService webhookService;
    private final PaddlePaymentsClient paymentsClient;

    public void handle(String rawBody, String signatureHeader) {
        webhookService.handle(rawBody, signatureHeader).ifPresent(refunded -> {
            paymentsClient.ensureSubscriptionCanceled(refunded.externalSubscriptionId());
            webhookService.record(refunded);
        });
    }
}
