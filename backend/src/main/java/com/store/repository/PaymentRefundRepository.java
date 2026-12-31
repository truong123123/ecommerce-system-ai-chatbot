package com.store.repository;

import com.store.entity.PaymentRefund;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, Long> {
    List<PaymentRefund> findByPaymentTransactionIdOrderByRequestedAtDesc(Long paymentTransactionId);
    Optional<PaymentRefund> findByIdAndPaymentTransactionId(Long id, Long paymentTransactionId);
}
