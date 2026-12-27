package com.tomato.live.domain.repositories;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, String> {

    Optional<Order> findByCustomerIdAndIdempotencyKey(String customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Order o SET o.riderId = :riderId, o.assignedAt = :assignedAt, o.updatedAt = :assignedAt "
            + "WHERE o.id = :orderId AND o.riderId IS NULL AND o.status = 'READY'")
    int tryAssignRider(@Param("orderId") String orderId,
                       @Param("riderId") String riderId,
                       @Param("assignedAt") Instant assignedAt);

    List<Order> findByRiderIdAndStatusIn(String riderId, Collection<OrderStatus> statuses);

    List<Order> findByStatusIn(Collection<OrderStatus> statuses);

    List<Order> findByStatusAndRiderIdIsNull(OrderStatus status);

    long countByStatus(OrderStatus status);

    long countByStatusAndRiderIdIsNull(OrderStatus status);
}
