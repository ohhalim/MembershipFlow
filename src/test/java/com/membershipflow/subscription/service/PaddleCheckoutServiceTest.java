package com.membershipflow.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import com.membershipflow.subscription.client.PaddleAuthenticationException;
import com.membershipflow.subscription.client.PaddleCircuitOpenException;
import com.membershipflow.subscription.client.PaddlePaymentsClient;
import com.membershipflow.subscription.client.PaddleTransactionRejectedException;
import com.membershipflow.subscription.dto.PaddleTransactionResponse;
import com.membershipflow.subscription.entity.BillingCycle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaddleCheckoutServiceTest {

    @Mock
    private PaddleCheckoutStateService stateService;
    @Mock
    private PaddlePriceResolver priceResolver;
    @Mock
    private PaddlePaymentsClient paymentsClient;

    private PaddleCheckoutService service;
    private PaddleCheckoutStateService.CheckoutContext context;

    @BeforeEach
    void setUp() {
        service = new PaddleCheckoutService(stateService, priceResolver, paymentsClient);
        context = new PaddleCheckoutStateService.CheckoutContext(
                "attempt-id", 10L, 20L, BillingCycle.MONTHLY, null, null, null);
    }

    @Test
    void createTransaction_attachesCreatedTransaction() {
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenReturn("txn_test");

        PaddleTransactionResponse response = service.createTransaction(10L, 20L);

        assertThat(response.transactionId()).isEqualTo("txn_test");
        verify(stateService).attachTransaction("attempt-id", "txn_test");
        verify(stateService, never()).failUnattachedAttempt("attempt-id");
    }

    @Test
    void createTransaction_sendsCouponDiscountAndAnswersDiscountRate() {
        context = new PaddleCheckoutStateService.CheckoutContext(
                "attempt-id", 10L, 20L, BillingCycle.MONTHLY, null, "dsc_attendance", 10);
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, "dsc_attendance"))
                .thenReturn("txn_test");

        PaddleTransactionResponse response = service.createTransaction(10L, 20L);

        assertThat(response.transactionId()).isEqualTo("txn_test");
        assertThat(response.discountRate()).isEqualTo(10);
        verify(stateService).attachTransaction("attempt-id", "txn_test");
    }

    @Test
    void createTransaction_returnsExistingTransactionWithoutCreatingAnotherOne() {
        context = new PaddleCheckoutStateService.CheckoutContext(
                "attempt-id", 10L, 20L, BillingCycle.MONTHLY, "txn_existing", null, null);
        when(stateService.create(10L, 20L)).thenReturn(context);

        PaddleTransactionResponse response = service.createTransaction(10L, 20L);

        assertThat(response.transactionId()).isEqualTo("txn_existing");
        verify(paymentsClient, never()).createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null);
        verify(stateService, never()).attachTransaction("attempt-id", "txn_existing");
    }

    @Test
    void createTransaction_marksAttemptFailedForExplicitClientRejection() {
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenThrow(new PaddleTransactionRejectedException(new RuntimeException()));

        assertThatThrownBy(() -> service.createTransaction(10L, 20L))
                .isInstanceOf(BusinessException.class);

        verify(stateService).failUnattachedAttempt("attempt-id");
        verify(stateService, never()).attachTransaction("attempt-id", "txn_test");
    }

    @Test
    void createTransaction_marksAttemptFailedForServerErrorOrTimeout() {
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenThrow(new BusinessException(ErrorCode.PAYMENT_FAILED_ERROR));

        assertThatThrownBy(() -> service.createTransaction(10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_FAILED_ERROR));

        verify(stateService).failUnattachedAttempt("attempt-id");
        verify(stateService, never()).attachTransaction(any(), any());
    }

    @Test
    void createTransaction_marksAttemptFailedForUnexpectedFailure() {
        stubNewCheckout();
        IllegalStateException failure = new IllegalStateException("unexpected");
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.createTransaction(10L, 20L)).isSameAs(failure);

        verify(stateService).failUnattachedAttempt("attempt-id");
        verify(stateService, never()).attachTransaction(any(), any());
    }

    @Test
    void createTransaction_marksAttemptFailedAndAnswersUnavailableWhenPaddleAuthenticationFails() {
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenThrow(new PaddleAuthenticationException(new RuntimeException()));

        assertThatThrownBy(() -> service.createTransaction(10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(
                        exception.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_TEMPORARILY_UNAVAILABLE));

        verify(stateService).failUnattachedAttempt("attempt-id");
        verify(stateService, never()).attachTransaction(any(), any());
    }

    @Test
    void createTransaction_marksAttemptFailedAndAnswersUnavailableWhenCircuitIsOpen() {
        stubNewCheckout();
        when(paymentsClient.createTransaction(
                "pri_monthly", "attempt-id", 10L, 20L, null))
                .thenThrow(new PaddleCircuitOpenException(new RuntimeException()));

        assertThatThrownBy(() -> service.createTransaction(10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_TEMPORARILY_UNAVAILABLE));

        verify(stateService).failUnattachedAttempt("attempt-id");
        verify(stateService, never()).attachTransaction("attempt-id", "txn_test");
    }

    private void stubNewCheckout() {
        when(stateService.create(10L, 20L)).thenReturn(context);
        when(priceResolver.resolve(BillingCycle.MONTHLY)).thenReturn("pri_monthly");
    }
}
