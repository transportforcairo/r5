package com.conveyal.r5.profile;

import com.conveyal.r5.analyst.network.GridGtfsGenerator;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.api.util.TransitModes;
import com.conveyal.r5.transit.TransportNetwork;
import gnu.trove.map.TIntIntMap;
import gnu.trove.map.hash.TIntIntHashMap;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static com.conveyal.r5.analyst.network.SimpsonDesertTests.SIMPSON_DESERT_CORNER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for McRaptorSuboptimalPathProfileRouter on a small synthetic grid network.
 */
public class McRaptorSuboptimalPathProfileRouterTest {

    /** Headway of the single route in minutes. */
    private static final int HEADWAY_MINUTES = 10;

    /**
     * Every sampled departure time in the window should yield paths to the destination, not only the first one.
     * See https://github.com/conveyal/r5/issues/499: the best time at the target found for an earlier departure time
     * was carried over to the later ones, so their states were pruned as if they were far worse than optimal.
     */
    @Test
    public void everyDepartureTimeReachesTheDestination () {
        GridLayout gridLayout = new GridLayout(SIMPSON_DESERT_CORNER, 20);
        gridLayout.addHorizontalRoute(10, HEADWAY_MINUTES);
        TransportNetwork network = gridLayout.generateNetwork();

        // Origin and destination are stops ten blocks apart on the same route, reached with zero access and egress
        // time, so the only components of travel time are waiting and riding.
        int originStop = stopIndex(network, 2, 10);
        int destinationStop = stopIndex(network, 12, 10);
        int rideSeconds = 10 * gridLayout.transitBlockTraversalTimeSeconds;

        ProfileRequest request = new ProfileRequest();
        request.date = GridGtfsGenerator.WEEKDAY_DATE;
        request.fromTime = 7 * 60 * 60;
        request.toTime = 8 * 60 * 60;
        request.monteCarloDraws = 6;
        request.transitModes = EnumSet.allOf(TransitModes.class);
        request.accessModes = EnumSet.of(LegMode.WALK);
        request.egressModes = EnumSet.of(LegMode.WALK);
        // maxFare < 0 (the default) selects the suboptimal-path pruning that issue 499 is about.
        assertTrue(request.maxFare < 0);

        Map<LegMode, TIntIntMap> accessTimes = Map.of(LegMode.WALK, singleStop(originStop));
        Map<LegMode, TIntIntMap> egressTimes = Map.of(LegMode.WALK, singleStop(destinationStop));

        McRaptorSuboptimalPathProfileRouter router = new McRaptorSuboptimalPathProfileRouter(
                network,
                request,
                accessTimes,
                egressTimes,
                departureTime -> new SuboptimalDominatingList(request.suboptimalMinutes),
                null,
                true
        );
        router.route();

        assertEquals(request.monteCarloDraws, router.finalStatesByDepartureTime.size());
        // The longest possible wait is one headway plus the boarding slack.
        int maxTravelTimeSeconds = HEADWAY_MINUTES * 60 + McRaptorSuboptimalPathProfileRouter.BOARD_SLACK + rideSeconds;
        router.finalStatesByDepartureTime.forEachEntry((departureTime, states) -> {
            assertFalse(states.isEmpty(), "No path found for departure at " + clock(departureTime));
            int bestArrival = bestArrival(states);
            int travelTimeSeconds = bestArrival - departureTime;
            assertTrue(travelTimeSeconds >= rideSeconds, "Arrived before it was possible: " + clock(departureTime));
            assertTrue(travelTimeSeconds <= maxTravelTimeSeconds,
                    "Travel time " + travelTimeSeconds + " s too long for departure at " + clock(departureTime));
            return true;
        });
    }

    private static int stopIndex (TransportNetwork network, int x, int y) {
        // Match on the unscoped part: the grid generator does not set feed_id on its stops.
        String stopIdSuffix = String.format(":X%dY%d", x, y);
        List<String> stopIds = network.transitLayer.stopIdForIndex;
        for (int index = 0; index < stopIds.size(); index++) {
            if (stopIds.get(index).endsWith(stopIdSuffix)) return index;
        }
        throw new AssertionError("Stop not found: " + stopIdSuffix);
    }

    private static TIntIntMap singleStop (int stop) {
        TIntIntMap times = new TIntIntHashMap();
        times.put(stop, 0);
        return times;
    }

    private static int bestArrival (Collection<McRaptorSuboptimalPathProfileRouter.McRaptorState> states) {
        return states.stream().mapToInt(s -> s.time).min().getAsInt();
    }

    private static String clock (int secondsSinceMidnight) {
        return String.format("%d:%02d:%02d", secondsSinceMidnight / 3600, secondsSinceMidnight / 60 % 60,
                secondsSinceMidnight % 60);
    }
}
