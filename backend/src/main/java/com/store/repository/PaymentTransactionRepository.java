package com.store.repository;

import com.store.entity.PaymentTransaction;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, Long> {
    Optional<PaymentTransaction> findByProviderTxnRef(String providerTxnRef);

    List<PaymentTransaction> findAllByOrderByCreatedAtDesc();

    @Query("SELECT pt.order.orderId FROM PaymentTransaction pt WHERE pt.providerTxnRef = :providerTxnRef")
    Optional<Long> findOrderIdByProviderTxnRef(@Param("providerTxnRef") String providerTxnRef);

    @Query("SELECT pt.order.orderId FROM PaymentTransaction pt WHERE pt.id = :id")
    Optional<Long> findOrderIdById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT pt FROM PaymentTransaction pt WHERE pt.id = :id")
    Optional<PaymentTransaction> findByIdForUpdate(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT pt FROM PaymentTransaction pt WHERE pt.providerTxnRef = :providerTxnRef")
    Optional<PaymentTransaction> findByProviderTxnRefForUpdate(@Param("providerTxnRef") String providerTxnRef);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT pt FROM PaymentTransaction pt WHERE pt.order.orderId = :orderId ORDER BY pt.id ASC")
    List<PaymentTransaction> findByOrderIdForUpdate(@Param("orderId") Long orderId);

    List<PaymentTransaction> findByOrderOrderIdOrderByCreatedAtDesc(Long orderId);
}
