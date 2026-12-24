package com.membershipflow.subscription.service;

import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaddleWebhookHandler {

    private final PaddleWebhookService webhookService;
    private final PaddleRefundService refundService;
    private final PaddleCancellationService cancellationService;

    public void handle(String rawBody, String signatureHeader) {
        process(rawBody, signatureHeader).ifPresent(refunded -> {
            cancellationService.cancel(refunded.externalSubscriptionId());
            webhookService.record(refunded);
        });
    }

    private Optional<PaddleWebhookService.RefundedSubscription> process(
            String rawBody, String signatureHeader) {
        try {
            return webhookService.handle(rawBody, signatureHeader);
        } catch (PaddlePaymentRefusedException e) {
            refundService.recordRefusedPayment(e);
            throw e;
        }
    }
}
