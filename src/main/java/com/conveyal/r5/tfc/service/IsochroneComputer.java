package com.conveyal.r5.tfc.service;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.SoftwareVersion;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.WebMercatorExtents;
import com.conveyal.r5.analyst.cluster.TravelTimeSurfaceTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.api.util.TransitModes;
import com.conveyal.r5.transit.TransportNetwork;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.conveyal.r5.analyst.WebMercatorExtents.DEFAULT_ZOOM;
import static com.conveyal.r5.profile.FastRaptorWorker.UNREACHED;

/** Runs an {@link IsochroneRequest} on a city's network and shapes the result for the web interface. */
public class IsochroneComputer {

    static final int MAX_SAMPLES = 200;
    static final int MAX_FARE_CAPS = 10;

    /** Check the request and fill in defaults. Throws IllegalArgumentException with a message for the caller. */
    static void validate (IsochroneRequest r, CityNetwork city) {
        if (r.date == null) r.date = city.defaultDate();
        if (r.date == null) throw new IllegalArgumentException("No date given and the city has no default date.");
        LocalDate.parse(r.date);
        int from = seconds(r.fromTime), to = seconds(r.toTime);
        if (to <= from) throw new IllegalArgumentException("toTime must be after fromTime.");
        if (r.maxTripMinutes < 1 || r.maxTripMinutes > 180) {
            throw new IllegalArgumentException("maxTripMinutes must be between 1 and 180.");
        }
        if (r.percentiles == null || r.percentiles.isEmpty()) r.percentiles = new ArrayList<>(List.of(50));
        for (int p : r.percentiles) {
            if (p < 1 || p > 99) throw new IllegalArgumentException("Percentiles must be between 1 and 99.");
        }
        if (r.fareCaps == null) r.fareCaps = new ArrayList<>();
        if (r.fareCaps.size() > MAX_FARE_CAPS) {
            throw new IllegalArgumentException("At most " + MAX_FARE_CAPS + " fare caps per request.");
        }
        for (int cap : r.fareCaps) if (cap < 0) throw new IllegalArgumentException("Fare caps must not be negative.");
        if (r.samples == null) r.samples = r.fareCaps.isEmpty() ? 60 : 5;
        if (r.samples < 1 || r.samples > MAX_SAMPLES) {
            throw new IllegalArgumentException("samples must be between 1 and " + MAX_SAMPLES + ".");
        }
        if (r.walkSpeed <= 0 || r.walkSpeed > 3) throw new IllegalArgumentException("walkSpeed must be in (0, 3] m/s.");
        if (!city.analysisEnvelope().contains(r.lon, r.lat)) {
            throw new IllegalArgumentException("The origin is outside the city's analysis area.");
        }
        r.hailAndRideOff = checkHailAndRideOff(r.hailAndRideOff, city);
    }

    /** The feeds named, each a feed of the city, sorted and without repeats (so equal requests share a cache entry). */
    static List<String> checkHailAndRideOff (List<String> feeds, CityNetwork city) {
        if (feeds == null) return new ArrayList<>();
        java.util.Set<String> known = city.feedIds();
        java.util.TreeSet<String> off = new java.util.TreeSet<>();
        for (String f : feeds) {
            if (!known.contains(f)) throw new IllegalArgumentException("This network has no feed " + f + ".");
            off.add(f);
        }
        return new ArrayList<>(off);
    }

    /** How hail-and-ride was used, for the provenance of results. */
    static String hailAndRideNote (List<String> off) {
        return off.isEmpty() ? "on wherever the feeds allow continuous pick-up and drop-off"
                : "switched off for " + String.join(", ", off);
    }

    /** Seconds after midnight as HH:MM. */
    static String clock (int secondsAfterMidnight) {
        int minutes = (secondsAfterMidnight + 30) / 60;
        return String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    static int seconds (String hhmm) {
        try {
            return LocalTime.parse(hhmm).toSecondOfDay();
        } catch (Exception e) {
            throw new IllegalArgumentException("Times must be HH:MM, not " + hhmm);
        }
    }

    /** Compute travel times; the request must have been validated. */
    static Map<String, Object> compute (IsochroneRequest r, CityNetwork city) {
        TransportNetwork network = city.network();
        long start = System.nanoTime();
        WebMercatorExtents extents = WebMercatorExtents.forWgsEnvelope(city.analysisEnvelope(), DEFAULT_ZOOM);
        List<Map<String, Object>> results = results(r, city, extents, r.hailAndRideOff);
        Map<String, Object> comparison = null;
        if (r.compareWithoutHailAndRide) {
            List<String> allOff = new ArrayList<>(city.hailAndRideFeeds());
            comparison = new LinkedHashMap<>();
            comparison.put("hailAndRideOff", allOff);
            comparison.put("results", results(r, city, extents, allOff));
        }
        long ms = (System.nanoTime() - start) / 1_000_000;

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("city", city.config.id);
        response.put("request", r);
        response.put("grid", grid(extents));
        response.put("results", results);
        if (comparison != null) response.put("withoutHailAndRide", comparison);
        response.put("computeMillis", ms);
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("r5Version", SoftwareVersion.instance.version);
        provenance.put("r5Commit", SoftwareVersion.instance.commit);
        provenance.put("networkKey", city.key());
        provenance.put("fares", r.fareCaps.isEmpty() ? null : FARES);
        provenance.put("router", r.fareCaps.isEmpty() ? "time-only (RAPTOR)" : "fare-aware (McRAPTOR)");
        provenance.put("hailAndRide", hailAndRideNote(r.hailAndRideOff));
        response.put("provenance", provenance);
        return response;
    }

    /** One result per fare cap (or one without fares), with hail-and-ride switched off for the given feeds. */
    private static List<Map<String, Object>> results (
            IsochroneRequest r, CityNetwork city, WebMercatorExtents extents, List<String> hailAndRideOff
    ) {
        TransportNetwork network = city.network();
        TravelTimeSurfaceTask task = new TravelTimeSurfaceTask();
        task.date = LocalDate.parse(r.date);
        task.fromTime = seconds(r.fromTime);
        task.toTime = seconds(r.toTime);
        task.fromLat = r.lat;
        task.fromLon = r.lon;
        task.accessModes = EnumSet.of(LegMode.WALK);
        task.directModes = EnumSet.of(LegMode.WALK);
        task.egressModes = EnumSet.of(LegMode.WALK);
        task.transitModes = EnumSet.allOf(TransitModes.class);
        task.walkSpeed = (float) r.walkSpeed;
        task.maxWalkTime = r.maxWalkMinutes;
        task.percentiles = r.percentiles.stream().mapToInt(Integer::intValue).toArray();
        task.maxTripDurationMinutes = r.maxTripMinutes;
        task.decayFunction = new StepDecayFunction();
        task.monteCarloDraws = r.samples;
        task.continuousStoppingOffForFeeds = hailAndRideOff.isEmpty() ? null : java.util.Set.copyOf(hailAndRideOff);
        task.zoom = extents.zoom;
        task.west = extents.west;
        task.north = extents.north;
        task.width = extents.width;
        task.height = extents.height;

        List<Map<String, Object>> results = new ArrayList<>();
        if (r.fareCaps.isEmpty()) {
            OneOriginResult result = new TravelTimeComputer(task, network).computeTravelTimes();
            results.add(resultEntry(null, result));
        } else {
            task.inRoutingFareCalculator = calculator(city);
            int[] caps = r.fareCaps.stream().mapToInt(Integer::intValue).toArray();
            task.maxFare = r.fareCaps.stream().mapToInt(Integer::intValue).max().getAsInt();
            OneOriginResult[] perCap = new TravelTimeComputer(task, network).computeTravelTimesForFareCaps(caps);
            for (int c = 0; c < caps.length; c++) results.add(resultEntry(caps[c], perCap[c]));
        }
        return results;
    }

    /** How fares are found, as given in every result's provenance. */
    static final String FARES = "GTFS fare rules of each feed (fare_attributes.txt, fare_rules.txt); rides on routes "
            + "no fare applies to are charged a fare estimated from the feed's priced routes (by agency and route "
            + "length); prices in hundredths of the currency unit";

    /** Fares from the feeds' GTFS fare rules only, in hundredths of the currency unit. */
    static GtfsFareRulesCalculator calculator (CityNetwork city) {
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        calculator.fareUnitsPerCurrencyUnit = 100;
        calculator.defaultFareByRoute = city.estimatedFares().fareByRoute;
        return calculator;
    }

    /** Travel times in whole minutes per percentile, row by row from the north-west corner; -1 where unreached. */
    private static Map<String, Object> resultEntry (Integer fareCap, OneOriginResult result) {
        int[][] values = result.travelTimes.getValues();
        List<int[]> minutes = new ArrayList<>();
        for (int[] perCell : values) {
            int[] m = new int[perCell.length];
            for (int i = 0; i < m.length; i++) m[i] = perCell[i] == UNREACHED ? -1 : perCell[i];
            minutes.add(m);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("fareCap", fareCap);
        entry.put("travelTimes", minutes);
        return entry;
    }

    /** The web Mercator grid of the results, with its corners in longitude and latitude for drawing. */
    private static Map<String, Object> grid (WebMercatorExtents e) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("zoom", e.zoom);
        g.put("west", e.west);
        g.put("north", e.north);
        g.put("width", e.width);
        g.put("height", e.height);
        g.put("westLon", pixelToLon(e.west, e.zoom));
        g.put("eastLon", pixelToLon(e.west + e.width, e.zoom));
        g.put("northLat", pixelToLat(e.north, e.zoom));
        g.put("southLat", pixelToLat(e.north + e.height, e.zoom));
        return g;
    }

    static double pixelToLon (double x, int zoom) {
        return x / (256 * Math.pow(2, zoom)) * 360 - 180;
    }

    static double pixelToLat (double y, int zoom) {
        double n = Math.PI - 2 * Math.PI * y / (256 * Math.pow(2, zoom));
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }
}
