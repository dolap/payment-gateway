package com.paymentgateway.payment;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Loads with {@code SELECT ... FOR UPDATE}. Concurrent operations on one payment queue up on the
     * row lock and each sees the previous one's result, so two captures can never both succeed.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findForUpdate(@Param("id") UUID id);

    /** Same row lock, looked up the way a provider's webhook identifies a payment. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.provider = :provider and p.providerReference = :reference")
    Optional<Payment> findForUpdateByProviderAndProviderReference(
            @Param("provider") String provider, @Param("reference") String reference);
}
