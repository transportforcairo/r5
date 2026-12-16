package com.conveyal.r5.analyst.network.scene;

import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.EnumSet;

import static com.conveyal.r5.analyst.network.scene.OnDemandTransitEgressTest.feederEgressNetwork;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.minutesByTransit;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.minutesByTransitWithFares;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.useFileStorage;
import static com.conveyal.r5.api.util.LegMode.ON_DEMAND;
import static com.conveyal.r5.api.util.LegMode.WALK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests of on-demand egress legs after scheduled transit when routing with fares, which uses the McRAPTOR router
/// instead of the time-only one. The scene is the one in OnDemandTransitEgressTest: a bus every ten minutes from a far
/// junction to a hub, taking ten minutes, and a flex service from the hub to a zone. Times are medians in whole
/// minutes.
public class OnDemandFareEgressTest {

    @TempDir
    Path tempDir;

    private static final double[] FAR = {12500, 20};

    private static final double[] ZONE = {500, 20};

    /// The price of one bus ride.
    private static final int BUS_FARE = 100;

    private static SimpleInRoutingFareCalculator flatFare () {
        SimpleInRoutingFareCalculator calculator = new SimpleInRoutingFareCalculator();
        calculator.fare = BUS_FARE;
        return calculator;
    }

    @BeforeEach
    void fileStorage () {
        useFileStorage(tempDir);
    }

    /// With fares, a flex ride from the bus into the zone should be as useful as without fares.
    @Test
    void flexEgressAfterTransitWithFares () {
        Scene scene = new Scene();
        TransportNetwork network = feederEgressNetwork(scene);
        int withoutFares = minutesByTransit(network, scene, FAR[0], FAR[1],
              EnumSet.of(WALK), EnumSet.of(WALK, ON_DEMAND), ZONE)[0];
        int withFares = minutesByTransitWithFares(network, scene, FAR[0], FAR[1],
              EnumSet.of(WALK), EnumSet.of(WALK, ON_DEMAND), flatFare(), 10 * BUS_FARE, ZONE)[0];
        assertTrue(withFares <= 25, "Bus then egress ride with fares should reach the zone quickly, not in " + withFares);
        assertTrue(withFares >= 12, "The bus ride and wait alone take over 12 minutes, not " + withFares);
        assertTrue(Math.abs(withFares - withoutFares) <= 5, "With and without fares should give similar times, not "
              + withFares + " and " + withoutFares);
    }

    /// The fare limit still applies to the bus before an egress ride: if the bus fare is over the limit, the zone is
    /// out of reach.
    @Test
    void fareLimitStillAppliesBeforeFlexEgress () {
        Scene scene = new Scene();
        TransportNetwork network = feederEgressNetwork(scene);
        int overLimit = minutesByTransitWithFares(network, scene, FAR[0], FAR[1],
              EnumSet.of(WALK), EnumSet.of(WALK, ON_DEMAND), flatFare(), BUS_FARE / 2, ZONE)[0];
        assertEquals(Integer.MAX_VALUE, overLimit, "The bus fare is over the limit, so the zone should be unreached");
    }

}
