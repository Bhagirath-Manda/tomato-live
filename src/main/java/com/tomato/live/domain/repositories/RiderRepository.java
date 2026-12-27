package com.tomato.live.domain.repositories;

import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RiderRepository extends JpaRepository<Rider, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rider r WHERE r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Rider r SET r.activeOrderCount = r.activeOrderCount + 1 "
            + "WHERE r.id = :id AND r.activeOrderCount < r.capacity")
    int tryReserveCapacitySlot(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Rider r SET r.activeOrderCount = CASE WHEN r.activeOrderCount > 0 THEN r.activeOrderCount - 1 ELSE 0 END "
            + "WHERE r.id = :id")
    int releaseCapacitySlot(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Rider r SET r.status = :status, r.lastLat = :lat, r.lastLng = :lng, r.lastSeenAt = :seenAt "
            + "WHERE r.id = :id")
    int updateLocationSnapshot(@Param("id") String id,
                               @Param("status") RiderStatus status,
                               @Param("lat") double lat,
                               @Param("lng") double lng,
                               @Param("seenAt") Instant seenAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Rider r SET r.status = 'OFFLINE' WHERE r.id IN :ids AND r.status = 'ONLINE'")
    int markOfflineByIds(@Param("ids") List<String> ids);

    long countByStatus(RiderStatus status);

    @Query("SELECT r FROM Rider r WHERE r.id IN :ids")
    List<Rider> findAllByIdIn(@Param("ids") List<String> ids);
}
