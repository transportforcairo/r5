package com.conveyal.r5.transit;

import com.conveyal.gtfs.GTFSFeed;
import com.conveyal.gtfs.model.Shape;
import com.conveyal.gtfs.model.Stop;
import com.conveyal.gtfs.model.Trip;
import gnu.trove.list.TIntList;
import gnu.trove.list.array.TIntArrayList;
import gnu.trove.set.TIntSet;
import gnu.trove.set.hash.TIntHashSet;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/// Builds the hop points of trip patterns with continuous stopping (GTFS continuous_pickup and continuous_drop_off).
///
/// Riders may board or alight anywhere along a continuous hop. R5 routes from stop to stop, so each continuous hop is
/// given hop points: places at most a set distance apart along the hop's shape (or along the straight line between its
/// stops when there is no usable shape). Each hop point is added to the transit layer as a stop, so it is linked to the
/// street network and gets transfers and egress tables exactly like a GTFS stop. Unlike a stop, it appears in no
/// pattern's stops array. Instead the pattern records which hop points lie on each hop and how far along the hop
/// (TripPattern.hopPointStops and hopPointFractions), and the routers board and alight there at times interpolated
/// between the scheduled stops.
///
/// Hop points are made from the feed's own continuous stopping fields at network build time. Patterns without
/// continuous stopping get none, so feeds without continuous stopping build exactly as before.
///
/// Where many patterns share a street, as informal routes often do, separate hop points for each pattern would add
/// hundreds of thousands of stops in a large city, each with its own street search and walking tables. So where a hop
/// point would fall within a merge distance of an existing stop or hop point of the same feed and fare zone, the
/// existing one is used instead, provided the pattern does not already use it. A rider then boards or alights at most
/// half the spacing plus the merge distance from the exact place.
public class ContinuousHopPoints {

    private static final Logger LOG = LoggerFactory.getLogger(ContinuousHopPoints.class);

    /// Default greatest distance between consecutive hop points (or between a stop and the nearest hop point).
    public static final double DEFAULT_SPACING_METERS = 50;

    /// A shape is not used for a hop if the hop along it is this many times longer than the straight line between its
    /// stops, which suggests that the stops were projected onto the wrong part of the shape.
    private static final double MAX_SHAPE_DETOUR_FACTOR = 3;

    private static final double METERS_PER_DEGREE_LATITUDE = 111_195;

    private static final GeometryFactory GEOMETRY_FACTORY = new GeometryFactory();

    /// Prefix of the IDs of hop points within their feed's scoped stop IDs.
    public static final String ID_PREFIX = "CONT";

    private ContinuousHopPoints () { }

    /// Add hop points for every continuous hop of the given patterns, which must all come from the given feed.
    /// @param exemplarTripForPattern a trip of each pattern, whose shape is used for the pattern's hop points
    /// @return the number of hop points added
    static int addHopPoints (
          TransitLayer transitLayer, GTFSFeed gtfs, Map<TripPattern, String> exemplarTripForPattern,
          double spacingMeters, double mergeMeters
    ) {
        int nHopPoints = 0;
        int nPatterns = 0;
        StopGrid grid = mergeMeters > 0 ? new StopGrid(transitLayer, gtfs.feedId, mergeMeters) : null;
        int stopsBefore = transitLayer.getStopCount();
        // Patterns share the hop points of patterns placed before them, so place them in a fixed order (by the ID of
        // their exemplar trip, which is unique to the pattern) to get the same network on every build.
        List<Map.Entry<TripPattern, String>> entries = new ArrayList<>(exemplarTripForPattern.entrySet());
        entries.sort(Map.Entry.comparingByValue());
        for (Map.Entry<TripPattern, String> entry : entries) {
            TripPattern pattern = entry.getKey();
            if (!pattern.hasContinuousStopping()) continue;
            Trip trip = gtfs.trips.get(entry.getValue());
            LineString shape = null;
            if (trip != null && trip.shape_id != null) {
                Shape gtfsShape = gtfs.getShape(trip.shape_id);
                if (gtfsShape != null) shape = gtfsShape.geometry;
            }
            nHopPoints += addHopPoints(transitLayer, gtfs.feedId, pattern, shape, spacingMeters, grid);
            nPatterns++;
        }
        int nAdded = transitLayer.getStopCount() - stopsBefore;
        if (nPatterns > 0) {
            LOG.info("Placed {} hop points on {} patterns with continuous stopping in feed {}: {} new stops, {} merged "
                  + "with an existing stop within {} m.", nHopPoints, nPatterns, gtfs.feedId, nAdded,
                  nHopPoints - nAdded, mergeMeters);
        }
        return nAdded;
    }

    /// Add hop points for the continuous hops of one pattern.
    /// @param shape the pattern's shape in WGS84 longitude and latitude, or null to use straight lines between stops
    static int addHopPoints (
          TransitLayer transitLayer, String feedId, TripPattern pattern, LineString shape, double spacingMeters
    ) {
        return addHopPoints(transitLayer, feedId, pattern, shape, spacingMeters, null);
    }

    /// As above, reusing existing stops found in the given grid (null for no merging), and adding new hop points to it.
    /// @return the number of hop points placed on the pattern, whether new or reused
    static int addHopPoints (
          TransitLayer transitLayer, String feedId, TripPattern pattern, LineString shape, double spacingMeters,
          StopGrid grid
    ) {
        int nHops = pattern.stops.length - 1;
        // Stops the pattern already uses: a hop point may not be one of them, as a pattern visits each place once.
        TIntSet usedByPattern = new TIntHashSet(pattern.stops);
        int[][] hopPointStops = new int[nHops][];
        double[][] hopPointFractions = new double[nHops][];
        int nAdded = 0;
        for (int hop = 0; hop < nHops; hop++) {
            if (!pattern.continuousPickupOnHop(hop) && !pattern.continuousDropOffOnHop(hop)) continue;
            Stop from = transitLayer.stopForIndex.get(pattern.stops[hop]);
            Stop to = transitLayer.stopForIndex.get(pattern.stops[hop + 1]);
            HopGeometry geometry = new HopGeometry(from, to, shape);
            int nPoints = (int) Math.ceil(geometry.lengthMeters / spacingMeters) - 1;
            if (nPoints <= 0) continue;
            int[] stops = new int[nPoints];
            double[] fractions = new double[nPoints];
            for (int k = 0; k < nPoints; k++) {
                double fraction = (k + 1) / (double) (nPoints + 1);
                Coordinate lonLat = geometry.pointAt(fraction);
                String id = String.join("_", ID_PREFIX, pattern.routeId.replace(':', '_'),
                      Integer.toString(pattern.originalId), Integer.toString(hop), Integer.toString(k));
                String name = String.format("Between %s and %s", from.stop_name, to.stop_name);
                // Zone-based fare calculators see a hop point as being in the fare zone of the nearer of its stops.
                String fareZone = transitLayer.fareZoneForStop.get(pattern.stops[fraction < 0.5 ? hop : hop + 1]);
                int stop = (grid == null) ? -1 : grid.nearest(lonLat.y, lonLat.x, fareZone, usedByPattern);
                if (stop < 0) {
                    stop = transitLayer.addHopPointStop(feedId, id, name, lonLat.y, lonLat.x, fareZone);
                    if (grid != null) grid.add(stop);
                }
                usedByPattern.add(stop);
                stops[k] = stop;
                fractions[k] = fraction;
            }
            hopPointStops[hop] = stops;
            hopPointFractions[hop] = fractions;
            nAdded += nPoints;
        }
        if (nAdded > 0) {
            pattern.hopPointStops = hopPointStops;
            pattern.hopPointFractions = hopPointFractions;
        }
        return nAdded;
    }

    /// The stops of one feed in square cells as wide as the merge distance, to find a stop that a hop point may reuse.
    static class StopGrid {

        private final TransitLayer transitLayer;
        private final double mergeMeters;
        private final double metersPerDegreeLongitude;
        private final Map<Long, TIntList> stopsInCell = new HashMap<>();

        StopGrid (TransitLayer transitLayer, String feedId, double mergeMeters) {
            this.transitLayer = transitLayer;
            this.mergeMeters = mergeMeters;
            double latSum = 0;
            int n = 0;
            String prefix = feedId + ":";
            TIntList feedStops = new TIntArrayList();
            for (int s = 0; s < transitLayer.getStopCount(); s++) {
                if (!transitLayer.stopIdForIndex.get(s).startsWith(prefix)) continue;
                feedStops.add(s);
                latSum += transitLayer.stopForIndex.get(s).stop_lat;
                n++;
            }
            double centerLat = n == 0 ? 0 : latSum / n;
            metersPerDegreeLongitude = METERS_PER_DEGREE_LATITUDE * Math.cos(Math.toRadians(centerLat));
            feedStops.forEach(s -> {
                add(s);
                return true;
            });
        }

        void add (int stop) {
            Stop s = transitLayer.stopForIndex.get(stop);
            stopsInCell.computeIfAbsent(cell(cellX(s.stop_lon), cellY(s.stop_lat)), c -> new TIntArrayList()).add(stop);
        }

        /// @return the nearest stop within the merge distance in the given fare zone and not excluded, or -1 if none
        int nearest (double lat, double lon, String fareZone, TIntSet excluded) {
            long cx = cellX(lon);
            long cy = cellY(lat);
            int best = -1;
            double bestDistance = mergeMeters;
            for (long dx = -1; dx <= 1; dx++) {
                for (long dy = -1; dy <= 1; dy++) {
                    TIntList candidates = stopsInCell.get(cell(cx + dx, cy + dy));
                    if (candidates == null) continue;
                    for (int i = 0; i < candidates.size(); i++) {
                        int stop = candidates.get(i);
                        if (excluded.contains(stop)) continue;
                        if (!Objects.equals(fareZone, transitLayer.fareZoneForStop.get(stop))) continue;
                        Stop s = transitLayer.stopForIndex.get(stop);
                        double distance = Math.hypot((s.stop_lon - lon) * metersPerDegreeLongitude,
                              (s.stop_lat - lat) * METERS_PER_DEGREE_LATITUDE);
                        if (distance <= bestDistance) {
                            bestDistance = distance;
                            best = stop;
                        }
                    }
                }
            }
            return best;
        }

        private long cellX (double lon) {
            return (long) Math.floor(lon * metersPerDegreeLongitude / mergeMeters);
        }

        private long cellY (double lat) {
            return (long) Math.floor(lat * METERS_PER_DEGREE_LATITUDE / mergeMeters);
        }

        private static long cell (long x, long y) {
            return (x << 32) ^ (y & 0xFFFFFFFFL);
        }
    }

    /// The line followed by a vehicle on one hop, in a local metric projection, with its length.
    static class HopGeometry {

        private final double originLat;
        private final double metersPerDegreeLongitude;
        private final LengthIndexedLine line;
        private final double startIndex;
        final double lengthMeters;

        HopGeometry (Stop from, Stop to, LineString shape) {
            originLat = from.stop_lat;
            metersPerDegreeLongitude = METERS_PER_DEGREE_LATITUDE * Math.cos(Math.toRadians(originLat));
            Coordinate fromXY = project(from.stop_lon, from.stop_lat);
            Coordinate toXY = project(to.stop_lon, to.stop_lat);
            double straightLength = fromXY.distance(toXY);
            LengthIndexedLine alongShape = null;
            double shapeStart = 0;
            double shapeEnd = 0;
            if (shape != null && shape.getNumPoints() >= 2) {
                Coordinate[] lonLats = shape.getCoordinates();
                Coordinate[] xys = new Coordinate[lonLats.length];
                for (int i = 0; i < lonLats.length; i++) xys[i] = project(lonLats[i].x, lonLats[i].y);
                LengthIndexedLine candidate = new LengthIndexedLine(GEOMETRY_FACTORY.createLineString(xys));
                shapeStart = candidate.project(fromXY);
                shapeEnd = candidate.indexOfAfter(toXY, shapeStart);
                double shapeLength = shapeEnd - shapeStart;
                if (shapeLength > 0 && shapeLength <= MAX_SHAPE_DETOUR_FACTOR * Math.max(straightLength, 1)) {
                    alongShape = candidate;
                }
            }
            if (alongShape != null) {
                line = alongShape;
                startIndex = shapeStart;
                lengthMeters = shapeEnd - shapeStart;
            } else {
                line = new LengthIndexedLine(GEOMETRY_FACTORY.createLineString(new Coordinate[] {fromXY, toXY}));
                startIndex = 0;
                lengthMeters = straightLength;
            }
        }

        /// @return the WGS84 longitude (x) and latitude (y) of the point at the given fraction of the hop's length
        Coordinate pointAt (double fraction) {
            Coordinate xy = line.extractPoint(startIndex + fraction * lengthMeters);
            return new Coordinate(xy.x / metersPerDegreeLongitude, xy.y / METERS_PER_DEGREE_LATITUDE + originLat);
        }

        private Coordinate project (double lon, double lat) {
            return new Coordinate(lon * metersPerDegreeLongitude, (lat - originLat) * METERS_PER_DEGREE_LATITUDE);
        }
    }

}
