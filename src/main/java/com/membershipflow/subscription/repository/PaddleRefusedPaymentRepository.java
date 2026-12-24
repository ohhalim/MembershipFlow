package com.membershipflow.subscription.repository;

import com.membershipflow.subscription.entity.PaddleRefusedPayment;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaddleRefusedPaymentRepository extends JpaRepository<PaddleRefusedPayment, Long> {

    Optional<PaddleRefusedPayment> findByExternalTransactionId(String externalTransactionId);
}
