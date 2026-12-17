package com.conveyal.r5.profile;

import com.conveyal.gtfs.GTFSFeed;
import com.conveyal.gtfs.model.Frequency;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.analyst.network.GridGtfsGenerator;
import com.conveyal.r5.analyst.network.GridLayout;
import com.conveyal.r5.analyst.network.GridOsmGenerator;
import com.conveyal.r5.analyst.network.GridRoute;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;
import org.mapdb.Fun;

import java.util.stream.Stream;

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

    /**
     * A pattern with both scheduled trips (every 30 minutes) and a frequency-based trip (every 5 minutes in the
     * morning peak). The fare router used to reject such patterns; it should board whichever departs first, so its
     * median travel time should be close to that of the time-only router and well below a 30-minute headway's.
     */
    @Test
    public void boardsPatternsMixingScheduledAndFrequencyTrips () {
        GridLayout gridLayout = new GridLayout(SIMPSON_DESERT_CORNER, 100);
        gridLayout.addHorizontalRoute(20, 30);
        GTFSFeed gtfs = new GridGtfsGenerator(gridLayout).generate();
        // Make one of the scheduled trips frequency-based, keeping it in the same pattern as the others.
        String tripId = gtfs.trips.keySet().stream().filter(id -> id.endsWith(":0")).sorted().findFirst().get();
        Frequency frequency = new Frequency();
        frequency.start_time = 7 * 60 * 60;
        frequency.end_time = 9 * 60 * 60;
        frequency.headway_secs = 5 * 60;
        gtfs.frequencies.add(new Fun.Tuple2<>(tripId, frequency));
        TransportNetwork network = TransportNetwork.build(
                null, new GridOsmGenerator(gridLayout).generate(), Stream.of(gtfs), true
        );
        assertTrue(network.transitLayer.tripPatterns.stream().anyMatch(p -> p.hasFrequencies && p.hasSchedules));

        int timeOnly = medianMinutes(network, task(gridLayout));
        RegionalTask withFares = task(gridLayout);
        SimpleInRoutingFareCalculator calculator = new SimpleInRoutingFareCalculator();
        calculator.fare = 100;
        withFares.inRoutingFareCalculator = calculator;
        withFares.maxFare = 1000;
        int fareRouter = medianMinutes(network, withFares);

        // A 20-minute ride after a wait of up to 5 minutes plus boarding slack.
        assertTrue(timeOnly >= 20 && timeOnly <= 28, "time-only median " + timeOnly);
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
