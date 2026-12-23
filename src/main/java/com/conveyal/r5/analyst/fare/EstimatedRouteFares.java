package com.conveyal.r5.analyst.fare;

import com.conveyal.r5.streets.VertexStore;
import com.conveyal.r5.transit.RouteInfo;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TripPattern;
import org.locationtech.jts.geom.Coordinate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Estimated fares for routes that no GTFS fare covers, so that a feed which prices only some of its routes does not
 * make the others look free. Each estimate is a flat fare for a ride on the route, learnt from the routes of the same
 * feed that do have a fare of their own (a fare whose rules name the route and no zones):
 * <ol>
 *     <li>if the route's agency has at least {@link #MIN_ROUTES_FOR_LENGTH_FIT} such routes and their fares rise with
 *     route length, a straight line fitted to fare against route length, kept within the agency's lowest and highest
 *     fares;</li>
 *     <li>otherwise, if the agency has any such routes, the median of their fares;</li>
 *     <li>otherwise the median fare of all such routes in the feed.</li>
 * </ol>
 * A feed with no such routes gets no estimates, and its unpriced rides stay free. Route length is the longest of the
 * route's patterns, measured as straight lines between consecutive stops. Estimates are rounded to half a currency
 * unit when every fare they come from is a multiple of half a unit, otherwise to a hundredth.
 */
public final class EstimatedRouteFares {

    /** Fewest priced routes of an agency for fitting fare against route length; fewer use the median. */
    public static final int MIN_ROUTES_FOR_LENGTH_FIT = 10;

    /** No estimates, for networks without transit. */
    public static final EstimatedRouteFares NONE = new EstimatedRouteFares();

    /** Estimated fare in currency units by scoped route id ("feed:route"), as {@link GtfsFareRulesCalculator} takes. */
    public final Map<String, Double> fareByRoute = new HashMap<>();

    /** Per feed, the number of routes given an estimated fare. */
    public final Map<String, Integer> routesByFeed = new TreeMap<>();

    /** Per feed and agency, how the estimates were made, in words. */
    public final Map<String, String> methodByFeedAndAgency = new TreeMap<>();

    /** What the estimates need to know about a route. */
    static final class Route {
        String feedId;
        String scopedId;
        String agencyId;
        double km;
        /** Its own flat fare in currency units, or null; covered says whether any fare applies at all. */
        Double ownFare;
        boolean covered;

        Route () { }

        Route (String feedId, String routeId, String agencyId, double km, Double ownFare, boolean covered) {
            this.feedId = feedId;
            this.scopedId = feedId + ":" + routeId;
            this.agencyId = agencyId;
            this.km = km;
            this.ownFare = ownFare;
            this.covered = covered;
        }
    }

    public static EstimatedRouteFares of (TransitLayer transitLayer) {
        if (transitLayer.tripPatterns == null) return new EstimatedRouteFares();
        GtfsFareRulesCalculator.FareIndex index = new GtfsFareRulesCalculator.FareIndex(transitLayer.fares, 100);

        Map<String, Route> routes = new LinkedHashMap<>();
        for (TripPattern pattern : transitLayer.tripPatterns) {
            if (pattern.routeId == null) continue;
            Route route = routes.get(pattern.routeId);
            if (route == null) {
                route = new Route();
                route.scopedId = pattern.routeId;
                int colon = pattern.routeId.indexOf(':');
                route.feedId = colon < 0 ? "" : pattern.routeId.substring(0, colon);
                RouteInfo info = transitLayer.routes.get(pattern.routeIndex);
                route.agencyId = info.agency_id;
                Integer feedCode = index.feedCodes.get(route.feedId);
                Double own = null;
                for (GtfsFareRulesCalculator.FareInfo fare : index.faresForRoute(info.route_id)) {
                    // As in FareInfo.coversRide: a fare applies to rides of its own feed only.
                    if (fare.feedCode >= 0 && (feedCode == null || fare.feedCode != feedCode)) continue;
                    route.covered = true;
                    if (!fare.routes.isEmpty() && fare.destinationsByOrigin.isEmpty() && fare.contains.isEmpty()) {
                        double price = fare.price / 100.0;
                        own = own == null ? price : Math.min(own, price);
                    }
                }
                route.ownFare = own;
                routes.put(pattern.routeId, route);
            }
            route.km = Math.max(route.km, lengthKm(transitLayer, pattern));
        }
        return fromRoutes(routes.values());
    }

    /** The estimates for the given routes. */
    static EstimatedRouteFares fromRoutes (java.util.Collection<Route> routes) {
        EstimatedRouteFares result = new EstimatedRouteFares();

        // Priced routes by feed, and by feed and agency.
        Map<String, List<Route>> pricedByFeed = new HashMap<>();
        Map<String, List<Route>> pricedByAgency = new HashMap<>();
        for (Route route : routes) {
            if (route.ownFare == null) continue;
            pricedByFeed.computeIfAbsent(route.feedId, f -> new ArrayList<>()).add(route);
            pricedByAgency.computeIfAbsent(agencyKey(route), a -> new ArrayList<>()).add(route);
        }

        Map<String, double[]> lineByAgency = new HashMap<>();
        for (Route route : routes) {
            if (route.covered) continue;
            List<Route> feedPriced = pricedByFeed.get(route.feedId);
            if (feedPriced == null) continue;
            String agency = agencyKey(route);
            List<Route> agencyPriced = pricedByAgency.getOrDefault(agency, List.of());
            double estimate;
            String method;
            double[] line = agencyPriced.size() >= MIN_ROUTES_FOR_LENGTH_FIT
                    ? lineByAgency.computeIfAbsent(agency, a -> fit(agencyPriced)) : null;
            if (line != null && line[1] > 0) {
                double lowest = agencyPriced.stream().mapToDouble(r -> r.ownFare).min().getAsDouble();
                double highest = agencyPriced.stream().mapToDouble(r -> r.ownFare).max().getAsDouble();
                estimate = Math.max(lowest, Math.min(highest, line[0] + line[1] * route.km));
                method = String.format("by route length from %d priced routes of the same agency: %.2f + %.2f per km",
                        agencyPriced.size(), line[0], line[1]);
            } else if (!agencyPriced.isEmpty()) {
                estimate = median(agencyPriced);
                method = String.format("median fare of %d priced routes of the same agency", agencyPriced.size());
            } else {
                estimate = median(feedPriced);
                method = String.format("median fare of the feed's %d priced routes (no priced route of this agency)",
                        feedPriced.size());
            }
            double step = feedPriced.stream().allMatch(r -> Math.abs(r.ownFare * 2 - Math.rint(r.ownFare * 2)) < 1e-6)
                    ? 0.5 : 0.01;
            estimate = Math.max(step, Math.round(estimate / step) * step);
            result.fareByRoute.put(route.scopedId, estimate);
            result.routesByFeed.merge(route.feedId, 1, Integer::sum);
            String agencyName = route.agencyId == null ? "(no agency)" : route.agencyId;
            result.methodByFeedAndAgency.put(route.feedId + " / " + agencyName, method);
        }
        return result;
    }

    private static String agencyKey (Route route) {
        return route.feedId + "\u0000" + (route.agencyId == null ? "" : route.agencyId);
    }

    /** Least-squares line through (km, fare): {intercept, slope}. */
    private static double[] fit (List<Route> priced) {
        double n = priced.size();
        double meanX = priced.stream().mapToDouble(r -> r.km).sum() / n;
        double meanY = priced.stream().mapToDouble(r -> r.ownFare).sum() / n;
        double sxx = 0, sxy = 0;
        for (Route r : priced) {
            sxx += (r.km - meanX) * (r.km - meanX);
            sxy += (r.km - meanX) * (r.ownFare - meanY);
        }
        if (sxx == 0) return new double[] {meanY, 0};
        double slope = sxy / sxx;
        return new double[] {meanY - slope * meanX, slope};
    }

    private static double median (List<Route> priced) {
        List<Double> fares = new ArrayList<>();
        for (Route r : priced) fares.add(r.ownFare);
        Collections.sort(fares);
        int n = fares.size();
        return n % 2 == 1 ? fares.get(n / 2) : (fares.get(n / 2 - 1) + fares.get(n / 2)) / 2;
    }

    /** Length of a pattern in kilometres, as straight lines between its consecutive stops that are on the street map. */
    private static double lengthKm (TransitLayer transitLayer, TripPattern pattern) {
        double km = 0;
        Coordinate previous = null;
        for (int stop : pattern.stops) {
            Coordinate c = transitLayer.getCoordinateForStopFixed(stop);
            if (c == null) continue;
            if (previous != null) {
                double lat0 = VertexStore.fixedDegreesToFloating(previous.y);
                double lat1 = VertexStore.fixedDegreesToFloating(c.y);
                double dLon = VertexStore.fixedDegreesToFloating(c.x - previous.x);
                double dy = (lat1 - lat0) * 111.195;
                double dx = dLon * 111.195 * Math.cos(Math.toRadians((lat0 + lat1) / 2));
                km += Math.hypot(dx, dy);
            }
            previous = c;
        }
        return km;
    }
}
