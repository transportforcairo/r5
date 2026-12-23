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
import java.util.Arrays;
import java.util.BitSet;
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
 * A ride that no fare covers on its own is charged the default fare for its route (see {@link EstimatedRouteFares}),
 * or for its agency, or the overall default fare, or nothing. Feeds that only price some services (for example a metro feed combined with a bus feed without fares) can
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

    /**
     * Default fare in currency units for a ride no fare covers, by scoped route id ("feed:route", or the bare route id
     * when the feed is not known). Takes precedence over the agency and overall defaults.
     */
    public Map<String, Double> defaultFareByRoute = new HashMap<>();

    /** Default fare in currency units for a ride no fare covers, by agency_id. Takes precedence over defaultFare. */
    public Map<String, Double> defaultFareByAgency = new HashMap<>();

    /** Default fare in currency units for a ride no fare covers and whose agency has no default. Null means free. */
    public Double defaultFare;

    /** Indexes of the transit layer's fares, built on first use. */
    private transient volatile FareIndex index;

    /** How many routes a feed has, how many some GTFS fare could apply to, and the currencies of its fares. */
    public static final class FeedFares {
        public final String feedId;
        public int routes;
        public int routesWithFares;
        public final Set<String> currencies = new TreeSet<>();
        /** The lowest and highest fare prices in the feed, in currency units; null if it has no fares. */
        public Double lowestPrice;
        public Double highestPrice;

        FeedFares (String feedId) {
            this.feedId = feedId;
        }
    }

    /**
     * For each feed of the network, its routes and how many of them some GTFS fare could apply to (a fare naming the
     * route or naming no route, from the same feed). Rides on the other routes cost nothing in fare-aware routing.
     */
    public static List<FeedFares> faresByFeed (TransitLayer transitLayer) {
        FareIndex index = new FareIndex(transitLayer.fares, 100);
        Map<String, FeedFares> byFeed = new java.util.TreeMap<>();
        Set<String> seen = new HashSet<>();
        for (TripPattern pattern : transitLayer.tripPatterns) {
            int colon = pattern.routeId == null ? -1 : pattern.routeId.indexOf(':');
            String feedId = colon < 0 ? "" : pattern.routeId.substring(0, colon);
            RouteInfo route = transitLayer.routes.get(pattern.routeIndex);
            if (!seen.add(feedId + ":" + route.route_id)) continue;
            FeedFares f = byFeed.computeIfAbsent(feedId, FeedFares::new);
            f.routes++;
            Integer feedCode = index.feedCodes.get(feedId);
            for (FareInfo fare : index.faresForRoute(route.route_id)) {
                // As in FareInfo.coversRide: a fare applies to rides of its own feed only.
                if (fare.feedCode < 0 || (feedCode != null && fare.feedCode == feedCode)) {
                    f.routesWithFares++;
                    break;
                }
            }
        }
        if (transitLayer.fares != null) {
            for (Fare fare : transitLayer.fares.values()) {
                FareAttribute a = fare.fare_attribute;
                if (a == null) continue;
                FeedFares f = byFeed.get(a.feed_id == null ? "" : a.feed_id);
                if (f == null) continue;
                if (a.currency_type != null) f.currencies.add(a.currency_type.trim().toUpperCase(java.util.Locale.ROOT));
                f.lowestPrice = f.lowestPrice == null ? a.price : Math.min(f.lowestPrice, a.price);
                f.highestPrice = f.highestPrice == null ? a.price : Math.max(f.highestPrice, a.price);
            }
        }
        return new ArrayList<>(byFeed.values());
    }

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
        FareIndex fares = index();
        Journey journey = journeyOf(state, fares);
        return allowanceAfter(journey, fares, maxClockTime);
    }

    /** The fare paid for the given rides and the transfer allowance left after them. */
    FareBounds priceRides (List<Ride> rides, FareIndex fares, int maxClockTime) {
        Journey journey = Journey.EMPTY;
        for (Ride ride : rides) journey = journey.plus(ride, fares, this);
        return allowanceAfter(journey, fares, maxClockTime);
    }

    /**
     * The rides of a journey, with the cheapest price of each of its first i rides as cost[i]. Each ride's price only
     * depends on the rides before it, so a journey one ride longer reuses the costs of the shorter one.
     */
    static final class Journey {
        static final Journey EMPTY = new Journey(null, new Ride[0], new int[] {0});

        /** The fare index the rides are encoded for. */
        final FareIndex index;
        final Ride[] rides;
        /** cost[i] is the cheapest price of the first i rides, split into groups that are each covered by one fare. */
        final int[] cost;

        private Journey (FareIndex index, Ride[] rides, int[] cost) {
            this.index = index;
            this.rides = rides;
            this.cost = cost;
        }

        Journey plus (Ride ride, FareIndex fares, GtfsFareRulesCalculator calculator) {
            fares.encode(ride);
            int n = rides.length + 1;
            Ride[] longer = Arrays.copyOf(rides, n);
            longer[n - 1] = ride;
            int[] longerCost = Arrays.copyOf(cost, n + 1);
            List<Ride> list = Arrays.asList(longer);
            int best = cost[n - 1] + fares.singleRidePrice(ride, calculator);
            for (int j = 0; j < n - 1; j++) {
                int groupPrice = fares.cheapestFare(list, j, n - 1);
                if (groupPrice != Integer.MAX_VALUE && cost[j] + groupPrice < best) best = cost[j] + groupPrice;
            }
            longerCost[n] = best;
            return new Journey(fares, longer, longerCost);
        }
    }

    /** A fare that also keeps the journey it prices, so that journeys continuing from it need not price it again. */
    static final class GtfsFareBounds extends FareBounds {
        final Journey journey;

        GtfsFareBounds (int cumulativeFarePaid, TransferAllowance transferAllowance, Journey journey) {
            super(cumulativeFarePaid, transferAllowance);
            this.journey = journey;
        }
    }

    /** The journey ending at the given state, reusing the journey priced for an earlier state where there is one. */
    private Journey journeyOf (McRaptorState state, FareIndex fares) {
        if (state == null) return Journey.EMPTY;
        if (state.fare instanceof GtfsFareBounds && ((GtfsFareBounds) state.fare).journey.index == fares) {
            return ((GtfsFareBounds) state.fare).journey;
        }
        Journey before = journeyOf(state.back, fares);
        if (state.pattern == -1 || state.back == null) return before;
        return before.plus(rideOf(state, fares), fares, this);
    }

    /**
     * The fare paid for a journey and the transfer allowance left after it. Which groups ending with the last ride
     * could still take in more rides? The fare could then change by up to cost[n] - cost[j] for the earliest such
     * group start j, and a further ride could be covered instead of paid for (at most the dearest fare).
     */
    private static FareBounds allowanceAfter (Journey journey, FareIndex fares, int maxClockTime) {
        int n = journey.rides.length;
        if (n == 0) return new GtfsFareBounds(0, new TransferAllowance(), journey);
        List<Ride> rides = Arrays.asList(journey.rides);
        int[] cost = journey.cost;
        Ride last = rides.get(n - 1);
        int earliestExtendable = -1;
        int remainingTransfers = 0;
        int expiration = 0;
        Set<String> extendableFares = new TreeSet<>();
        for (int j = n - 1; j >= 0; j--) {
            for (FareInfo fare : rides.get(j).fares) {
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
        if (earliestExtendable < 0) return new GtfsFareBounds(cost[n], new TransferAllowance(), journey);
        int value = cost[n] - cost[earliestExtendable] + fares.highestPrice;
        TransferAllowance allowance = new GtfsTransferAllowance(
                value, remainingTransfers, expiration, String.join(",", extendableFares)
        ).tightenExpiration(maxClockTime);
        return new GtfsFareBounds(cost[n], allowance, journey);
    }

    /**
     * One transit ride of a journey, with what fare rules need to know about it. The ids are also held as small
     * integer codes given by a fare index (see {@link FareIndex#encode}), which is how fares are matched while routing.
     */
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

        /** The index that gave the codes below, or null if not yet encoded. */
        FareIndex encodedBy;
        int feed;
        int route;
        int boardZoneCode;
        int alightZoneCode;
        BitSet zones;
        /** The fares of the ride's feed that might cover it. */
        FareInfo[] fares;
        /** Price in fare units when no fare covers the ride, or -1 to look it up from the calculator's defaults. */
        int defaultPrice = -1;
    }

    /** The transit ride ending at the given state, which must have a pattern and a state before it. */
    private Ride rideOf (McRaptorState s, FareIndex fares) {
        TripPattern pattern = transitLayer.tripPatterns.get(s.pattern);
        RouteInfo route = transitLayer.routes.get(pattern.routeIndex);
        Ride ride = new Ride();
        int colon = pattern.routeId == null ? -1 : pattern.routeId.indexOf(':');
        ride.feedId = colon < 0 ? null : pattern.routeId.substring(0, colon);
        ride.routeId = route.route_id;
        ride.agencyId = route.agency_id;
        ride.boardZone = transitLayer.fareZoneForStop.get(s.back.stop);
        ride.alightZone = transitLayer.fareZoneForStop.get(s.stop);
        ride.defaultPrice = defaultPrices()[s.pattern];
        // Only contains_id rules look at the zones passed through; skip them when no fare has such rules.
        if (fares.anyContains) {
            ride.zonesVisited = new HashSet<>();
            if (ride.boardZone != null) ride.zonesVisited.add(ride.boardZone);
            if (ride.alightZone != null) ride.zonesVisited.add(ride.alightZone);
            for (int p = s.boardStopPosition + 1; p <= s.alightStopPosition && p < pattern.stops.length; p++) {
                String zone = transitLayer.fareZoneForStop.get(pattern.stops[p]);
                if (zone != null) ride.zonesVisited.add(zone);
            }
        }
        ride.boardTime = s.boardTime;
        ride.alightTime = s.time;
        return ride;
    }

    /** For each pattern, whether a ride on it adds a fixed fare (see {@link #rideAddsFixedFare}); built on first use. */
    private transient volatile boolean[] fixedFareByPattern;

    /**
     * True when every fare that could cover a ride on the pattern allows no transfers and has no zone rules. Such a
     * ride is then priced on its own, by the cheapest of those fares (or its default fare), wherever it is boarded and
     * left; no fare can group it with the rides before it, and it leaves no fare that a later ride could extend.
     */
    @Override
    public boolean rideAddsFixedFare (int patternIndex) {
        boolean[] fixed = fixedFareByPattern;
        if (fixed == null || fixed.length != transitLayer.tripPatterns.size()) {
            FareIndex index = index();
            fixed = new boolean[transitLayer.tripPatterns.size()];
            for (int p = 0; p < fixed.length; p++) {
                TripPattern pattern = transitLayer.tripPatterns.get(p);
                Ride ride = new Ride();
                int colon = pattern.routeId == null ? -1 : pattern.routeId.indexOf(':');
                ride.feedId = colon < 0 ? null : pattern.routeId.substring(0, colon);
                ride.routeId = transitLayer.routes.get(pattern.routeIndex).route_id;
                index.encode(ride);
                boolean all = true;
                for (FareInfo fare : ride.fares) {
                    if (fare.transfers != 0 || fare.destinationSlotsByOriginSlot != null || fare.containsCodes != null) {
                        all = false;
                        break;
                    }
                }
                fixed[p] = all;
            }
            fixedFareByPattern = fixed;
        }
        return fixed[patternIndex];
    }

    /** Default price of a ride on each pattern in fare units, for rides no fare covers; built on first use. */
    private transient volatile int[] defaultPriceByPattern;

    private int[] defaultPrices () {
        int[] prices = defaultPriceByPattern;
        if (prices == null || prices.length != transitLayer.tripPatterns.size()) {
            prices = new int[transitLayer.tripPatterns.size()];
            for (int p = 0; p < prices.length; p++) {
                TripPattern pattern = transitLayer.tripPatterns.get(p);
                Double fare = pattern.routeId == null ? null : defaultFareByRoute.get(pattern.routeId);
                if (fare == null) fare = defaultFareByAgency.get(transitLayer.routes.get(pattern.routeIndex).agency_id);
                if (fare == null) fare = defaultFare;
                prices[p] = fare == null ? 0 : (int) Math.round(fare * fareUnitsPerCurrencyUnit);
            }
            defaultPriceByPattern = prices;
        }
        return prices;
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

    /**
     * A GTFS fare reduced to what this calculator needs, with its rules indexed. Feeds, routes and zones are matched
     * by integer codes that the fare index gives to every id named in a fare (see {@link FareIndex#encode}).
     */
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

        /** Code of the fare's feed, or -1 if not known. */
        int feedCode = -1;
        /** Codes of the routes named in the fare's rules, or null if no rule names a route. */
        BitSet routeCodes;
        /**
         * Destination zones by origin zone, both as slots (zone code + 1, with slot 0 for a blank zone); null if no
         * rule names a zone. Origins named in no rule have no set.
         */
        BitSet[] destinationSlotsByOriginSlot;
        /** Codes of the zones in contains_id rules, or null if none. */
        BitSet containsCodes;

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

        /** Give the fare's ids their codes, once every fare's ids have been coded. */
        void encode (FareIndex index) {
            feedCode = feedId == null ? -1 : index.feedCodes.get(feedId);
            if (!routes.isEmpty()) {
                routeCodes = new BitSet();
                for (String route : routes) routeCodes.set(index.routeCodes.get(route));
            }
            if (!destinationsByOrigin.isEmpty()) {
                destinationSlotsByOriginSlot = new BitSet[index.zoneSlots()];
                destinationsByOrigin.forEach((origin, destinations) -> {
                    BitSet slots = new BitSet();
                    for (String destination : destinations) slots.set(index.zoneSlot(destination));
                    destinationSlotsByOriginSlot[index.zoneSlot(origin)] = slots;
                });
            }
            if (!contains.isEmpty()) {
                containsCodes = new BitSet();
                for (String zone : contains) containsCodes.set(index.zoneCode(zone));
            }
        }

        boolean coversRide (Ride ride) {
            if (feedCode >= 0 && ride.feed >= 0 && feedCode != ride.feed) return false;
            return routeCodes == null || routeCodes.get(ride.route);
        }

        /** Zones are given as codes; -1 is a stop without a zone, which only blank origins or destinations match. */
        boolean matchesZones (int origin, int destination) {
            if (destinationSlotsByOriginSlot == null) return true;
            return matchesDestination(destinationSlotsByOriginSlot[origin + 1], destination)
                    || matchesDestination(destinationSlotsByOriginSlot[0], destination);
        }

        private static boolean matchesDestination (BitSet destinationSlots, int destination) {
            return destinationSlots != null && (destinationSlots.get(destination + 1) || destinationSlots.get(0));
        }

        /** Whether this fare covers rides first to last (inclusive) as one group. */
        boolean covers (List<Ride> rides, int first, int last) {
            if (last - first > transfers) return false;
            if (transferDuration > 0 && rides.get(last).boardTime - rides.get(first).boardTime > transferDuration) {
                return false;
            }
            BitSet zones = containsCodes == null ? null : new BitSet();
            for (int r = first; r <= last; r++) {
                if (!coversRide(rides.get(r))) return false;
                if (zones != null) zones.or(rides.get(r).zones);
            }
            if (!matchesZones(rides.get(first).boardZoneCode, rides.get(last).alightZoneCode)) return false;
            return zones == null || zones.equals(containsCodes);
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
                if (containsCodes != null) {
                    BitSet zones = rides.get(r).zones;
                    for (int z = zones.nextSetBit(0); z >= 0; z = zones.nextSetBit(z + 1)) {
                        if (!containsCodes.get(z)) return false;
                    }
                }
            }
            if (destinationSlotsByOriginSlot == null) return true;
            return destinationSlotsByOriginSlot[rides.get(first).boardZoneCode + 1] != null
                    || destinationSlotsByOriginSlot[0] != null;
        }
    }

    /**
     * The transit layer's fares, indexed by the routes they cover. Every feed, route and zone id named in a fare is
     * given an integer code (its order of first appearance; any text will do). Ids that no fare names share one
     * "unknown" code, which no fare matches.
     */
    static class FareIndex {
        /** The fares indexed, to tell whether the index is still current. */
        final Map<String, Fare> fares;
        final FareInfo[] faresWithoutRoutes;
        /** By route code (the unknown route code last), the fares naming that route followed by those naming none. */
        final FareInfo[][] faresByRouteCode;
        /**
         * By route code and feed slot (feed code + 1; slot 0 for a ride whose feed is not known), the fares of
         * faresByRouteCode that a ride of that feed could use: fares of other feeds are left out.
         */
        final FareInfo[][][] faresByRouteAndFeedSlot;
        /** Whether any fare has contains_id rules, the only rules that look at the zones a ride passes through. */
        final boolean anyContains;
        final int highestPrice;
        final int unitsPerCurrencyUnit;

        final Map<String, Integer> feedCodes = new HashMap<>();
        final Map<String, Integer> routeCodes = new HashMap<>();
        final Map<String, Integer> zoneCodes = new HashMap<>();

        FareIndex (Map<String, Fare> fares, int unitsPerCurrencyUnit) {
            this.fares = fares;
            this.unitsPerCurrencyUnit = unitsPerCurrencyUnit;
            int highest = 0;
            int nZeroDurations = 0;
            List<FareInfo> infos = new ArrayList<>();
            if (fares != null) {
                for (Fare fare : fares.values()) {
                    if (fare.fare_attribute == null) {
                        LOG.warn("Fare {} has rules but no attributes; it is ignored.", fare.fare_id);
                        continue;
                    }
                    FareInfo info = new FareInfo(fare, unitsPerCurrencyUnit);
                    if (fare.fare_attribute.transfer_duration == 0) nZeroDurations++;
                    highest = Math.max(highest, info.price);
                    infos.add(info);
                    if (info.feedId != null) feedCodes.putIfAbsent(info.feedId, feedCodes.size());
                    for (String route : info.routes) routeCodes.putIfAbsent(route, routeCodes.size());
                    info.destinationsByOrigin.forEach((origin, destinations) -> {
                        if (origin != null) zoneCodes.putIfAbsent(origin, zoneCodes.size());
                        for (String d : destinations) if (d != null) zoneCodes.putIfAbsent(d, zoneCodes.size());
                    });
                    for (String zone : info.contains) zoneCodes.putIfAbsent(zone, zoneCodes.size());
                }
            }
            List<FareInfo> withoutRoutes = new ArrayList<>();
            List<List<FareInfo>> byRoute = new ArrayList<>();
            for (int r = 0; r <= routeCodes.size(); r++) byRoute.add(new ArrayList<>());
            for (FareInfo info : infos) {
                info.encode(this);
                if (info.routes.isEmpty()) {
                    withoutRoutes.add(info);
                } else {
                    for (String route : info.routes) byRoute.get(routeCodes.get(route)).add(info);
                }
            }
            faresWithoutRoutes = withoutRoutes.toArray(new FareInfo[0]);
            faresByRouteCode = new FareInfo[byRoute.size()][];
            for (int r = 0; r < byRoute.size(); r++) {
                List<FareInfo> all = byRoute.get(r);
                all.addAll(withoutRoutes);
                faresByRouteCode[r] = all.toArray(new FareInfo[0]);
            }
            int feedSlots = feedCodes.size() + 2;          // unknown feed, each feed code, and a feed no fare names
            faresByRouteAndFeedSlot = new FareInfo[faresByRouteCode.length][feedSlots][];
            boolean contains = false;
            for (int r = 0; r < faresByRouteCode.length; r++) {
                faresByRouteAndFeedSlot[r][0] = faresByRouteCode[r];
                for (int slot = 1; slot < feedSlots; slot++) {
                    int feed = slot - 1;
                    faresByRouteAndFeedSlot[r][slot] = Arrays.stream(faresByRouteCode[r])
                            .filter(f -> f.feedCode < 0 || f.feedCode == feed).toArray(FareInfo[]::new);
                }
                for (FareInfo f : faresByRouteCode[r]) contains |= f.containsCodes != null;
            }
            anyContains = contains;
            if (nZeroDurations > 0) {
                LOG.info("{} fares have a blank or zero transfer_duration, treated as no time limit.", nZeroDurations);
            }
            highestPrice = highest;
            LOG.info("Indexed {} GTFS fares without route rules and fares for {} routes; highest price {}.",
                    faresWithoutRoutes.length, routeCodes.size(), highestPrice);
        }

        /** The code of a zone named in some fare, or the unknown zone code; -1 for no zone. */
        int zoneCode (String zone) {
            if (zone == null) return -1;
            Integer code = zoneCodes.get(zone);
            return code == null ? zoneCodes.size() : code;
        }

        /** Zone code + 1: slot 0 is a blank zone, and the last slot the unknown zone. */
        int zoneSlot (String zone) {
            return zoneCode(zone) + 1;
        }

        int zoneSlots () {
            return zoneCodes.size() + 2;
        }

        /** Give a ride the codes of its ids in this index. Rides belong to one search, so this needs no lock. */
        void encode (Ride ride) {
            if (ride.encodedBy == this) return;
            Integer feed = ride.feedId == null ? null : feedCodes.get(ride.feedId);
            ride.feed = ride.feedId == null ? -1 : feed == null ? feedCodes.size() : feed;
            Integer route = ride.routeId == null ? null : routeCodes.get(ride.routeId);
            ride.route = route == null ? routeCodes.size() : route;
            ride.fares = faresByRouteAndFeedSlot[ride.route][ride.feed + 1];
            ride.boardZoneCode = zoneCode(ride.boardZone);
            ride.alightZoneCode = zoneCode(ride.alightZone);
            ride.zones = new BitSet();
            // A visited zone no fare names, or a missing one, takes the unknown code, which no contains_id rule has.
            if (ride.zonesVisited != null) {
                for (String zone : ride.zonesVisited) ride.zones.set(zone == null ? zoneCodes.size() : zoneCode(zone));
            }
            ride.encodedBy = this;
        }

        /** Fares that might cover a ride on the given route. */
        FareInfo[] faresForRoute (String routeId) {
            Integer route = routeId == null ? null : routeCodes.get(routeId);
            return route == null ? faresWithoutRoutes : faresByRouteCode[route];
        }

        /** The price of the cheapest fare covering rides first to last as one group, or MAX_VALUE if none does. */
        int cheapestFare (List<Ride> rides, int first, int last) {
            int best = Integer.MAX_VALUE;
            for (FareInfo fare : rides.get(first).fares) {
                if (fare.price < best && fare.covers(rides, first, last)) best = fare.price;
            }
            return best;
        }

        /** The price of one ride on its own: the cheapest fare covering it, or else the applicable default fare. */
        int singleRidePrice (Ride ride, GtfsFareRulesCalculator calculator) {
            int best = cheapestFare(Collections.singletonList(ride), 0, 0);
            if (best != Integer.MAX_VALUE) return best;
            if (ride.defaultPrice >= 0) return ride.defaultPrice;
            Double fallback = calculator.defaultFareByRoute.isEmpty() ? null : calculator.defaultFareByRoute.get(
                    ride.feedId == null ? ride.routeId : ride.feedId + ":" + ride.routeId);
            if (fallback == null) fallback = calculator.defaultFareByAgency.get(ride.agencyId);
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
