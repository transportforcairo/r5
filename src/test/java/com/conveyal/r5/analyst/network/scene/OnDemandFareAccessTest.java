package com.conveyal.r5.analyst.network.scene;

import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static com.conveyal.r5.analyst.network.scene.OnDemandTransitTest.feederTransitNetwork;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.minutesByTransit;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.minutesByTransitWithFares;
import static com.conveyal.r5.api.util.LegMode.ON_DEMAND;
import static com.conveyal.r5.api.util.LegMode.WALK;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests of on-demand access to scheduled transit when routing with fares, which uses the McRAPTOR router instead of
/// the time-only one. The scene is the one in OnDemandTransitTest: a flex service from a zone to a hub, and a bus
/// every ten minutes from the hub to a far junction, taking ten minutes. Times are medians in whole minutes.
public class OnDemandFareAccessTest {

    private static final double[] ZONE = {500, 20};

    private static final double[] FAR = {12500, 20};

    /// The price of one bus ride.
    private static final int BUS_FARE = 100;

    private static SimpleInRoutingFareCalculator flatFare () {
        SimpleInRoutingFareCalculator calculator = new SimpleInRoutingFareCalculator();
        calculator.fare = BUS_FARE;
        return calculator;
    }

    /// With fares, a flex ride to the bus should be as useful as without fares: the router must start from the same
    /// access times, including those reached with on-demand services.
    @Test
    void flexRideThenTransitWithFares () {
        Scene scene = new Scene();
        TransportNetwork network = feederTransitNetwork(scene);
        int withoutFares = minutesByTransit(network, scene, ZONE[0], ZONE[1], EnumSet.of(WALK, ON_DEMAND), FAR)[0];
        int withFares = minutesByTransitWithFares(
              network, scene, ZONE[0], ZONE[1], EnumSet.of(WALK, ON_DEMAND), flatFare(), 10 * BUS_FARE, FAR)[0];
        assertTrue(withoutFares <= 25, "Flex then bus without fares should take under 25 minutes, not " + withoutFares);
        assertTrue(withFares <= 25, "Flex then bus with fares should take under 25 minutes, not " + withFares);
        assertTrue(withFares >= 12, "The bus ride and wait alone take over 12 minutes, not " + withFares);
    }

    /// The fare limit still applies to trips that begin with an on-demand ride: if the bus fare is over the limit, the
    /// far junction cannot be reached (it is beyond walking range and the hour-long cutoff).
    @Test
    void fareLimitStillAppliesAfterFlexRide () {
        Scene scene = new Scene();
        TransportNetwork network = feederTransitNetwork(scene);
        int overLimit = minutesByTransitWithFares(
              network, scene, ZONE[0], ZONE[1], EnumSet.of(WALK, ON_DEMAND), flatFare(), BUS_FARE / 2, FAR)[0];
        assertTrue(overLimit > 60, "The bus fare is over the limit, so the far junction should be unreached, not "
              + overLimit + " minutes");
    }

    /// Walking to the bus with fares gives a trip of the same kind as without fares: over 35 minutes but within the
    /// hour.
    @Test
    void walkThenTransitWithFares () {
        Scene scene = new Scene();
        TransportNetwork network = feederTransitNetwork(scene);
        int withFares = minutesByTransitWithFares(
              network, scene, ZONE[0], ZONE[1], EnumSet.of(WALK), flatFare(), 10 * BUS_FARE, FAR)[0];
        assertTrue(withFares >= 35, "Walking to the bus then riding should take over 35 minutes, not " + withFares);
        assertTrue(withFares <= 60, "Walking to the bus then riding should take under an hour, not " + withFares);
    }
}
