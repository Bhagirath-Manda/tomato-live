package com.tomato.live;

import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderStatus;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.LocationStore;
import com.tomato.live.location.NearbyRider;
import com.tomato.live.location.RiderLocation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class LocationAndOfflineIntegrationTest {

    @Autowired private LocationStore locationStore;
    @Autowired private LocationService locationService;
    @Autowired private RiderRepository riderRepository;

    @Test
    void findsNearestOnlineRidersAndMarksSilentRidersOffline() {
        locationStore.clear();
        double baseLat = 12.9500;
        double baseLng = 77.6400;

        Rider near = riderRepository.save(new Rider(UUID.randomUUID().toString(), "near", 2));
        Rider far = riderRepository.save(new Rider(UUID.randomUUID().toString(), "far", 2));
        Rider silent = riderRepository.save(new Rider(UUID.randomUUID().toString(), "silent", 2));

        Instant now = Instant.now();
        near.setLastLocation(baseLat + 0.002, baseLng, now);
        far.setLastLocation(baseLat + 0.02, baseLng, now);
        silent.setLastLocation(baseLat + 0.001, baseLng, now.minusSeconds(120));
        riderRepository.saveAll(List.of(near, far, silent));

        locationStore.updateLocation(new RiderLocation(near.getId(), baseLat + 0.002, baseLng, 0.0, 5.0, now));
        locationStore.updateLocation(new RiderLocation(far.getId(), baseLat + 0.02, baseLng, 0.0, 5.0, now));
        locationStore.updateLocation(new RiderLocation(silent.getId(), baseLat + 0.001, baseLng, 0.0, 0.0, now.minusSeconds(120)));

        // Query nearest active riders — silent rider must be excluded
        List<NearbyRider> found = locationStore.findNearestRiders(baseLat, baseLng, 5.0, 10, now.minusSeconds(60));
        assertEquals(2, found.size());
        assertEquals(near.getId(), found.get(0).riderId());
        assertEquals(far.getId(), found.get(1).riderId());
        assertTrue(found.get(0).distanceKm() < found.get(1).distanceKm());

        // Trigger reaper (test profile offline threshold is 2s)
        locationService.reapSilentRiders();
        Rider reloadedSilent = riderRepository.findById(silent.getId()).orElseThrow();
        Rider reloadedNear = riderRepository.findById(near.getId()).orElseThrow();
        assertEquals(RiderStatus.OFFLINE, reloadedSilent.getStatus());
        assertEquals(RiderStatus.ONLINE, reloadedNear.getStatus());
        assertFalse(locationStore.getLocation(silent.getId()).isPresent());
    }
}
