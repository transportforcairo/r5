package com.conveyal.gtfs.continuous;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.WebMercatorExtents;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.analyst.fare.FareBounds;
import com.conveyal.r5.analyst.fare.InRoutingFareCalculator;
import com.conveyal.r5.analyst.fare.SimpleInRoutingFareCalculator;
import com.conveyal.r5.analyst.network.TestPointSetCache;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.api.util.TransitModes;
import com.conveyal.r5.profile.McRaptorSuboptimalPathProfileRouter;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.conveyal.r5.analyst.WebMercatorExtents.DEFAULT_ZOOM;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/// Routing with native continuous stopping (hop points) in the time-only router, on the small feed in
/// src/test/resources/gtfs/continuous/basic: one route A-B-C-D along a straight street where trips T1 (08:00 from A)
/// and T2 (08:20) allow boarding and alighting anywhere between B and C.
///
/// The same journeys are routed on three networks built from the same streets: the feed itself (native continuous
/// stopping), its virtual-stop copy with ordinary stops every 50 m along the continuous hop (the baseline that native
/// results must match), and a copy without continuous stopping. Times are median travel times in whole minutes.
public class ContinuousRoutingTest {

    private static final String BASIC_FEED = "gtfs/continuous/basic";
    private static final String COLUMBUS_OSM_RESOURCE = "/com/conveyal/r5/analyst/scenario/columbus.osm.pbf";

    /// The street of the route runs east-west along this latitude; journeys start and end a little to the north.
    private static final double ROUTE_LAT = 39.98;
    private static final double OFFSET_LAT = 0.0003;

    private static final double LON_A = -83.02;
    private static final double LON_B = -83.015;
    private static final double LON_C = -83.005;

    private static final int FROM_TIME = 7 * 3600 + 55 * 60;
    private static final int TO_TIME = 8 * 3600 + 5 * 60;

    private static Path tempDir;
    private static TransportNetwork nativeNetwork;
    private static TransportNetwork virtualNetwork;
    private static TransportNetwork plainNetwork;
    /// Feeds whose hail-and-ride the next searches ignore (ProfileRequest.continuousStoppingOffForFeeds).
    private static Set<String> switchedOff;

    @BeforeAll
    static void buildNetworks () throws Exception {
        tempDir = Files.createTempDirectory("continuous-routing-test");
        Path source = resourceDir(BASIC_FEED);
        nativeNetwork = buildNetwork(zipDirectory(source, "native.zip"));
        Path virtualDir = tempDir.resolve("virtual");
        VirtualStopFeed.write(source, virtualDir, 50);
        virtualNetwork = buildNetwork(zipDirectory(virtualDir, "virtual.zip"));
        // A spacing longer than any hop gives a copy with no virtual stops and no continuous stopping.
        Path plainDir = tempDir.resolve("plain");
        VirtualStopFeed.write(source, plainDir, 100_000);
        plainNetwork = buildNetwork(zipDirectory(plainDir, "plain.zip"));
    }

    @AfterAll
    static void cleanUp () {
        // Best effort: on Windows some files stay locked until garbage collection.
        try (Stream<Path> paths = Files.walk(tempDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException e) {
            // ignore
        }
    }

    /// Destinations along the whole route, every 0.001 degrees of longitude (about 85 m).
    private static double[][] corridorDestinations () {
        List<double[]> points = new ArrayList<>();
        for (double lon = -83.024; lon <= -82.996; lon += 0.001) {
            points.add(new double[] {lon, ROUTE_LAT + OFFSET_LAT});
        }
        return points.toArray(new double[0][]);
    }

    /// From several origins, native continuous stopping never gives longer travel times than the copy without it, and
    /// matches the virtual-stop baseline to within a minute everywhere.
    @Test
    void nativeMatchesVirtualStopsAndNeverLosesToPlainFeed () {
        double[][] destinations = corridorDestinations();
        double[] originLons = {LON_A, (LON_B + LON_C) / 2, LON_B - 0.0005, LON_C - 0.002};
        for (double originLon : originLons) {
            int[] nativeTimes = minutes(nativeNetwork, originLon, destinations);
            int[] virtualTimes = minutes(virtualNetwork, originLon, destinations);
            int[] plainTimes = minutes(plainNetwork, originLon, destinations);
            for (int d = 0; d < destinations.length; d++) {
                String where = String.format("from lon %.4f to lon %.4f", originLon, destinations[d][0]);
                assertTrue(nativeTimes[d] <= plainTimes[d],
                      "Native " + nativeTimes[d] + " should not exceed plain " + plainTimes[d] + " " + where);
                assertTrue(Math.abs(nativeTimes[d] - virtualTimes[d]) <= 1,
                      "Native " + nativeTimes[d] + " should match virtual stops " + virtualTimes[d] + " " + where);
            }
        }
    }

    /// Switched off for a search, hail-and-ride is ignored: the network with hop points then gives exactly the travel
    /// times of the plain copy without continuous stopping, with and without fares, and switching off another feed
    /// changes nothing. So one network can answer with and without hail-and-ride.
    @Test
    void switchedOffPerSearchMatchesThePlainFeed () {
        String feedId = nativeNetwork.transitLayer.feedChecksums.keySet().iterator().next();
        double[][] destinations = corridorDestinations();
        double[] originLons = {LON_A, (LON_B + LON_C) / 2, LON_B - 0.0005, LON_C - 0.002};
        try {
            for (double originLon : originLons) {
                int[] plainTimes = minutes(plainNetwork, originLon, destinations);
                switchedOff = Set.of("another-feed");
                int[] stillOn = minutes(nativeNetwork, originLon, destinations);
                switchedOff = Set.of(feedId);
                int[] offTimes = minutes(nativeNetwork, originLon, destinations);
                switchedOff = null;
                int[] onTimes = minutes(nativeNetwork, originLon, destinations);
                assertArrayEquals(plainTimes, offTimes, "switched off, from lon " + originLon);
                assertArrayEquals(onTimes, stillOn, "another feed switched off, from lon " + originLon);
            }
            int fromTime = 7 * 3600 + 55 * 60;
            double[][] midHop = {{(LON_B + LON_C) / 2, ROUTE_LAT + OFFSET_LAT}};
            int plainFare = minutes(plainNetwork, LON_A, fromTime, fromTime + 60, 10,
                  new RecordingFareCalculator(100), 1000, midHop)[0];
            switchedOff = Set.of(feedId);
            RecordingFareCalculator offFares = new RecordingFareCalculator(100);
            int offFare = minutes(nativeNetwork, LON_A, fromTime, fromTime + 60, 10, offFares, 1000, midHop)[0];
            assertEquals(plainFare, offFare, "the fare router, switched off");
            assertFalse(offFares.alightedMidHop || offFares.boardedMidHop, "no ride may use a hop point");
        } finally {
            switchedOff = null;
        }
    }

    /// Riding from stop A, a rider can alight in the middle of the continuous hop instead of at B or C and walking on
    /// 400 m or more. Leaving between 07:52 and 07:58, every rider catches the 08:00 trip from A.
    @Test
    void alightingMidHopSavesTheWalkFromTheNearestStop () {
        double[][] midHop = {{(LON_B + LON_C) / 2, ROUTE_LAT + OFFSET_LAT}};
        int fromTime = 7 * 3600 + 52 * 60;
        int toTime = 7 * 3600 + 58 * 60;
        int nativeTime = minutes(nativeNetwork, LON_A, fromTime, toTime, midHop)[0];
        int plainTime = minutes(plainNetwork, LON_A, fromTime, toTime, midHop)[0];
        int virtualTime = minutes(virtualNetwork, LON_A, fromTime, toTime, midHop)[0];
        assertTrue(Math.abs(nativeTime - virtualTime) <= 1, nativeTime + " vs virtual " + virtualTime);
        assertTrue(nativeTime + 2 <= plainTime,
              "Alighting mid-hop should save at least 2 minutes, not " + nativeTime + " vs " + plainTime);
    }

    /// Starting in the middle of the continuous hop, a rider can board there instead of walking to B or C.
    @Test
    void boardingMidHopSavesTheWalkToTheNearestStop () {
        // Destination just past D, so the rider must ride to the end of the route; boarding mid-hop saves the walk
        // forward to C (about 425 m).
        double[][] pastD = {{-82.9995, ROUTE_LAT + OFFSET_LAT}};
        double originLon = (LON_B + LON_C) / 2 - 0.001;
        int nativeTime = minutes(nativeNetwork, originLon, pastD)[0];
        int plainTime = minutes(plainNetwork, originLon, pastD)[0];
        int virtualTime = minutes(virtualNetwork, originLon, pastD)[0];
        assertTrue(nativeTime < plainTime, "Boarding mid-hop should be faster: " + nativeTime + " vs " + plainTime);
        assertTrue(Math.abs(nativeTime - virtualTime) <= 1, nativeTime + " vs virtual " + virtualTime);
    }

    /// The same comparison when the continuous trip T1 runs as a frequency-based trip every 10 minutes from 07:00 to
    /// 09:00, as paratransit feeds often do. The comparison along the corridor boards frequency trips after half their
    /// headway, which is deterministic. The check of alighting mid-hop uses many random (Monte Carlo) draws.
    @Test
    void frequencyTripsBoardAndAlightMidHop () throws Exception {
        Path frequencyDir = tempDir.resolve("frequency");
        Files.createDirectories(frequencyDir);
        try (Stream<Path> files = Files.list(resourceDir(BASIC_FEED))) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Files.copy(file, frequencyDir.resolve(file.getFileName().toString()));
            }
        }
        Files.writeString(frequencyDir.resolve("frequencies.txt"),
              "trip_id,start_time,end_time,headway_secs\nT1,07:00:00,09:00:00,600\n");
        TransportNetwork frequencyNative = buildNetwork(zipDirectory(frequencyDir, "frequency-native.zip"));
        Path virtualDir = tempDir.resolve("frequency-virtual");
        VirtualStopFeed.write(frequencyDir, virtualDir, 50);
        TransportNetwork frequencyVirtual = buildNetwork(zipDirectory(virtualDir, "frequency-virtual.zip"));
        Path plainDir = tempDir.resolve("frequency-plain");
        VirtualStopFeed.write(frequencyDir, plainDir, 100_000);
        TransportNetwork frequencyPlain = buildNetwork(zipDirectory(plainDir, "frequency-plain.zip"));

        double[][] destinations = corridorDestinations();
        for (double originLon : new double[] {LON_A, (LON_B + LON_C) / 2}) {
            int[] nativeTimes = minutes(frequencyNative, originLon, FROM_TIME, TO_TIME, 0, destinations);
            int[] virtualTimes = minutes(frequencyVirtual, originLon, FROM_TIME, TO_TIME, 0, destinations);
            int[] plainTimes = minutes(frequencyPlain, originLon, FROM_TIME, TO_TIME, 0, destinations);
            for (int d = 0; d < destinations.length; d++) {
                String where = String.format("from lon %.4f to lon %.4f", originLon, destinations[d][0]);
                assertTrue(nativeTimes[d] <= plainTimes[d],
                      "Native " + nativeTimes[d] + " should not exceed plain " + plainTimes[d] + " " + where);
                assertTrue(Math.abs(nativeTimes[d] - virtualTimes[d]) <= 1,
                      "Native " + nativeTimes[d] + " should match virtual stops " + virtualTimes[d] + " " + where);
            }
        }
        double[][] midHop = {{(LON_B + LON_C) / 2, ROUTE_LAT + OFFSET_LAT}};
        int nativeTime = minutes(frequencyNative, LON_A, FROM_TIME, TO_TIME, 300, midHop)[0];
        int plainTime = minutes(frequencyPlain, LON_A, FROM_TIME, TO_TIME, 300, midHop)[0];
        assertTrue(nativeTime + 2 <= plainTime,
              "Alighting mid-hop from a frequency trip should save time: " + nativeTime + " vs " + plainTime);
    }

    /// With a fare calculator, routing uses the McRAPTOR router, which must also board and alight at hop points. All
    /// riders leave within one minute (McRAPTOR samples departure times at random), so times are comparable between
    /// networks. Rides record where along the hop they began or ended, for fares by distance.
    @Test
    void fareRouterBoardsAndAlightsMidHop () {
        int fromTime = 7 * 3600 + 55 * 60;
        int toTime = fromTime + 60;
        int busFare = 100;
        double midHopLon = (LON_B + LON_C) / 2;
        double[][] midHop = {{midHopLon, ROUTE_LAT + OFFSET_LAT}};

        RecordingFareCalculator nativeFares = new RecordingFareCalculator(busFare);
        int nativeTime = minutes(nativeNetwork, LON_A, fromTime, toTime, 10, nativeFares, 10 * busFare, midHop)[0];
        int virtualTime = minutes(virtualNetwork, LON_A, fromTime, toTime, 10,
              new RecordingFareCalculator(busFare), 10 * busFare, midHop)[0];
        int plainTime = minutes(plainNetwork, LON_A, fromTime, toTime, 10,
              new RecordingFareCalculator(busFare), 10 * busFare, midHop)[0];
        assertTrue(Math.abs(nativeTime - virtualTime) <= 1, nativeTime + " vs virtual " + virtualTime);
        assertTrue(nativeTime + 2 <= plainTime, "Alighting mid-hop with fares should save time: " + nativeTime
              + " vs " + plainTime);
        assertTrue(nativeFares.alightedMidHop, "Some ride should have ended at a hop point");

        // Boarding mid-hop with fares, riding to the end of the route.
        double[][] pastD = {{-82.9995, ROUTE_LAT + OFFSET_LAT}};
        RecordingFareCalculator boardingFares = new RecordingFareCalculator(busFare);
        int boardNative = minutes(nativeNetwork, midHopLon - 0.001, fromTime + 6 * 60, toTime + 6 * 60, 10,
              boardingFares, 10 * busFare, pastD)[0];
        int boardVirtual = minutes(virtualNetwork, midHopLon - 0.001, fromTime + 6 * 60, toTime + 6 * 60, 10,
              new RecordingFareCalculator(busFare), 10 * busFare, pastD)[0];
        assertTrue(Math.abs(boardNative - boardVirtual) <= 1, boardNative + " vs virtual " + boardVirtual);
        assertTrue(boardingFares.boardedMidHop, "Some ride should have begun at a hop point");

        // The fare limit still applies to rides that begin or end mid-hop.
        int overLimit = minutes(nativeNetwork, LON_A, fromTime, toTime, 10,
              new RecordingFareCalculator(busFare), busFare / 2, midHop)[0];
        assertTrue(overLimit >= plainTime, "Over the fare limit the rider must walk: " + overLimit);
    }

    /// A flat fare per ride that also records whether any ride it priced began or ended at a hop point.
    private static class RecordingFareCalculator extends SimpleInRoutingFareCalculator {
        boolean boardedMidHop = false;
        boolean alightedMidHop = false;

        RecordingFareCalculator (int fare) {
            this.fare = fare;
        }

        @Override
        public FareBounds calculateFare (McRaptorSuboptimalPathProfileRouter.McRaptorState state, int maxClockTime) {
            for (var s = state; s != null; s = s.back) {
                if (s.pattern == -1) continue;
                if (s.boardedMidHop()) {
                    assertTrue(s.boardHopFraction > 0 && s.boardHopFraction < 1);
                    boardedMidHop = true;
                }
                if (s.alightedMidHop()) {
                    assertTrue(s.alightHopFraction > 0 && s.alightHopFraction < 1);
                    alightedMidHop = true;
                }
            }
            return super.calculateFare(state, maxClockTime);
        }
    }

    /// Median travel times in whole minutes from a point just north of the route at the given longitude, leaving
    /// between 07:55 and 08:05, by walking and transit. Unreached destinations are Integer.MAX_VALUE.
    private static int[] minutes (TransportNetwork network, double originLon, double[][] lonLats) {
        return minutes(network, originLon, 7 * 3600 + 55 * 60, 8 * 3600 + 5 * 60, 10, lonLats);
    }

    /// As minutes above, leaving between the given clock times in seconds after midnight.
    private static int[] minutes (
          TransportNetwork network, double originLon, int fromTime, int toTime, double[][] lonLats
    ) {
        return minutes(network, originLon, fromTime, toTime, 10, lonLats);
    }

    /// As minutes above, with the given number of Monte Carlo draws for frequency-based trips. Zero draws means
    /// boarding frequency-based trips after half their headway, which is deterministic.
    private static int[] minutes (
          TransportNetwork network, double originLon, int fromTime, int toTime, int monteCarloDraws,
          double[][] lonLats
    ) {
        return minutes(network, originLon, fromTime, toTime, monteCarloDraws, null, 0, lonLats);
    }

    /// As minutes above, routing with the given fare calculator and fare limit (the multi-criteria McRAPTOR router)
    /// when the calculator is not null.
    private static int[] minutes (
          TransportNetwork network, double originLon, int fromTime, int toTime, int monteCarloDraws,
          InRoutingFareCalculator fareCalculator, int maxFare, double[][] lonLats
    ) {
        RegionalTask task = new RegionalTask();
        task.date = LocalDate.of(2026, 6, 3);
        task.fromTime = fromTime;
        task.toTime = toTime;
        task.fromLat = ROUTE_LAT + OFFSET_LAT;
        task.fromLon = originLon;
        task.accessModes = EnumSet.of(LegMode.WALK);
        task.directModes = EnumSet.of(LegMode.WALK);
        task.egressModes = EnumSet.of(LegMode.WALK);
        task.transitModes = EnumSet.allOf(TransitModes.class);
        task.percentiles = new int[] {50};
        task.cutoffsMinutes = new int[] {60};
        task.decayFunction = new StepDecayFunction();
        task.monteCarloDraws = monteCarloDraws;
        task.continuousStoppingOffForFeeds = switchedOff;
        if (fareCalculator != null) {
            task.inRoutingFareCalculator = fareCalculator;
            task.maxFare = maxFare;
        }
        task.recordTimes = true;
        WebMercatorExtents extents = WebMercatorExtents.forWgsEnvelope(network.streetLayer.envelope, DEFAULT_ZOOM);
        task.zoom = extents.zoom;
        task.north = extents.north;
        task.west = extents.west;
        task.width = extents.width;
        task.height = extents.height;
        Coordinate[] coordinates = new Coordinate[lonLats.length];
        for (int i = 0; i < lonLats.length; i++) coordinates[i] = new Coordinate(lonLats[i][0], lonLats[i][1]);
        TestPointSetCache cache = new TestPointSetCache();
        cache.put("POINTS", new FreeFormPointSet(coordinates));
        task.destinationPointSetKeys = new String[] {"POINTS"};
        task.loadAndValidateDestinationPointSets(cache);
        OneOriginResult result = new TravelTimeComputer(task, network).computeTravelTimes();
        return result.travelTimes.getValues()[0];
    }

    private static TransportNetwork buildNetwork (Path gtfsZip) throws IOException {
        Path pbf = tempDir.resolve("columbus.osm.pbf");
        if (!Files.exists(pbf)) {
            try (InputStream is = ContinuousRoutingTest.class.getResourceAsStream(COLUMBUS_OSM_RESOURCE)) {
                assertNotNull(is, "OSM fixture not found on classpath: " + COLUMBUS_OSM_RESOURCE);
                Files.copy(is, pbf);
            }
        }
        return TransportNetwork.fromFiles(pbf.toString(), List.of(gtfsZip.toString()));
    }

    private static Path zipDirectory (Path sourceDir, String zipName) throws IOException {
        Path zipTarget = tempDir.resolve(zipName);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(zipTarget.toFile()))) {
            for (File file : sourceDir.toFile().listFiles()) {
                if (!file.isFile() || !file.getName().endsWith(".txt")) continue;
                if (file.getName().equals("description.txt")) continue;
                zip.putNextEntry(new ZipEntry(file.getName()));
                Files.copy(file.toPath(), zip);
                zip.closeEntry();
            }
        }
        return zipTarget;
    }

    private static Path resourceDir (String resourcePath) throws Exception {
        return new File(ContinuousRoutingTest.class.getClassLoader().getResource(resourcePath).toURI()).toPath();
    }
}
