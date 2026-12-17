package com.conveyal.r5.profile;

import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.analyst.network.GridRoute;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;

import static com.conveyal.r5.analyst.network.SimpsonDesertTests.SIMPSON_DESERT_CORNER;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests of how the fare router boards frequency-based trips.
 */
public class McRaptorFrequencyBoardingTest {

    /**
     * A frequency-based trip with more than one frequency entry (here 05:00-10:00 and 10:00-22:00, every 10 minutes).
     * Leaving in the morning peak, the fare router must board the next vehicle of the morning entry, not a vehicle of
     * the last entry that departs in the evening. Its median travel time should therefore be close to that of the
     * time-only router.
     */
    @Test
    public void boardsTheNextVehicleWhenATripHasSeveralFrequencyEntries () {
        GridLayout gridLayout = new GridLayout(SIMPSON_DESERT_CORNER, 100);
        gridLayout.addHorizontalFrequencyRoute(20, 10).addTimetable(GridRoute.Services.WEEKDAY, 10, 22, 10);
        TransportNetwork network = gridLayout.generateNetwork();

        int timeOnly = medianMinutes(network, task(gridLayout));

        RegionalTask withFares = task(gridLayout);
        SimpleInRoutingFareCalculator calculator = new SimpleInRoutingFareCalculator();
        calculator.fare = 100;
        withFares.inRoutingFareCalculator = calculator;
        withFares.maxFare = 1000;
        int fareRouter = medianMinutes(network, withFares);

        // 40 blocks at 30 seconds each is a 20-minute ride, after a wait of up to 10 minutes plus boarding slack.
        assertTrue(timeOnly >= 20 && timeOnly <= 32, "time-only median " + timeOnly);
        assertTrue(Math.abs(fareRouter - timeOnly) <= 3, "fare router median " + fareRouter + " vs " + timeOnly);
    }

    private static RegionalTask task (GridLayout gridLayout) {
        return gridLayout.newTaskBuilder()
                .weekdayMorningPeak()
                .setOrigin(20, 20)
                .singleFreeformDestination(60, 20)
                .monteCarloDraws(20)
                .buildRegional();
    }

    /** The median travel time in minutes to the only destination. */
    private static int medianMinutes (TransportNetwork network, RegionalTask task) {
        int[] percentiles = new TravelTimeComputer(task, network).computeTravelTimes().travelTimes.getTarget(0);
        return percentiles[percentiles.length / 2];
    }
}
