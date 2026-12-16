package com.conveyal.r5.transit;

import com.conveyal.gtfs.model.Entity;
import com.conveyal.gtfs.model.Route;
import com.conveyal.gtfs.model.StopTime;
import com.conveyal.r5.common.GeometryUtils;
import com.conveyal.r5.streets.VertexStore;
import gnu.trove.list.TIntList;
import gnu.trove.map.TObjectIntMap;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.linearref.LinearLocation;
import org.locationtech.jts.linearref.LocationIndexedLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * All the Trips on the same Route that have the same sequence of stops, with the same pickup/dropoff options.
 * This is like a Transmodel JourneyPattern.
 */
public class TripPattern implements Serializable, Cloneable {

    private static Logger LOG = LoggerFactory.getLogger(TripPattern.class);

    /**
     * This is the ID of this trip pattern _in the original transport network_. This is important because if it were the
     * ID in this transport network the ID would depend on the order of application of scenarios, and because this ID is
     * used to map results back to the original network.
     * TODO This concept of an "original" transport network may be obsolete, this field doesn't seem to be used anywhere.
     *      These are set to sequential integers: the index of the pattern in the TransitLayer's list of patterns.
     */
    public int originalId;

    public String routeId;
    public int directionId = Integer.MIN_VALUE;
    public int[] stops;
    // Could be compacted into 2 bits each or a bunch of flags, but is it even worth it?
    public PickDropType[] pickups;
    public PickDropType[] dropoffs;
    public BitSet wheelchairAccessible; // One bit per stop

    /**
     * One bit per hop: bit h is set if riders may board anywhere along the hop from stop position h to h + 1 (GTFS
     * continuous_pickup 0, 2 or 3, after applying the route's default). Like pickups, codes 2 and 3 count as allowed.
     * Null if no hop of this pattern allows continuous pick-up, which is the case for most feeds.
     */
    public BitSet continuousPickupHops;

    /** As continuousPickupHops, for alighting anywhere along a hop (GTFS continuous_drop_off). */
    public BitSet continuousDropOffHops;

    /**
     * Hop points: places along continuous hops where riders may board or alight between the scheduled stops. Element h
     * holds the transit layer stop indexes of the hop points on the hop from stop position h to h + 1, in order along
     * the hop, or is null if that hop has none. Hop points are stops in the transit layer (so they are linked to the
     * street network, have transfers and egress tables like any stop) but appear in no pattern's stops array.
     * Null if this pattern has no hop points. See ContinuousHopPoints.
     */
    public int[][] hopPointStops;

    /**
     * Parallel to hopPointStops: the fraction (0 to 1, exclusive) of the distance along the hop at which each hop
     * point lies. Times at hop points are interpolated linearly between the scheduled departure from the hop's first
     * stop and the arrival at its second stop, by this fraction.
     */
    public double[][] hopPointFractions;

    /** TripSchedules for all trips in this pattern, sorted in ascending order by time of departure from first stop. */
    public List<TripSchedule> tripSchedules = new ArrayList<>();

    /** GTFS shape for this pattern. Should be left null in non-customer-facing applications */
    public LineString shape;

    /** What segment each stop is in */
    public int[] stopShapeSegment;

    /** How far along that segment it is */
    public float[] stopShapeFraction;

    /** does this trip pattern have any frequency trips */
    public boolean hasFrequencies;

    /** does this trip pattern have any scheduled trips */
    public boolean hasSchedules;

    // This set includes the numeric codes for all services on which at least one trip in this pattern is active.
    public BitSet servicesActive = new BitSet();

    /**
     * The index of this TripPatterns's route in the TransitLayer, or -1 if not yet loaded.
     * Do we really want/need this redundant representation of routeId?
     */
    public int routeIndex = -1;

    /**
     * Create a TripPattern based only on a list of internal integer stop IDs.
     * This is used when creating brand new patterns in scenario modifications, rather than from GTFS.
     * Pick up and drop off will be allowed at all stops.
     */
    public TripPattern (TIntList intStopIds) {
        stops = intStopIds.toArray(); // Copy.
        int nStops = stops.length;
        pickups = new PickDropType[nStops];
        dropoffs = new PickDropType[nStops];
        wheelchairAccessible = new BitSet(nStops);
        for (int s = 0; s < nStops; s++) {
            pickups[s] = PickDropType.SCHEDULED;
            dropoffs[s] = PickDropType.SCHEDULED;
            wheelchairAccessible.set(s);
        }
        routeId = "SCENARIO_MODIFICATION";
    }

    /**
     * Create a TripPattern from the stop times of one of its trips.
     * @param route the GTFS route, which supplies default continuous pick-up and drop-off values for every hop.
     *              If null, only the stop times' own values are used.
     */
    public TripPattern(String routeId, Route route, Iterable<StopTime> stopTimes,
                       TObjectIntMap<String> indexForUnscopedStopId) {
        List<StopTime> stopTimeList = StreamSupport.stream(stopTimes.spliterator(), false).collect(Collectors.toList());
        int nStops = stopTimeList.size();
        stops = new int[nStops];
        pickups = new PickDropType[nStops];
        dropoffs = new PickDropType[nStops];
        wheelchairAccessible = new BitSet(nStops);
        int routeContinuousPickup = (route == null) ? Entity.INT_MISSING : route.continuousPickup();
        int routeContinuousDropOff = (route == null) ? Entity.INT_MISSING : route.continuousDropOff();
        BitSet pickupHops = new BitSet();
        BitSet dropOffHops = new BitSet();
        for (int s = 0; s < nStops; s++) {
            StopTime st = stopTimeList.get(s);
            stops[s] = indexForUnscopedStopId.get(st.stop_id);
            pickups[s] = PickDropType.forGtfsCode(st.pickup_type);
            dropoffs[s] = PickDropType.forGtfsCode(st.drop_off_type);
            // The values on a stop time apply to the hop towards the next stop, so the last stop has no hop.
            if (s < nStops - 1) {
                if (allowsContinuousStopping(StopTime.continuousStopping(st.continuousPickup(), routeContinuousPickup))) {
                    pickupHops.set(s);
                }
                if (allowsContinuousStopping(StopTime.continuousStopping(st.continuousDropOff(), routeContinuousDropOff))) {
                    dropOffHops.set(s);
                }
            }
        }
        continuousPickupHops = pickupHops.isEmpty() ? null : pickupHops;
        continuousDropOffHops = dropOffHops.isEmpty() ? null : dropOffHops;
        this.routeId = routeId;
    }

    /** GTFS continuous stopping codes 0, 2 and 3 allow stopping along the hop; only 1 forbids it. */
    private static boolean allowsContinuousStopping (int gtfsCode) {
        return gtfsCode != StopTime.NO_CONTINUOUS_STOPPING;
    }

    /** @return true if riders may board or alight anywhere along at least one hop of this pattern. */
    /** @return the stop indexes of the hop points on the hop from stop position hop to hop + 1, or null if none. */
    public int[] hopPointsOnHop (int hop) {
        return (hopPointStops == null) ? null : hopPointStops[hop];
    }

    /** @return whether riders may board at the hop points on the hop from stop position hop to hop + 1. */
    public boolean continuousPickupOnHop (int hop) {
        return continuousPickupHops != null && continuousPickupHops.get(hop);
    }

    /** @return whether riders may alight at the hop points on the hop from stop position hop to hop + 1. */
    public boolean continuousDropOffOnHop (int hop) {
        return continuousDropOffHops != null && continuousDropOffHops.get(hop);
    }

    /**
     * Interpolate a time at a hop point, linearly by distance between the departure from the hop's first stop and the
     * arrival at its second stop. Works for clock times and for the relative times of frequency trips alike.
     */
    public static int timeAtHopPoint (int departureFromFirstStop, int arrivalAtSecondStop, double fraction) {
        return departureFromFirstStop + (int) Math.round(fraction * (arrivalAtSecondStop - departureFromFirstStop));
    }

    public boolean hasContinuousStopping () {
        return continuousPickupHops != null || continuousDropOffHops != null;
    }

    public void addTrip (TripSchedule tripSchedule) {
        tripSchedules.add(tripSchedule);
        hasFrequencies = hasFrequencies || tripSchedule.headwaySeconds != null;
        hasSchedules = hasSchedules || tripSchedule.headwaySeconds == null;
        servicesActive.set(tripSchedule.serviceCode);
    }

    public void setOrVerifyDirection (int directionId) {
        if (this.directionId != directionId) {
            if (this.directionId == Integer.MIN_VALUE) {
                this.directionId = directionId;
                LOG.debug("Pattern has route_id {} and direction_id {}", routeId, directionId);
            } else {
                LOG.warn("Trips with different direction IDs are in the same pattern.");
            }
        }
    }

    // Simply write "graph builder annotations" to a log file alongside the graphs.
    // function in gtfs-lib getOrderedStopTimes(string tripId)
    // Test GTFS loading on NL large data set.

    /**
     * Linear search.
     * @return null if no departure is possible.
     * FIXME this is unused. And is active true by definition (this.servicesActive is a BitSet with serviceCode set for
     * every one of this.tripSchedules)?
     */
    TripSchedule findNextDeparture (int time, int stopOffset) {
        TripSchedule bestSchedule = null;
        int bestTime = Integer.MAX_VALUE;
        for (TripSchedule schedule : tripSchedules) {
            boolean active = servicesActive.get(schedule.serviceCode);
            // LOG.info("Trip with service {} active: {}.", schedule.serviceCode, active);
            if (active) {
                int departureTime = schedule.departures[stopOffset];
                if (departureTime > time && departureTime < bestTime) {
                    bestTime = departureTime;
                    bestSchedule = schedule;
                }
            }
        }
        return bestSchedule;
    }

    public TripPattern clone() {
        try {
            return (TripPattern) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String toString() {
        return "TripPattern on route " + routeId + " with stops " + Arrays.toString(stops);
    }

    public String toStringDetailed (TransitLayer transitLayer) {
        StringBuilder sb = new StringBuilder();
        sb.append("TripPattern on route ");
        sb.append(routeId);
        sb.append(" with stops ");
        for (int s : stops) {
            sb.append(transitLayer.stopIdForIndex.get(s));
            sb.append(" (");
            sb.append(s);
            sb.append(") ");
        }
        return sb.toString();
    }

    /** @return true when none of the supplied tripIds are on this pattern. */
    public boolean containsNoTrips(Set<String> tripIds) {
        return this.tripSchedules.stream().noneMatch(ts -> tripIds.contains(ts.tripId));
    }

    /**
     * @param transitLayer to allow lookup of stop locations when the tripPattern has no shape.
     * @return one geometry for the path the vehicle takes after each stop, except the last one.
     */
    public List<LineString> getHopGeometries(TransitLayer transitLayer) {
        List<LineString> geometries = new ArrayList<>();
        if (shape != null) {
            // This pattern has a shape. Using the segment indexes and segment fractions that were recorded for each
            // stop when the R5 network was built, split that shape up into segments between each pair of stops.
            LocationIndexedLine unprojectedLine = new LocationIndexedLine(shape);
            for (int stopPos = 0; stopPos < stops.length - 1; stopPos++) {
                LinearLocation fromLocation =
                        new LinearLocation(stopShapeSegment[stopPos], stopShapeFraction[stopPos]);
                LinearLocation toLocation =
                        new LinearLocation(stopShapeSegment[stopPos + 1], stopShapeFraction[stopPos + 1]);
                geometries.add((LineString)unprojectedLine.extractLine(fromLocation, toLocation));
            }
        } else {
            // This pattern does not have a shape, but Transitive expects geometries. Use straight lines between stops.
            Coordinate previousCoordinate = null;
            VertexStore.Vertex v = transitLayer.parentNetwork.streetLayer.vertexStore.getCursor();
            for (int stopIndex : stops) {
                int vertexIndex = transitLayer.streetVertexForStop.get(stopIndex);
                // Unlinked stops don't have coordinates. See comment in stop conversion method.
                // A better stopgap might be to reuse the previous coordinate.
                // TODO We should really just make sure we have coordinates for all stops, then pass the stops list into getStopRefs.
                if (vertexIndex < 0) vertexIndex = 0;
                v.seek(vertexIndex);
                Coordinate currentCoordinate = new Coordinate(v.getLon(), v.getLat());
                if (previousCoordinate != null) {
                    geometries.add(GeometryUtils.geometryFactory.createLineString(
                            new Coordinate[] { previousCoordinate, currentCoordinate }));
                }
                previousCoordinate = currentCoordinate;
            }
        }
        if (geometries.size() != stops.length - 1) {
            throw new AssertionError("This function should always generate one less geometry than there are stops.");
        }
        return geometries;
    }
}
