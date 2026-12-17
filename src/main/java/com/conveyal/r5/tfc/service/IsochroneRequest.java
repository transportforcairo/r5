package com.conveyal.r5.tfc.service;

import java.util.ArrayList;
import java.util.List;

/**
 * A single-origin request: travel times from one point to every cell of the city's grid, over a departure window,
 * optionally once per fare cap. Field names follow the request model of the handover document (Table 4-4).
 */
public class IsochroneRequest {
    public String city;
    public double lat;
    public double lon;
    /** Service date, yyyy-mm-dd; the city's default date if missing. */
    public String date;
    /** Start and end of the departure window, HH:MM. */
    public String fromTime = "07:30";
    public String toTime = "08:30";
    public int maxTripMinutes = 90;
    /** Travel time percentiles across the departure window. */
    public List<Integer> percentiles = new ArrayList<>(List.of(50));
    /**
     * Fare caps in minor units (piastres for EGP). Empty means fares are ignored and the faster time-only router is
     * used; otherwise one result per cap, all from one fare-aware search.
     */
    public List<Integer> fareCaps = new ArrayList<>();
    /**
     * Departure times sampled across the window. Defaults: 5 with fare caps (a first view; 20 is recommended for
     * reports) and 60 without.
     */
    public Integer samples;
    /** Walking speed in metres per second. */
    public double walkSpeed = 1.3;
    public int maxWalkMinutes = 20;
    /**
     * IDs of feeds whose hail-and-ride (GTFS continuous pick-up and drop-off) is switched off: their vehicles stop only
     * at stops. Empty uses hail-and-ride wherever the feeds allow it.
     */
    public List<String> hailAndRideOff = new ArrayList<>();
    /** Also compute the results with hail-and-ride switched off for every feed, to show what it adds. */
    public boolean compareWithoutHailAndRide;
}
