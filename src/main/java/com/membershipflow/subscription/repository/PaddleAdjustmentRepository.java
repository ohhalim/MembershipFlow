package com.membershipflow.subscription.repository;

import com.membershipflow.subscription.entity.PaddleAdjustment;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaddleAdjustmentRepository extends JpaRepository<PaddleAdjustment, Long> {

    Optional<PaddleAdjustment> findByExternalAdjustmentId(String externalAdjustmentId);

    List<PaddleAdjustment> findByExternalTransactionIdAndStatus(
            String externalTransactionId, String status);
}
