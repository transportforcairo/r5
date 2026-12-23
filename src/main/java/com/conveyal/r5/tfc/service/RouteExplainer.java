package com.conveyal.r5.tfc.service;

import com.conveyal.r5.SoftwareVersion;
import com.conveyal.r5.analyst.fare.InRoutingFareCalculator;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.api.util.TransitModes;
import com.conveyal.r5.profile.DominatingList;
import com.conveyal.r5.profile.FareDominatingList;
import com.conveyal.r5.profile.FastRaptorWorker;
import com.conveyal.r5.profile.McRaptorSuboptimalPathProfileRouter;
import com.conveyal.r5.profile.McRaptorSuboptimalPathProfileRouter.McRaptorState;
import com.conveyal.r5.profile.ProfileRequest;
import com.conveyal.r5.streets.StreetRouter;
import com.conveyal.r5.transit.RouteInfo;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TransportNetwork;
import com.conveyal.r5.transit.TripPattern;
import gnu.trove.map.TIntIntMap;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.time.LocalDate;

import static com.conveyal.r5.streets.VertexStore.fixedDegreesToFloating;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Explains travel between two places: runs the fare-aware router (McRAPTOR) from one origin to one destination over a
 * sample of departure times, keeps every journey that is the fastest for its fare at some departure time, and groups
 * the journeys taking the same rides into route options. Options slower and no cheaper than another are dropped.
 */
public class RouteExplainer {

    /** Fare limit standing for "no limit", in minor units. */
    static final int NO_LIMIT = 100_000_000;

    static void validate (RoutesRequest r, CityNetwork city) {
        IsochroneRequest times = new IsochroneRequest();
        times.lat = r.fromLat;
        times.lon = r.fromLon;
        times.date = r.date;
        times.fromTime = r.fromTime;
        times.toTime = r.toTime;
        times.maxTripMinutes = r.maxTripMinutes;
        times.walkSpeed = r.walkSpeed;
        IsochroneComputer.validate(times, city);
        r.date = times.date;
        if (!city.analysisEnvelope().contains(r.toLon, r.toLat)) {
            throw new IllegalArgumentException("The destination is outside the city's analysis area.");
        }
        if (r.samples < 1 || r.samples > 60) throw new IllegalArgumentException("samples must be between 1 and 60.");
        if (r.maxFare != null && r.maxFare < 0) throw new IllegalArgumentException("maxFare must not be negative.");
        if (r.maxOptions < 1 || r.maxOptions > 20) r.maxOptions = 6;
        r.hailAndRideOff = IsochroneComputer.checkHailAndRideOff(r.hailAndRideOff, city);
    }

    static Map<String, Object> explain (RoutesRequest r, CityNetwork city) {
        TransportNetwork network = city.network();
        TransitLayer transit = network.transitLayer;
        long start = System.nanoTime();

        ProfileRequest p = new ProfileRequest();
        p.fromLat = r.fromLat;
        p.fromLon = r.fromLon;
        p.toLat = r.toLat;
        p.toLon = r.toLon;
        p.date = LocalDate.parse(r.date);
        p.fromTime = IsochroneComputer.seconds(r.fromTime);
        p.toTime = IsochroneComputer.seconds(r.toTime);
        p.walkSpeed = (float) r.walkSpeed;
        p.maxWalkTime = r.maxWalkMinutes;
        p.maxTripDurationMinutes = r.maxTripMinutes;
        p.monteCarloDraws = r.samples;
        p.transitModes = EnumSet.allOf(TransitModes.class);
        p.accessModes = EnumSet.of(LegMode.WALK);
        p.egressModes = EnumSet.of(LegMode.WALK);
        p.directModes = EnumSet.of(LegMode.WALK);
        p.maxFare = r.maxFare == null ? NO_LIMIT : r.maxFare;
        p.continuousStoppingOffForFeeds = r.hailAndRideOff.isEmpty() ? null : java.util.Set.copyOf(r.hailAndRideOff);
        InRoutingFareCalculator calculator = IsochroneComputer.calculator(city);
        calculator.transitLayer = transit;
        p.inRoutingFareCalculator = calculator;

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("city", city.config.id);
        response.put("request", r);

        // Walking all the way, if it is short enough.
        Integer walkSeconds = walkSeconds(network, p, r.fromLat, r.fromLon, r.toLat, r.toLon, r.maxTripMinutes * 60);

        TIntIntMap access = walkToStops(network, p, r.fromLat, r.fromLon, r.maxWalkMinutes * 60);
        TIntIntMap egress = walkToStops(network, p, r.toLat, r.toLon, r.maxWalkMinutes * 60);
        Map<LegMode, TIntIntMap> accessTimes = Map.of(LegMode.WALK, access);
        Map<LegMode, TIntIntMap> egressTimes = Map.of(LegMode.WALK, egress);

        Map<String, Option> options = new LinkedHashMap<>();
        int departures = 0;
        if (!access.isEmpty() && !egress.isEmpty()) {
            IntFunction<DominatingList> lists = departureTime -> new FareDominatingList(calculator, p.maxFare,
                    departureTime + p.maxTripDurationMinutes * FastRaptorWorker.SECONDS_PER_MINUTE);
            McRaptorSuboptimalPathProfileRouter router = new McRaptorSuboptimalPathProfileRouter(
                    network, p, accessTimes, egressTimes, lists, null, true);
            router.route();
            var finals = router.finalStatesByDepartureTime;
            departures = router.getDepartureTimes().length;
            for (int departureTime : router.getDepartureTimes()) {
                Collection<McRaptorState> states = finals.get(departureTime);
                if (states == null) continue;
                Set<String> seen = new HashSet<>();
                for (McRaptorState state : states) {
                    // The router keeps states whose fare less any transfer allowance is within the limit, so the
                    // fare actually paid can be higher; such journeys are over budget.
                    if (r.maxFare != null && state.fare != null && state.fare.cumulativeFarePaid > r.maxFare) continue;
                    Itinerary itinerary = new Itinerary(state, departureTime, network, r, city.estimatedFares().fareByRoute);
                    if (!seen.add(itinerary.signature)) continue;
                    options.computeIfAbsent(itinerary.signature, k -> new Option()).add(itinerary);
                }
            }
        }

        List<Map<String, Object>> chosen = chooseOptions(new ArrayList<>(options.values()), walkSeconds, departures,
                r.maxOptions);
        response.put("departuresSampled", departures);
        response.put("walkOnlySeconds", walkSeconds);
        response.put("optionsFound", options.size());
        response.put("options", chosen);
        response.put("computeMillis", (System.nanoTime() - start) / 1_000_000);
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("r5Commit", SoftwareVersion.instance.commit);
        provenance.put("networkKey", city.key());
        provenance.put("hailAndRide", IsochroneComputer.hailAndRideNote(r.hailAndRideOff));
        provenance.put("fares", IsochroneComputer.FARES);
        response.put("provenance", provenance);
        return response;
    }

    private static TIntIntMap walkToStops (TransportNetwork network, ProfileRequest p, double lat, double lon,
                                           int limitSeconds) {
        StreetRouter sr = new StreetRouter(network.streetLayer);
        sr.profileRequest = p;
        sr.timeLimitSeconds = limitSeconds;
        sr.quantityToMinimize = StreetRouter.State.RoutingVariable.DURATION_SECONDS;
        if (!sr.setOrigin(lat, lon)) return new gnu.trove.map.hash.TIntIntHashMap();
        sr.route();
        return sr.getReachedStops();
    }

    private static Integer walkSeconds (TransportNetwork network, ProfileRequest p, double fromLat, double fromLon,
                                        double toLat, double toLon, int limitSeconds) {
        StreetRouter sr = new StreetRouter(network.streetLayer);
        sr.profileRequest = p;
        sr.timeLimitSeconds = limitSeconds;
        sr.quantityToMinimize = StreetRouter.State.RoutingVariable.DURATION_SECONDS;
        if (!sr.setOrigin(fromLat, fromLon)) return null;
        sr.route();
        StreetRouter.State state = sr.getState(toLat, toLon);
        return state == null ? null : state.getDurationSeconds();
    }

    /**
     * Keep the options that are fastest for their fare: sorted by median travel time, an option is kept only if it is
     * cheaper than every faster option kept. Walking all the way counts as a free option.
     */
    static List<Map<String, Object>> chooseOptions (List<Option> options, Integer walkSeconds, int departures,
                                                    int maxOptions) {
        options.sort((a, b) -> a.medianSeconds() != b.medianSeconds()
                ? Integer.compare(a.medianSeconds(), b.medianSeconds())
                : Integer.compare(a.lowestFare(), b.lowestFare()));
        List<Map<String, Object>> kept = new ArrayList<>();
        int cheapestSoFar = Integer.MAX_VALUE;
        boolean walkAdded = false;
        for (Option o : options) {
            if (walkSeconds != null && !walkAdded && walkSeconds <= o.medianSeconds()) {
                kept.add(walkOption(walkSeconds));
                walkAdded = true;
                cheapestSoFar = 0;
            }
            if (o.lowestFare() >= cheapestSoFar) continue;
            cheapestSoFar = o.lowestFare();
            kept.add(o.describe(departures));
            if (kept.size() >= maxOptions) break;
        }
        if (walkSeconds != null && !walkAdded && kept.size() < maxOptions) kept.add(walkOption(walkSeconds));
        return kept;
    }

    private static Map<String, Object> walkOption (int seconds) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("summary", "Walk all the way");
        o.put("medianSeconds", seconds);
        o.put("minSeconds", seconds);
        o.put("maxSeconds", seconds);
        o.put("lowestFare", 0);
        o.put("highestFare", 0);
        o.put("departuresFound", null);
        o.put("legs", List.of(Map.of("type", "walk", "seconds", seconds)));
        return o;
    }

    /** Journeys taking the same rides, found at one or more departure times. */
    static class Option {
        final List<Itinerary> itineraries = new ArrayList<>();

        void add (Itinerary i) { itineraries.add(i); }

        int medianSeconds () {
            int[] d = itineraries.stream().mapToInt(i -> i.seconds).sorted().toArray();
            return d[d.length / 2];
        }

        int lowestFare () { return itineraries.stream().mapToInt(i -> i.fare).min().getAsInt(); }

        Map<String, Object> describe (int departures) {
            int median = medianSeconds();
            Itinerary typical = itineraries.stream()
                    .min((a, b) -> Integer.compare(Math.abs(a.seconds - median), Math.abs(b.seconds - median))).get();
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("summary", typical.summary);
            o.put("medianSeconds", median);
            o.put("minSeconds", itineraries.stream().mapToInt(i -> i.seconds).min().getAsInt());
            o.put("maxSeconds", itineraries.stream().mapToInt(i -> i.seconds).max().getAsInt());
            o.put("lowestFare", lowestFare());
            o.put("highestFare", itineraries.stream().mapToInt(i -> i.fare).max().getAsInt());
            o.put("departuresFound", itineraries.size());
            o.put("departuresSampled", departures);
            o.put("typicalDeparture", IsochroneComputer.clock(typical.departureTime));
            o.put("legs", typical.legs);
            return o;
        }
    }

    /** One journey found at one departure time, as legs. */
    static class Itinerary {
        final int departureTime;
        final int seconds;
        final int fare;
        final List<Map<String, Object>> legs = new ArrayList<>();
        final String signature;
        final String summary;

        Itinerary (McRaptorState last, int departureTime, TransportNetwork network, RoutesRequest r,
                   Map<String, Double> estimatedFares) {
            this.departureTime = departureTime;
            this.seconds = last.time - departureTime;
            this.fare = last.fare == null ? 0 : last.fare.cumulativeFarePaid;
            TransitLayer transit = network.transitLayer;
            List<McRaptorState> chain = new ArrayList<>();
            for (McRaptorState s = last; s != null; s = s.back) chain.add(0, s);

            StringBuilder sig = new StringBuilder();
            List<String> names = new ArrayList<>();
            int farePaid = 0;
            for (int k = 0; k < chain.size(); k++) {
                McRaptorState s = chain.get(k);
                if (s.back == null) {
                    // Walk from the origin to the first stop or hop point.
                    legs.add(walk(departureTime, s.time, place(transit, s.stop, null, -1, Double.NaN),
                            r.fromLat, r.fromLon, stopCoordinate(transit, s.stop)));
                } else if (s.stop == -1) {
                    legs.add(walk(s.back.time, s.time, null, stopCoordinate(transit, s.back.stop)[1],
                            stopCoordinate(transit, s.back.stop)[0], new double[] {r.toLon, r.toLat}));
                } else if (s.pattern == -1) {
                    legs.add(walk(s.back.time, s.time, place(transit, s.stop, null, -1, Double.NaN),
                            stopCoordinate(transit, s.back.stop)[1], stopCoordinate(transit, s.back.stop)[0],
                            stopCoordinate(transit, s.stop)));
                } else {
                    TripPattern pattern = transit.tripPatterns.get(s.pattern);
                    RouteInfo route = transit.routes.get(pattern.routeIndex);
                    int cumulative = s.fare == null ? farePaid : s.fare.cumulativeFarePaid;
                    Map<String, Object> ride = new LinkedHashMap<>();
                    ride.put("type", "ride");
                    ride.put("route", routeName(route));
                    ride.put("routeLongName", route.route_long_name);
                    ride.put("agency", route.agency_name);
                    ride.put("mode", mode(route.route_type));
                    ride.put("colour", route.color);
                    if (s.back.time < s.boardTime) ride.put("waitSeconds", s.boardTime - s.back.time);
                    ride.put("board", place(transit, s.back.stop, pattern, s.boardStopPosition, s.boardHopFraction));
                    ride.put("alight", place(transit, s.stop, pattern, s.alightStopPosition, s.alightHopFraction));
                    ride.put("boardTime", IsochroneComputer.clock(s.boardTime));
                    ride.put("alightTime", IsochroneComputer.clock(s.time));
                    ride.put("seconds", s.time - s.boardTime);
                    ride.put("fareChange", cumulative - farePaid);
                    if (estimatedFares.containsKey(pattern.routeId)) ride.put("fareEstimated", true);
                    ride.put("fareSoFar", cumulative);
                    ride.put("geometry", rideGeometry(transit, pattern, s));
                    legs.add(ride);
                    farePaid = cumulative;
                    sig.append(route.route_id).append('@').append(placeKey(transit, s.back.stop, pattern,
                            s.boardStopPosition, s.boardHopFraction)).append('>').append(placeKey(transit, s.stop,
                            pattern, s.alightStopPosition, s.alightHopFraction)).append(';');
                    names.add(routeName(route));
                }
            }
            // A walk to a ride ends where that ride is boarded: name it as the ride does (a walk only knows the stop or
            // hail-and-ride point, not the hop it lies on).
            for (int k = 0; k + 1 < legs.size(); k++) {
                if ("walk".equals(legs.get(k).get("type")) && "ride".equals(legs.get(k + 1).get("type"))) {
                    legs.get(k).put("to", legs.get(k + 1).get("board"));
                }
            }
            signature = sig.toString();
            summary = names.isEmpty() ? "Walk" : String.join(" → ", names);
        }

        private static Map<String, Object> walk (int fromTime, int toTime, Map<String, Object> to, double fromLat,
                                                 double fromLon, double[] toLonLat) {
            Map<String, Object> leg = new LinkedHashMap<>();
            leg.put("type", "walk");
            leg.put("seconds", toTime - fromTime);
            if (to != null) leg.put("to", to);
            if (Double.isFinite(fromLon + fromLat + toLonLat[0] + toLonLat[1])) {
                leg.put("geometry", List.of(List.of(fromLon, fromLat), List.of(toLonLat[0], toLonLat[1])));
            }
            return leg;
        }
    }

    /** A boarding or alighting place: a stop, or a point on the street along a continuous-stopping hop. */
    static Map<String, Object> place (TransitLayer transit, int stop, TripPattern pattern, int position,
                                      double hopFraction) {
        Map<String, Object> p = new LinkedHashMap<>();
        double[] c = stopCoordinate(transit, stop);
        if (pattern != null && !Double.isNaN(hopFraction)) {
            p.put("name", "the street between " + stopName(transit, pattern.stops[position]) + " and "
                    + stopName(transit, pattern.stops[position + 1]));
            p.put("onStreet", true);
        } else {
            p.put("name", stopName(transit, stop));
            p.put("onStreet", false);
        }
        if (Double.isFinite(c[0] + c[1])) {
            p.put("lon", c[0]);
            p.put("lat", c[1]);
        }
        return p;
    }

    private static String placeKey (TransitLayer transit, int stop, TripPattern pattern, int position, double f) {
        return Double.isNaN(f) ? transit.stopIdForIndex.get(stop) : "street" + pattern.stops[position];
    }

    private static String stopName (TransitLayer transit, int stop) {
        String name = transit.stopNames.get(stop);
        return name == null || name.isBlank() ? transit.stopIdForIndex.get(stop) : name;
    }

    /** A stop's location as [lon, lat]: where it is linked to the streets (stop records are not kept in saved networks). */
    private static double[] stopCoordinate (TransitLayer transit, int stop) {
        Coordinate c = transit.getCoordinateForStopFixed(stop);
        if (c == null) return new double[] {Double.NaN, Double.NaN};
        return new double[] {round(fixedDegreesToFloating(c.x)), round(fixedDegreesToFloating(c.y))};
    }

    private static String routeName (RouteInfo route) {
        if (route.route_short_name != null && !route.route_short_name.isBlank()) return route.route_short_name;
        if (route.route_long_name != null && !route.route_long_name.isBlank()) return route.route_long_name;
        return route.route_id;
    }

    private static String mode (int routeType) {
        return switch (routeType) {
            case 0, 900 -> "tram";
            case 1, 401 -> "metro";
            case 2, 100 -> "rail";
            case 3, 700 -> "bus";
            case 4, 1200 -> "ferry";
            default -> "other";
        };
    }

    /** The line ridden: the pattern's hops from the boarding place to the alighting place, cut where mid-hop. */
    static List<List<Double>> rideGeometry (TransitLayer transit, TripPattern pattern, McRaptorState s) {
        List<LineString> hops = pattern.getHopGeometries(transit);
        boolean boardMid = !Double.isNaN(s.boardHopFraction);
        boolean alightMid = !Double.isNaN(s.alightHopFraction);
        int first = s.boardStopPosition;
        int last = alightMid ? s.alightStopPosition : s.alightStopPosition - 1;
        List<List<Double>> coords = new ArrayList<>();
        for (int h = first; h <= last && h < hops.size(); h++) {
            LineString hop = hops.get(h);
            double from = (h == first && boardMid) ? s.boardHopFraction : 0;
            double to = (h == last && alightMid) ? s.alightHopFraction : 1;
            LengthIndexedLine line = new LengthIndexedLine(hop);
            double length = hop.getLength();
            for (Coordinate c : line.extractLine(from * length, to * length).getCoordinates()) {
                List<Double> point = List.of(round(c.x), round(c.y));
                if (coords.isEmpty() || !coords.get(coords.size() - 1).equals(point)) coords.add(point);
            }
        }
        return coords;
    }

    private static double round (double degrees) {
        return Math.round(degrees * 1e6) / 1e6;
    }
}
