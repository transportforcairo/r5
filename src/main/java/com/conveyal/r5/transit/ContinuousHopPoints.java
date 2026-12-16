package com.conveyal.r5.transit;

import com.conveyal.gtfs.GTFSFeed;
import com.conveyal.gtfs.model.Shape;
import com.conveyal.gtfs.model.Stop;
import com.conveyal.gtfs.model.Trip;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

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
          TransitLayer transitLayer, GTFSFeed gtfs, Map<TripPattern, String> exemplarTripForPattern, double spacingMeters
    ) {
        int nHopPoints = 0;
        int nPatterns = 0;
        for (Map.Entry<TripPattern, String> entry : exemplarTripForPattern.entrySet()) {
            TripPattern pattern = entry.getKey();
            if (!pattern.hasContinuousStopping()) continue;
            Trip trip = gtfs.trips.get(entry.getValue());
            LineString shape = null;
            if (trip != null && trip.shape_id != null) {
                Shape gtfsShape = gtfs.getShape(trip.shape_id);
                if (gtfsShape != null) shape = gtfsShape.geometry;
            }
            nHopPoints += addHopPoints(transitLayer, gtfs.feedId, pattern, shape, spacingMeters);
            nPatterns++;
        }
        if (nPatterns > 0) {
            LOG.info("Added {} hop points on {} patterns with continuous stopping in feed {}.",
                  nHopPoints, nPatterns, gtfs.feedId);
        }
        return nHopPoints;
    }

    /// Add hop points for the continuous hops of one pattern.
    /// @param shape the pattern's shape in WGS84 longitude and latitude, or null to use straight lines between stops
    static int addHopPoints (
          TransitLayer transitLayer, String feedId, TripPattern pattern, LineString shape, double spacingMeters
    ) {
        int nHops = pattern.stops.length - 1;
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
                stops[k] = transitLayer.addHopPointStop(feedId, id, name, lonLat.y, lonLat.x, fareZone);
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
