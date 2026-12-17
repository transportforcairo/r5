package com.conveyal.r5.analyst.fare;

import com.conveyal.gtfs.model.Fare;
import com.conveyal.gtfs.model.FareAttribute;
import com.conveyal.gtfs.model.FareRule;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator.FareIndex;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator.Ride;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests of how {@link GtfsFareRulesCalculator} prices sequences of rides with standard GTFS fare rules. Prices are in
 * currency units in the fares and in hundredths in the results.
 */
public class GtfsFareRulesCalculatorTest {

    private static final int UNLIMITED = FareAttribute.UNLIMITED_TRANSFERS;
    private static final int NO_LIMIT = 24 * 60 * 60 * 10;

    /**
     * A metro priced by its entry and exit stations, with unlimited transfers, as in TfC's Cairo metro feed: a journey
     * that changes lines pays one fare set by its first and last stations, not one fare per line.
     */
    @Test
    public void stationToStationFareCoversLineChanges () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "A", "B");
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "B2", "C");
        addFare(fares, "M_2", 15, UNLIMITED, 0, null, "A", "C");
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);

        List<Ride> rides = Arrays.asList(ride("L1", "NAT", "A", "B", 0, 600), ride("L2", "NAT", "B2", "C", 900, 1500));
        assertEquals(1500, calculator.priceRides(rides, index, NO_LIMIT).cumulativeFarePaid);
        // The first line on its own costs 10.
        assertEquals(1000, calculator.priceRides(rides.subList(0, 1), index, NO_LIMIT).cumulativeFarePaid);
    }

    /**
     * After the first metro ride the journey could still continue on the metro under the same fare, so its state
     * carries a transfer allowance that keeps it from being dominated by states that look cheaper. Allowances from
     * different fares are not comparable.
     */
    @Test
    public void extendableJourneysCarryAnAllowance () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "A", "B");
        addFare(fares, "BUS", 5, 0, 0, "R1", null, null);
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);

        FareBounds metro = calculator.priceRides(List.of(ride("L1", "NAT", "A", "B", 0, 600)), index, NO_LIMIT);
        assertTrue(metro.transferAllowance.value >= 1000);
        // A bus fare allows no transfers, so a bus journey has nothing to extend.
        FareBounds bus = calculator.priceRides(List.of(ride("R1", "CTA", "X", "Y", 0, 600)), index, NO_LIMIT);
        assertEquals(500, bus.cumulativeFarePaid);
        assertEquals(0, bus.transferAllowance.value);
        assertTrue(metro.transferAllowance.atLeastAsGoodForAllFutureRedemptions(bus.transferAllowance));
        assertFalse(bus.transferAllowance.atLeastAsGoodForAllFutureRedemptions(metro.transferAllowance));
    }

    /** A flat fare per route that allows no transfers is paid again on every ride. */
    @Test
    public void flatRouteFareIsPaidPerRide () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "BUS", 5, 0, 0, "R1", null, null);
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);
        List<Ride> rides = Arrays.asList(ride("R1", "CTA", "X", "Y", 0, 600), ride("R1", "CTA", "Y", "Z", 700, 1200));
        assertEquals(1000, calculator.priceRides(rides, index, NO_LIMIT).cumulativeFarePaid);
    }

    /** A fare allowing one transfer within an hour covers a second ride that starts within the hour, not a later one. */
    @Test
    public void transferDurationLimitsFreeTransfers () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "BUS", 5, 1, 3600, "R1", null, null);
        addFare(fares, "BUS", 5, 1, 3600, "R2", null, null);
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);

        List<Ride> soon = Arrays.asList(ride("R1", "CTA", "X", "Y", 0, 600), ride("R2", "CTA", "Y", "Z", 3000, 3600));
        assertEquals(500, calculator.priceRides(soon, index, NO_LIMIT).cumulativeFarePaid);
        List<Ride> late = Arrays.asList(ride("R1", "CTA", "X", "Y", 0, 600), ride("R2", "CTA", "Y", "Z", 4000, 4600));
        assertEquals(1000, calculator.priceRides(late, index, NO_LIMIT).cumulativeFarePaid);
        // A third ride is beyond the single transfer allowed.
        List<Ride> three = Arrays.asList(
                ride("R1", "CTA", "X", "Y", 0, 600),
                ride("R2", "CTA", "Y", "Z", 700, 1200),
                ride("R1", "CTA", "Z", "W", 1300, 1800)
        );
        assertEquals(1000, calculator.priceRides(three, index, NO_LIMIT).cumulativeFarePaid);
    }

    /** Rides that no fare covers pay their agency's default fare, then the overall default, then nothing. */
    @Test
    public void ridesWithoutFaresUseDefaults () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "A", "B");
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);
        List<Ride> busOnly = List.of(ride("MB1", "P_O_14", "X", "Y", 0, 600));

        assertEquals(0, calculator.priceRides(busOnly, index, NO_LIMIT).cumulativeFarePaid);
        calculator.defaultFare = 8.0;
        assertEquals(800, calculator.priceRides(busOnly, index, NO_LIMIT).cumulativeFarePaid);
        calculator.defaultFareByAgency.put("P_O_14", 7.5);
        assertEquals(750, calculator.priceRides(busOnly, index, NO_LIMIT).cumulativeFarePaid);
    }

    /**
     * A metro ride, a bus ride from another feed, then a metro ride: the two metro rides are not consecutive, so they
     * cannot share a fare and each is priced on its own. The metro's fares have no route rules but do not cover the
     * bus, which comes from another feed.
     */
    @Test
    public void onlyConsecutiveRidesShareAFare () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "A", "B");
        addFare(fares, "M_1", 10, UNLIMITED, 0, null, "C", "D");
        addFare(fares, "M_2", 15, UNLIMITED, 0, null, "A", "D");
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        calculator.defaultFare = 5.0;
        for (Fare fare : fares.values()) fare.fare_attribute.feed_id = "metro";
        FareIndex index = new FareIndex(fares, 100);
        List<Ride> rides = Arrays.asList(
                ride("L1", "NAT", "A", "B", 0, 600),
                ride("BUS", "CTA", "A", "D", 700, 1200),
                ride("L2", "NAT", "C", "D", 1300, 1800)
        );
        rides.forEach(r -> r.feedId = "metro");
        rides.get(1).feedId = "bus";
        assertEquals(2500, calculator.priceRides(rides, index, NO_LIMIT).cumulativeFarePaid);
    }

    /** A fare with contains_id rules covers only journeys that visit exactly those zones. */
    @Test
    public void containsRulesMatchTheZonesVisited () {
        Map<String, Fare> fares = new HashMap<>();
        Fare inner = fares.computeIfAbsent("INNER", Fare::new);
        inner.fare_attribute = attribute("INNER", 3, UNLIMITED, 0);
        for (String zone : new String[] {"A", "B"}) {
            FareRule rule = new FareRule();
            rule.fare_id = "INNER";
            rule.contains_id = zone;
            inner.fare_rules.add(rule);
        }
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        calculator.defaultFare = 9.0;
        FareIndex index = new FareIndex(fares, 100);

        Ride insideZones = ride("R1", "CTA", "A", "B", 0, 600);
        assertEquals(300, calculator.priceRides(List.of(insideZones), index, NO_LIMIT).cumulativeFarePaid);
        Ride leavesZones = ride("R1", "CTA", "A", "B", 0, 600);
        leavesZones.zonesVisited.add("C");
        assertEquals(900, calculator.priceRides(List.of(leavesZones), index, NO_LIMIT).cumulativeFarePaid);
    }

    /** Among the ways to split rides into fares, the cheapest is used. */
    @Test
    public void cheapestSplitIsUsed () {
        Map<String, Fare> fares = new HashMap<>();
        // A day ticket covering any number of rides on R1 or R2 costs 12; single rides cost 5.
        addFare(fares, "SINGLE", 5, 0, 0, "R1", null, null);
        addFare(fares, "SINGLE", 5, 0, 0, "R2", null, null);
        addFare(fares, "DAY", 12, UNLIMITED, 0, "R1", null, null);
        addFare(fares, "DAY", 12, UNLIMITED, 0, "R2", null, null);
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        FareIndex index = new FareIndex(fares, 100);
        List<Ride> two = Arrays.asList(ride("R1", "CTA", "X", "Y", 0, 600), ride("R2", "CTA", "Y", "Z", 700, 1200));
        assertEquals(1000, calculator.priceRides(two, index, NO_LIMIT).cumulativeFarePaid);
        List<Ride> three = Arrays.asList(
                ride("R1", "CTA", "X", "Y", 0, 600),
                ride("R2", "CTA", "Y", "Z", 700, 1200),
                ride("R1", "CTA", "Z", "W", 1300, 1800)
        );
        assertEquals(1200, calculator.priceRides(three, index, NO_LIMIT).cumulativeFarePaid);
    }

    /**
     * Fares match ids of any form, and ids that no fare names (or missing zones) match only blank fields. Ids are
     * matched by codes the fare index gives them, so this checks the codes behave as the ids themselves.
     */
    @Test
    public void idsOfAnyFormAndUnknownIdsMatchAsText () {
        Map<String, Fare> fares = new HashMap<>();
        addFare(fares, "Z", 7, UNLIMITED, 0, "Line 3", "م-12", "007");
        addFare(fares, "ANY_ORIGIN", 4, UNLIMITED, 0, "R-9", null, "X");
        GtfsFareRulesCalculator calculator = new GtfsFareRulesCalculator();
        calculator.defaultFare = 1.0;
        FareIndex index = new FareIndex(fares, 100);
        assertEquals(700, calculator.priceRides(List.of(ride("Line 3", "A", "م-12", "007", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
        // "7" is not "007", and a route or zone no fare names falls back to the default fare.
        assertEquals(100, calculator.priceRides(List.of(ride("Line 3", "A", "م-12", "7", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
        assertEquals(100, calculator.priceRides(List.of(ride("Line 4", "A", "م-12", "007", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
        // A blank origin matches a zone no fare names, and a stop without a zone.
        assertEquals(400, calculator.priceRides(List.of(ride("R-9", "A", "Q", "X", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
        assertEquals(400, calculator.priceRides(List.of(ride("R-9", "A", null, "X", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
        // A stop without a zone does not match a named origin.
        assertEquals(100, calculator.priceRides(List.of(ride("Line 3", "A", null, "007", 0, 600)), index, NO_LIMIT)
                .cumulativeFarePaid);
    }

    private static void addFare (
            Map<String, Fare> fares, String fareId, double price, int transfers, int transferDuration,
            String routeId, String origin, String destination
    ) {
        Fare fare = fares.computeIfAbsent(fareId, Fare::new);
        if (fare.fare_attribute == null) fare.fare_attribute = attribute(fareId, price, transfers, transferDuration);
        FareRule rule = new FareRule();
        rule.fare_id = fareId;
        rule.route_id = routeId;
        rule.origin_id = origin;
        rule.destination_id = destination;
        fare.fare_rules.add(rule);
    }

    private static FareAttribute attribute (String fareId, double price, int transfers, int transferDuration) {
        FareAttribute attribute = new FareAttribute();
        attribute.fare_id = fareId;
        attribute.price = price;
        attribute.currency_type = "EGP";
        attribute.transfers = transfers;
        attribute.transfer_duration = transferDuration;
        return attribute;
    }

    private static Ride ride (String routeId, String agencyId, String boardZone, String alightZone, int board, int alight) {
        Ride ride = new Ride();
        ride.routeId = routeId;
        ride.agencyId = agencyId;
        ride.boardZone = boardZone;
        ride.alightZone = alightZone;
        ride.zonesVisited = new HashSet<>(Arrays.asList(boardZone, alightZone));
        ride.boardTime = board;
        ride.alightTime = alight;
        return ride;
    }
}
