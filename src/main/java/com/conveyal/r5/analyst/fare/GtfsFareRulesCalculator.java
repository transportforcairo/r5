package com.conveyal.r5.analyst.fare;

import com.conveyal.gtfs.model.Entity;
import com.conveyal.gtfs.model.Fare;
import com.conveyal.gtfs.model.FareAttribute;
import com.conveyal.gtfs.model.FareRule;
import com.conveyal.r5.profile.McRaptorSuboptimalPathProfileRouter.McRaptorState;
import com.conveyal.r5.transit.RouteInfo;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TripPattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * An in-routing fare calculator for any feed whose fares are described with the standard GTFS fare files,
 * fare_attributes.txt and fare_rules.txt (sometimes called GTFS Fares v1), rather than rules written for one city.
 *
 * <h2>How a journey is priced</h2>
 * The transit rides of a journey are split into consecutive groups, each paid with one fare, and the cheapest such
 * split is used. A group of rides can be paid with a fare when:
 * <ul>
 *     <li>every ride in the group is on a route of the feed the fare comes from;</li>
 *     <li>the fare has no rules naming routes, or every ride in the group is on a route named in its rules;</li>
 *     <li>the fare has no rules naming zones, or one of its rules matches the zone of the stop where the group's first
 *     ride begins (origin_id) and the zone of the stop where its last ride ends (destination_id), a blank origin or
 *     destination matching any zone;</li>
 *     <li>if the fare has rules with contains_id, the zones visited by the group are exactly those zones;</li>
 *     <li>the group has no more transfers than the fare allows (fare_attributes transfers, blank meaning unlimited);
 *     </li>
 *     <li>if the fare has a transfer_duration, the last ride of the group begins no later than that many seconds after
 *     the first. A transfer_duration of zero is treated as no limit, as some feeds use it that way.</li>
 * </ul>
 * A ride that no fare covers on its own is charged the default fare for its agency, or the overall default fare, or
 * nothing. Feeds that only price some services (for example a metro feed combined with a bus feed without fares) can
 * use these defaults.
 *
 * For example, a metro whose fare_rules give a fare for every pair of stations (each station being its own zone) and
 * allow unlimited transfers charges one fare for a journey with line changes, set by its first and last stations.
 *
 * <h2>Units</h2>
 * Prices in fare_attributes are in currency units such as EGP or USD. Fares inside R5 are integers, so prices are
 * multiplied by {@link #fareUnitsPerCurrencyUnit} (by default 100, giving piastres or cents). The request's maxFare
 * must be in the same units.
 *
 * <h2>Transfer allowance</h2>
 * The fare of a journey can fall as well as rise when it continues: a metro journey priced from A to B may become
 * cheaper when it continues to C. So a state whose last group of rides could still be extended is given a transfer
 * allowance worth at least the most it could save by continuing, which keeps it from being dominated by states that
 * merely look cheaper now. Allowances from different sets of fares are not comparable.
 *
 * Fare zones of hop points (continuous stopping) are those of the nearer of their two stops.
 */
public class GtfsFareRulesCalculator extends InRoutingFareCalculator {

    private static final Logger LOG = LoggerFactory.getLogger(GtfsFareRulesCalculator.class);

    /** Integer fare units per currency unit; prices are rounded to whole fare units. */
    public int fareUnitsPerCurrencyUnit = 100;

    /** Default fare in currency units for a ride no fare covers, by agency_id. Takes precedence over defaultFare. */
    public Map<String, Double> defaultFareByAgency = new HashMap<>();

    /** Default fare in currency units for a ride no fare covers and whose agency has no default. Null means free. */
    public Double defaultFare;

    /** Indexes of the transit layer's fares, built on first use. */
    private transient volatile FareIndex index;

    @Override
    public String getType () {
        return "gtfs";
    }

    /** Pricing only reads the transit layer and an index built once under a lock, so threads can share it. */
    @Override
    public boolean isThreadSafe () {
        return true;
    }

    @Override
    public FareBounds calculateFare (McRaptorState state, int maxClockTime) {
        return priceRides(ridesOf(state), index(), maxClockTime);
    }

    /** The fare paid for the given rides and the transfer allowance left after them. */
    FareBounds priceRides (List<Ride> rides, FareIndex fares, int maxClockTime) {
        if (rides.isEmpty()) return new FareBounds(0, new TransferAllowance());
        int n = rides.size();

        // cost[i] is the cheapest price of the first i rides, split into groups that are each covered by one fare.
        int[] cost = new int[n + 1];
        for (int i = 1; i <= n; i++) {
            int best = cost[i - 1] + fares.singleRidePrice(rides.get(i - 1), this);
            for (int j = 0; j < i - 1; j++) {
                int groupPrice = fares.cheapestFare(rides, j, i - 1);
                if (groupPrice != Integer.MAX_VALUE && cost[j] + groupPrice < best) best = cost[j] + groupPrice;
            }
            cost[i] = best;
        }

        // Which groups ending with the last ride could still take in more rides? The fare could then change by up to
        // cost[n] - cost[j] for the earliest such group start j, and a further ride could be covered instead of paid
        // for (at most the dearest fare).
        Ride last = rides.get(n - 1);
        int earliestExtendable = -1;
        int remainingTransfers = 0;
        int expiration = 0;
        Set<String> extendableFares = new TreeSet<>();
        for (int j = n - 1; j >= 0; j--) {
            for (FareInfo fare : fares.faresForRoute(rides.get(j).routeId)) {
                int transfersUsed = n - 1 - j;
                if (transfersUsed >= fare.transfers) continue;
                int fareExpiration = fare.transferDuration > 0
                        ? rides.get(j).boardTime + fare.transferDuration
                        : Integer.MAX_VALUE;
                if (fareExpiration < last.alightTime) continue;
                if (!fare.couldExtend(rides, j)) continue;
                earliestExtendable = j;
                remainingTransfers = Math.max(remainingTransfers, Math.min(fare.transfers - transfersUsed, 100));
                expiration = Math.max(expiration, fareExpiration);
                extendableFares.add(fare.id);
            }
        }
        if (earliestExtendable < 0) return new FareBounds(cost[n], new TransferAllowance());
        int value = cost[n] - cost[earliestExtendable] + fares.highestPrice;
        TransferAllowance allowance = new GtfsTransferAllowance(
                value, remainingTransfers, expiration, String.join(",", extendableFares)
        ).tightenExpiration(maxClockTime);
        return new FareBounds(cost[n], allowance);
    }

    /** One transit ride of a journey, with what fare rules need to know about it. */
    static class Ride {
        /** The feed the ride's route comes from, or null if not known. */
        String feedId;
        String routeId;
        String agencyId;
        String boardZone;
        String alightZone;
        Set<String> zonesVisited;
        int boardTime;
        int alightTime;
    }

    /** The transit rides of the journey ending at the given state, in order. */
    private List<Ride> ridesOf (McRaptorState state) {
        List<Ride> rides = new ArrayList<>();
        for (McRaptorState s = state; s != null; s = s.back) {
            if (s.pattern == -1 || s.back == null) continue;
            TripPattern pattern = transitLayer.tripPatterns.get(s.pattern);
            RouteInfo route = transitLayer.routes.get(pattern.routeIndex);
            Ride ride = new Ride();
            int colon = pattern.routeId == null ? -1 : pattern.routeId.indexOf(':');
            ride.feedId = colon < 0 ? null : pattern.routeId.substring(0, colon);
            ride.routeId = route.route_id;
            ride.agencyId = route.agency_id;
            ride.boardZone = transitLayer.fareZoneForStop.get(s.back.stop);
            ride.alightZone = transitLayer.fareZoneForStop.get(s.stop);
            ride.zonesVisited = new HashSet<>();
            if (ride.boardZone != null) ride.zonesVisited.add(ride.boardZone);
            if (ride.alightZone != null) ride.zonesVisited.add(ride.alightZone);
            for (int p = s.boardStopPosition + 1; p <= s.alightStopPosition && p < pattern.stops.length; p++) {
                String zone = transitLayer.fareZoneForStop.get(pattern.stops[p]);
                if (zone != null) ride.zonesVisited.add(zone);
            }
            ride.boardTime = s.boardTime;
            ride.alightTime = s.time;
            rides.add(ride);
        }
        Collections.reverse(rides);
        return rides;
    }

    /** The index of the current transit layer's fares, rebuilt if the calculator is used with another layer. */
    private FareIndex index () {
        FareIndex current = index;
        if (current == null || current.fares != transitLayer.fares) {
            synchronized (this) {
                current = index;
                if (current == null || current.fares != transitLayer.fares) {
                    current = new FareIndex(transitLayer.fares, fareUnitsPerCurrencyUnit);
                    index = current;
                }
            }
        }
        return current;
    }

    /** A GTFS fare reduced to what this calculator needs, with its rules indexed. */
    static class FareInfo {
        final String id;
        /** The feed the fare comes from; fares only cover routes of their own feed. Null if not known. */
        final String feedId;
        final int price;
        final int transfers;
        final int transferDuration;
        /** Routes named in the fare's rules; empty if no rule names a route. */
        final Set<String> routes = new HashSet<>();
        /** Origin zones (null for a blank origin) to the destination zones (null for blank) of the fare's rules. */
        final Map<String, Set<String>> destinationsByOrigin = new HashMap<>();
        /** Zones in contains_id rules; empty if none. */
        final Set<String> contains = new HashSet<>();

        FareInfo (Fare fare, int unitsPerCurrencyUnit) {
            FareAttribute attribute = fare.fare_attribute;
            id = fare.fare_id;
            feedId = attribute.feed_id;
            price = (int) Math.round(attribute.price * unitsPerCurrencyUnit);
            transfers = attribute.transfers;
            transferDuration = attribute.transfer_duration == Entity.INT_MISSING ? 0 : attribute.transfer_duration;
            for (FareRule rule : fare.fare_rules) {
                if (rule.route_id != null) routes.add(rule.route_id);
                if (rule.origin_id != null || rule.destination_id != null) {
                    destinationsByOrigin.computeIfAbsent(rule.origin_id, o -> new HashSet<>()).add(rule.destination_id);
                }
                if (rule.contains_id != null) contains.add(rule.contains_id);
            }
        }

        boolean coversRide (Ride ride) {
            if (feedId != null && ride.feedId != null && !feedId.equals(ride.feedId)) return false;
            return routes.isEmpty() || routes.contains(ride.routeId);
        }

        boolean matchesZones (String origin, String destination) {
            if (destinationsByOrigin.isEmpty()) return true;
            return matchesDestination(destinationsByOrigin.get(origin), destination)
                    || matchesDestination(destinationsByOrigin.get(null), destination);
        }

        private static boolean matchesDestination (Set<String> destinations, String destination) {
            return destinations != null && (destinations.contains(destination) || destinations.contains(null));
        }

        /** Whether this fare covers rides first to last (inclusive) as one group. */
        boolean covers (List<Ride> rides, int first, int last) {
            if (last - first > transfers) return false;
            if (transferDuration > 0 && rides.get(last).boardTime - rides.get(first).boardTime > transferDuration) {
                return false;
            }
            Set<String> zones = contains.isEmpty() ? null : new HashSet<>();
            for (int r = first; r <= last; r++) {
                if (!coversRide(rides.get(r))) return false;
                if (zones != null) zones.addAll(rides.get(r).zonesVisited);
            }
            if (!matchesZones(rides.get(first).boardZone, rides.get(last).alightZone)) return false;
            return zones == null || zones.equals(contains);
        }

        /**
         * Whether a group of rides beginning with ride first and running to the last ride so far might still be
         * covered by this fare once it takes in more rides: the routes so far are covered, the group's origin zone
         * appears in the fare's rules and the zones visited so far are allowed. The destination is not checked, as
         * it may still change.
         */
        boolean couldExtend (List<Ride> rides, int first) {
            for (int r = first; r < rides.size(); r++) {
                if (!coversRide(rides.get(r))) return false;
                if (!contains.isEmpty() && !contains.containsAll(rides.get(r).zonesVisited)) return false;
            }
            if (destinationsByOrigin.isEmpty()) return true;
            return destinationsByOrigin.containsKey(rides.get(first).boardZone) || destinationsByOrigin.containsKey(null);
        }
    }

    /** The transit layer's fares, indexed by the routes they cover. */
    static class FareIndex {
        /** The fares indexed, to tell whether the index is still current. */
        final Map<String, Fare> fares;
        final List<FareInfo> faresWithoutRoutes = new ArrayList<>();
        final Map<String, List<FareInfo>> faresByRoute = new HashMap<>();
        final int highestPrice;
        final int unitsPerCurrencyUnit;

        FareIndex (Map<String, Fare> fares, int unitsPerCurrencyUnit) {
            this.fares = fares;
            this.unitsPerCurrencyUnit = unitsPerCurrencyUnit;
            int highest = 0;
            int nZeroDurations = 0;
            if (fares != null) {
                for (Fare fare : fares.values()) {
                    if (fare.fare_attribute == null) {
                        LOG.warn("Fare {} has rules but no attributes; it is ignored.", fare.fare_id);
                        continue;
                    }
                    FareInfo info = new FareInfo(fare, unitsPerCurrencyUnit);
                    if (fare.fare_attribute.transfer_duration == 0) nZeroDurations++;
                    highest = Math.max(highest, info.price);
                    if (info.routes.isEmpty()) {
                        faresWithoutRoutes.add(info);
                    } else {
                        for (String route : info.routes) {
                            faresByRoute.computeIfAbsent(route, r -> new ArrayList<>()).add(info);
                        }
                    }
                }
            }
            if (nZeroDurations > 0) {
                LOG.info("{} fares have a blank or zero transfer_duration, treated as no time limit.", nZeroDurations);
            }
            highestPrice = highest;
            LOG.info("Indexed {} GTFS fares without route rules and fares for {} routes; highest price {}.",
                    faresWithoutRoutes.size(), faresByRoute.size(), highestPrice);
        }

        /** Fares that might cover a ride on the given route. */
        List<FareInfo> faresForRoute (String routeId) {
            List<FareInfo> byRoute = faresByRoute.get(routeId);
            if (byRoute == null) return faresWithoutRoutes;
            if (faresWithoutRoutes.isEmpty()) return byRoute;
            List<FareInfo> all = new ArrayList<>(byRoute);
            all.addAll(faresWithoutRoutes);
            return all;
        }

        /** The price of the cheapest fare covering rides first to last as one group, or MAX_VALUE if none does. */
        int cheapestFare (List<Ride> rides, int first, int last) {
            int best = Integer.MAX_VALUE;
            for (FareInfo fare : faresForRoute(rides.get(first).routeId)) {
                if (fare.price < best && fare.covers(rides, first, last)) best = fare.price;
            }
            return best;
        }

        /** The price of one ride on its own: the cheapest fare covering it, or else the applicable default fare. */
        int singleRidePrice (Ride ride, GtfsFareRulesCalculator calculator) {
            int best = cheapestFare(Collections.singletonList(ride), 0, 0);
            if (best != Integer.MAX_VALUE) return best;
            Double fallback = calculator.defaultFareByAgency.get(ride.agencyId);
            if (fallback == null) fallback = calculator.defaultFare;
            return fallback == null ? 0 : (int) Math.round(fallback * unitsPerCurrencyUnit);
        }
    }

    /**
     * A transfer allowance that can only be compared with allowances from the same set of extendable fares, or with
     * no allowance at all.
     */
    static class GtfsTransferAllowance extends TransferAllowance {
        final String fareKey;

        GtfsTransferAllowance (int value, int number, int expirationTime, String fareKey) {
            super(value, number, expirationTime);
            this.fareKey = fareKey;
        }

        @Override
        public TransferAllowance tightenExpiration (int maxClockTime) {
            return new GtfsTransferAllowance(value, number, Math.min(expirationTime, maxClockTime), fareKey);
        }

        @Override
        public boolean atLeastAsGoodForAllFutureRedemptions (TransferAllowance other) {
            if (other.value == 0) return true;
            if (!(other instanceof GtfsTransferAllowance)) return false;
            return Objects.equals(fareKey, ((GtfsTransferAllowance) other).fareKey)
                    && super.atLeastAsGoodForAllFutureRedemptions(other);
        }
    }
}
