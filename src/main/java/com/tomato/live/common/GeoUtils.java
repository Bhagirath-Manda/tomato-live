package com.tomato.live.common;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private GeoUtils() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public static long estimateTravelSeconds(double distanceKm, double avgSpeedKmh) {
        if (distanceKm <= 0.0) {
            return 0L;
        }
        double speed = avgSpeedKmh > 0.0 ? avgSpeedKmh : 25.0;
        // Apply a mild 1.25x urban road-routing factor over straight-line Haversine distance
        double roadDistanceKm = distanceKm * 1.25;
        return Math.max(30L, Math.round((roadDistanceKm / speed) * 3600.0));
    }

    public static void validateCoordinates(double lat, double lng) {
        if (Double.isNaN(lat) || Double.isInfinite(lat) || lat < -90.0 || lat > 90.0) {
            throw ApiException.badRequest("INVALID_COORDINATES", "Latitude must be between -90 and 90");
        }
        if (Double.isNaN(lng) || Double.isInfinite(lng) || lng < -180.0 || lng > 180.0) {
            throw ApiException.badRequest("INVALID_COORDINATES", "Longitude must be between -180 and 180");
        }
    }
}
