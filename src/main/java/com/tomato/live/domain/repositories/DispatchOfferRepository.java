package com.tomato.live.domain.repositories;

import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.OfferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOffer o WHERE o.id = :id")
    Optional<DispatchOffer> findByIdForUpdate(@Param("id") String id);

    List<DispatchOffer> findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(
            String riderId, OfferStatus status, Instant now);

    List<DispatchOffer> findByOrderId(String orderId);

    boolean existsByOrderIdAndStatusAndExpiresAtAfter(String orderId, OfferStatus status, Instant now);

    List<DispatchOffer> findByStatusAndExpiresAtLessThanEqual(OfferStatus status, Instant now);

    long countByRiderIdAndStatusAndExpiresAtAfter(String riderId, OfferStatus status, Instant now);

    long countByStatus(OfferStatus status);

    @Query("SELECT o.riderId FROM DispatchOffer o WHERE o.orderId = :orderId")
    List<String> findOfferedRiderIdsByOrderId(@Param("orderId") String orderId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DispatchOffer o SET o.status = 'CANCELLED', o.respondedAt = :now "
            + "WHERE o.orderId = :orderId AND o.id <> :acceptedOfferId AND o.status = 'PENDING'")
    int cancelOtherPendingOffers(@Param("orderId") String orderId,
                                 @Param("acceptedOfferId") String acceptedOfferId,
                                 @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DispatchOffer o SET o.status = 'CANCELLED', o.respondedAt = :now "
            + "WHERE o.orderId = :orderId AND o.status = 'PENDING'")
    int cancelAllPendingOffersForOrder(@Param("orderId") String orderId,
                                       @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DispatchOffer o SET o.status = 'EXPIRED', o.respondedAt = :now "
            + "WHERE o.id = :id AND o.status = 'PENDING'")
    int markExpiredIfPending(@Param("id") String id, @Param("now") Instant now);
}
