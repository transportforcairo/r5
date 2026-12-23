package com.conveyal.r5.analyst.fare;

import com.conveyal.gtfs.model.Fare;
import com.conveyal.r5.analyst.fare.EstimatedRouteFares.Route;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator.FareIndex;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator.Ride;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests of the fares estimated for routes that no GTFS fare covers, and of how the fare calculator charges them. */
public class EstimatedRouteFaresTest {

    @Test
    public void unpricedRoutesGetFaresFromSimilarRoutes () {
        List<Route> routes = new ArrayList<>();
        // Twelve priced microbus routes whose fare is 7 + 0.40 per km.
        for (int i = 0; i < 12; i++) {
            double km = 5 + 2.5 * i;
            routes.add(new Route("bus", "MB" + i, "MICRO", km, 7 + 0.4 * km, true));
        }
        routes.add(new Route("bus", "MB-new", "MICRO", 20, null, false));
        routes.add(new Route("bus", "MB-long", "MICRO", 200, null, false));
        // Two priced CTA routes: too few for a line, so their median.
        routes.add(new Route("bus", "C1", "CTA", 10, 15.0, true));
        routes.add(new Route("bus", "C2", "CTA", 30, 18.0, true));
        routes.add(new Route("bus", "C-new", "CTA", 50, null, false));
        // An agency with no priced route: the median of the whole feed.
        routes.add(new Route("bus", "COOP1", "COOP", 15, null, false));
        // Metro routes priced by zone rules are covered but are not examples, and get no estimate.
        routes.add(new Route("metro", "M1", "NAT", 40, null, true));
        // A feed with no priced route gets no estimates.
        routes.add(new Route("other", "X1", "OTHER", 10, null, false));

        EstimatedRouteFares estimates = EstimatedRouteFares.fromRoutes(routes);

        assertEquals(15.0, estimates.fareByRoute.get("bus:MB-new"), 1e-9);     // 7 + 0.4 × 20
        // Kept within the agency's priced range: at most 7 + 0.4 × 32.5 = 20.
        assertEquals(20.0, estimates.fareByRoute.get("bus:MB-long"), 1e-9);
        assertEquals(16.5, estimates.fareByRoute.get("bus:C-new"), 1e-9);      // median of 15 and 18
        assertTrue(estimates.fareByRoute.containsKey("bus:COOP1"));
        assertFalse(estimates.fareByRoute.containsKey("metro:M1"));
        assertFalse(estimates.fareByRoute.containsKey("other:X1"));
        assertEquals(4, estimates.routesByFeed.get("bus"));
        // Fares that are all multiples of half a unit give estimates rounded to half a unit.
        for (double fare : estimates.fareByRoute.values()) assertEquals(0, (fare * 2) % 1, 1e-9);
    }

    @Test
    public void estimatedRouteFareIsChargedBeforeAgencyDefaults () {
        Map<String, Fare> fares = new HashMap<>();
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        calculator.defaultFareByRoute = Map.of("bus:R9", 12.5);
        calculator.defaultFareByAgency.put("MICRO", 3.0);
        FareIndex index = new FareIndex(fares, 100);
        int maxTime = 24 * 60 * 60;
        assertEquals(1250, calculator.priceRides(List.of(ride("bus", "R9", "MICRO")), index, maxTime)
                .cumulativeFarePaid);
        // The same route id in another feed is a different route.
        assertEquals(300, calculator.priceRides(List.of(ride("rail", "R9", "MICRO")), index, maxTime)
                .cumulativeFarePaid);
    }

    private static Ride ride (String feedId, String routeId, String agencyId) {
        Ride ride = new Ride();
        ride.feedId = feedId;
        ride.routeId = routeId;
        ride.agencyId = agencyId;
        ride.zonesVisited = new HashSet<>();
        ride.boardTime = 0;
        ride.alightTime = 600;
        return ride;
    }
}
