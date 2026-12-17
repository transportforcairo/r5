package com.conveyal.r5.tfc.service;

import java.util.ArrayList;
import java.util.List;

/**
 * A request to explain how to travel between two places: the route options found over a departure window, with their
 * travel times and fares.
 */
public class RoutesRequest {
    public String city;
    public double fromLat;
    public double fromLon;
    public double toLat;
    public double toLon;
    /** Service date, yyyy-mm-dd; the city's default date if missing. */
    public String date;
    public String fromTime = "07:30";
    public String toTime = "08:30";
    public int maxTripMinutes = 90;
    /** Only journeys costing at most this much (minor units, such as piastres); null for no limit. */
    public Integer maxFare;
    /** Departure times sampled across the window. */
    public int samples = 10;
    public double walkSpeed = 1.3;
    public int maxWalkMinutes = 20;
    /** At most this many route options are returned. */
    public int maxOptions = 6;
    /** IDs of feeds whose hail-and-ride is switched off (see IsochroneRequest.hailAndRideOff). */
    public List<String> hailAndRideOff = new ArrayList<>();
}
