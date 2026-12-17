package com.conveyal.r5.profile;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;

import java.util.ArrayList;
import java.util.List;

import static com.conveyal.r5.analyst.network.SimpsonDesertTests.SIMPSON_DESERT_CORNER;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fare router can answer several fare caps from one search, and can search departure times on several threads.
 * Neither may change results.
 */
public class McRaptorFareCapsTest {

    // A cap of zero allows no transit at all, so the caps certainly change some travel times.
    private static final int[] CAPS = {0, 100, 300};

    private static GridLayout gridLayout;
    private static TransportNetwork network;
    private static FreeFormPointSet destinations;

    @BeforeAll
    static void buildNetwork () {
        gridLayout = new GridLayout(SIMPSON_DESERT_CORNER, 100);
        // A grid of frequency routes, so destinations need one, two or three rides and random offsets matter.
        gridLayout.addHorizontalFrequencyRoute(20, 10);
        gridLayout.addHorizontalFrequencyRoute(60, 12);
        gridLayout.addVerticalFrequencyRoute(40, 15);
        gridLayout.addVerticalFrequencyRoute(80, 10);
        network = gridLayout.generateNetwork();
        // Destinations along the routes, reached with one, two or three rides, within walking distance of a stop.
        List<Coordinate> points = new ArrayList<>();
        for (int k = 30; k <= 90; k += 20) {
            points.add(gridLayout.getIntersectionLatLon(k, 20));
            points.add(gridLayout.getIntersectionLatLon(k, 60));
            points.add(gridLayout.getIntersectionLatLon(40, k));
            points.add(gridLayout.getIntersectionLatLon(80, k));
        }
        destinations = new FreeFormPointSet(points.toArray(new Coordinate[0]));
    }

    /** One search for several caps gives exactly the times of one search per cap. */
    @Test
    public void oneSearchForSeveralCapsMatchesOneSearchPerCap () {
        OneOriginResult[] together = new TravelTimeComputer(task(new SimpleInRoutingFareCalculator(), 0), network)
                .computeTravelTimesForFareCaps(CAPS);
        boolean capsDiffer = false;
        for (int c = 0; c < CAPS.length; c++) {
            int[][] separate = new TravelTimeComputer(task(new SimpleInRoutingFareCalculator(), CAPS[c]), network)
                    .computeTravelTimes().travelTimes.getValues();
            assertArrayEquals(separate, together[c].travelTimes.getValues(), "cap " + CAPS[c]);
            if (c > 0) {
                capsDiffer |= !java.util.Arrays.deepEquals(together[c].travelTimes.getValues(),
                        together[c - 1].travelTimes.getValues());
            }
        }
        // Make sure the test means something: the caps do restrict travel.
        assertTrue(capsDiffer, "fare caps should change some travel times");
    }

    /** Searching departure times on several threads gives exactly the times of searching them one after another. */
    @Test
    public void parallelSearchMatchesSequentialSearch () {
        SimpleInRoutingFareCalculator threadSafe = new SimpleInRoutingFareCalculator();
        assertTrue(threadSafe.isThreadSafe());
        SimpleInRoutingFareCalculator sequentialOnly = new SimpleInRoutingFareCalculator() {
            @Override
            public boolean isThreadSafe () {
                return false;
            }
        };
        assertFalse(sequentialOnly.isThreadSafe());
        OneOriginResult[] parallel = new TravelTimeComputer(task(threadSafe, 0), network)
                .computeTravelTimesForFareCaps(CAPS);
        OneOriginResult[] sequential = new TravelTimeComputer(task(sequentialOnly, 0), network)
                .computeTravelTimesForFareCaps(CAPS);
        for (int c = 0; c < CAPS.length; c++) {
            assertArrayEquals(sequential[c].travelTimes.getValues(), parallel[c].travelTimes.getValues(),
                    "cap " + CAPS[c]);
        }
    }

    /**
     * Skipping states that an existing state dominates whatever their fare (FareDominatingList's
     * dominatesEveryContinuationOf) changes no travel time.
     */
    @Test
    public void skippingCertainlyDominatedStatesChangesNothing () {
        RegionalTask request = task(new SimpleInRoutingFareCalculator(), 300);
        int maxClockTime = request.toTime + request.maxTripDurationMinutes * 60;
        int[][] withCheck = fareRouterTimes(request, departureTime -> new FareDominatingList(
                request.inRoutingFareCalculator, request.maxFare, maxClockTime));
        int[][] withoutCheck = fareRouterTimes(request, departureTime -> new FareDominatingList(
                request.inRoutingFareCalculator, request.maxFare, maxClockTime) {
            @Override
            public boolean dominatesEveryContinuationOf (int time, McRaptorSuboptimalPathProfileRouter.McRaptorState back) {
                return false;
            }
        });
        assertArrayEquals(withoutCheck, withCheck);
        long reached = java.util.Arrays.stream(withCheck).flatMapToInt(java.util.Arrays::stream)
                .filter(t -> t != FastRaptorWorker.UNREACHED).count();
        assertTrue(reached > 100, "the search should reach many stops, not " + reached);
    }

    private static int[][] fareRouterTimes (RegionalTask request, java.util.function.IntFunction<DominatingList> lists) {
        // Start at the stop nearest the origin intersection.
        Coordinate origin = gridLayout.getIntersectionLatLon(20, 20);
        int originStop = -1;
        double nearest = Double.MAX_VALUE;
        for (int s = 0; s < network.transitLayer.getStopCount(); s++) {
            var stop = network.transitLayer.stopForIndex.get(s);
            double d = Math.hypot(stop.stop_lat - origin.y, stop.stop_lon - origin.x);
            if (d < nearest) {
                nearest = d;
                originStop = s;
            }
        }
        gnu.trove.map.TIntIntMap access = new gnu.trove.map.hash.TIntIntHashMap();
        access.put(originStop, 0);
        McRaptorSuboptimalPathProfileRouter router = new McRaptorSuboptimalPathProfileRouter(network, request,
                java.util.Map.of(com.conveyal.r5.api.util.LegMode.WALK, access), null, lists,
                com.conveyal.r5.analyst.fare.InRoutingFareCalculator.getCollator(request));
        router.route();
        return router.getBestTimes();
    }

    private static RegionalTask task (SimpleInRoutingFareCalculator calculator, int maxFare) {
        calculator.fare = 100;
        RegionalTask task = gridLayout.newTaskBuilder()
                .weekdayMorningPeak()
                .setOrigin(20, 20)
                .freeformDestinations(destinations)
                .monteCarloDraws(12)
                .buildRegional();
        task.inRoutingFareCalculator = calculator;
        task.maxFare = maxFare;
        return task;
    }
}
