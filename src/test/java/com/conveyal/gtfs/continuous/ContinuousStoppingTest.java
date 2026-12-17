package com.conveyal.gtfs.continuous;

import com.conveyal.gtfs.GTFSFeed;
import com.conveyal.gtfs.model.Entity;
import com.conveyal.gtfs.TripPatternKey;
import com.conveyal.gtfs.model.Route;
import com.conveyal.gtfs.model.StopTime;
import com.conveyal.osmlib.OSM;
import com.conveyal.r5.analyst.cluster.TransportNetworkConfig;
import com.conveyal.r5.transit.ContinuousHopPoints;
import com.conveyal.r5.transit.TransportNetwork;
import com.conveyal.r5.transit.TripPattern;
import com.conveyal.r5.transit.TripSchedule;
import gnu.trove.map.TObjectIntMap;
import gnu.trove.map.hash.TObjectIntHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Loading GTFS continuous_pickup and continuous_drop_off and carrying them into trip patterns, using the small feed in
/// src/test/resources/gtfs/continuous/basic (see its description.txt), and building hop points on continuous hops.
public class ContinuousStoppingTest {

    private static final String BASIC_FEED = "gtfs/continuous/basic";

    /// Classpath location of an OSM fixture provided by other tests, covering the test feed's stops.
    private static final String COLUMBUS_OSM_RESOURCE = "/com/conveyal/r5/analyst/scenario/columbus.osm.pbf";

    /// Maximum spacing of virtual stops in the baseline copy of the feed, in metres.
    private static final double VIRTUAL_STOP_SPACING_METERS = 50;

    /// Not a JUnit @TempDir: on Windows, MapDB files stay locked until garbage collection, so JUnit fails the test when
    /// it cannot delete them. This directory is deleted on a best-effort basis instead.
    private Path tempDir;

    private GTFSFeed feed;

    @BeforeEach
    void createTempDir () throws IOException {
        tempDir = Files.createTempDirectory("continuous-stopping-test");
    }

    @AfterEach
    void cleanUp () {
        if (feed != null) feed.close();
        try (Stream<Path> paths = Files.walk(tempDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException e) {
            // Best effort only, see above.
        }
    }

    @Test
    void continuousFieldsAreLoaded () throws Exception {
        feed = loadFeed(zipDirectory(resourceDir(BASIC_FEED), "basic.zip"));
        Route route = feed.routes.get("R");
        assertEquals(Entity.INT_MISSING, route.continuous_pickup, "Blank route value should be missing");
        assertEquals(Entity.INT_MISSING, route.continuous_drop_off);

        List<StopTime> t1 = stopTimes(feed, "T1");
        assertEquals(Entity.INT_MISSING, t1.get(0).continuous_pickup);
        assertEquals(0, t1.get(1).continuous_pickup);
        assertEquals(0, t1.get(1).continuous_drop_off);
        assertEquals(Entity.INT_MISSING, t1.get(2).continuous_drop_off);
        for (StopTime st : stopTimes(feed, "T3")) {
            assertEquals(Entity.INT_MISSING, st.continuous_pickup);
            assertEquals(Entity.INT_MISSING, st.continuous_drop_off);
        }
        assertTrue(feed.errors.isEmpty(), "Unexpected errors: " + feed.errors);
    }

    @Test
    void tripsThatDifferInContinuousStoppingAreNotGrouped () throws Exception {
        feed = loadFeed(zipDirectory(resourceDir(BASIC_FEED), "basic.zip"));
        assertEquals(2, feed.patterns.size());
        assertEquals(feed.patternForTrip.get("T1"), feed.patternForTrip.get("T2"));
        assertNotEquals(feed.patternForTrip.get("T1"), feed.patternForTrip.get("T3"));
    }

    @Test
    void tripPatternsCarryContinuousHops () throws Exception {
        TransportNetwork network = buildNetwork(zipDirectory(resourceDir(BASIC_FEED), "basic.zip"));
        assertEquals(2, network.transitLayer.tripPatterns.size());

        TripPattern continuous = patternForTrip(network, "T1");
        assertEquals(patternForTrip(network, "T2"), continuous);
        assertEquals(bits(1), continuous.continuousPickupHops, "Only hop 1 (B to C) allows continuous pick-up");
        assertEquals(bits(1), continuous.continuousDropOffHops, "Only hop 1 (B to C) allows continuous drop-off");
        assertTrue(continuous.hasContinuousStopping());

        TripPattern ordinary = patternForTrip(network, "T3");
        assertNull(ordinary.continuousPickupHops);
        assertNull(ordinary.continuousDropOffHops);
        assertFalse(ordinary.hasContinuousStopping());
    }

    /// The continuous hop gets hop points every 50 m or less, in order along the hop, linked to the street network and
    /// indexed as boarding places of the pattern. The pattern without continuous stopping gets none.
    @Test
    void continuousHopGetsHopPoints () throws Exception {
        TransportNetwork network = buildNetwork(zipDirectory(resourceDir(BASIC_FEED), "basic.zip"));
        TripPattern continuous = patternForTrip(network, "T1");
        assertNotNull(continuous.hopPointStops);
        assertNull(continuous.hopPointsOnHop(0), "Hop A to B is not continuous");
        assertNull(continuous.hopPointsOnHop(2), "Hop C to D is not continuous");
        int[] hopPoints = continuous.hopPointsOnHop(1);
        double[] fractions = continuous.hopPointFractions[1];
        int stopB = continuous.stops[1];
        int stopC = continuous.stops[2];
        double hopLength = distance(network, stopB, stopC);
        int expected = (int) Math.ceil(hopLength / ContinuousHopPoints.DEFAULT_SPACING_METERS) - 1;
        assertEquals(expected, hopPoints.length);

        int previous = stopB;
        for (int k = 0; k < hopPoints.length; k++) {
            int hopPoint = hopPoints[k];
            assertTrue(fractions[k] > 0 && fractions[k] < 1);
            if (k > 0) assertTrue(fractions[k] > fractions[k - 1], "Hop points should be in order along the hop");
            assertEquals(fractions[k] * hopLength, distance(network, stopB, hopPoint), 1.0,
                  "Hop point should lie at its fraction of the hop");
            assertTrue(distance(network, previous, hopPoint) <= ContinuousHopPoints.DEFAULT_SPACING_METERS + 1);
            assertTrue(network.transitLayer.streetVertexForStop.get(hopPoint) >= 0, "Hop point should be linked");
            assertTrue(network.transitLayer.patternsForStop.get(hopPoint).contains(
                  network.transitLayer.tripPatterns.indexOf(continuous)), "Riders should be able to board here");
            assertTrue(network.transitLayer.stopIdForIndex.get(hopPoint).contains(":" + ContinuousHopPoints.ID_PREFIX));
            previous = hopPoint;
        }
        assertTrue(distance(network, previous, stopC) <= ContinuousHopPoints.DEFAULT_SPACING_METERS + 1);

        TripPattern ordinary = patternForTrip(network, "T3");
        assertNull(ordinary.hopPointStops);
        assertEquals(4 + hopPoints.length, network.transitLayer.getStopCount(), "Only hop points are added as stops");
    }

    /// A second continuous route along the same street shares the first route's hop points instead of adding its own,
    /// unless merging is turned off.
    @Test
    void patternsOnTheSameStreetShareHopPoints () throws Exception {
        Path twoRoutesDir = tempDir.resolve("two-routes");
        Files.createDirectories(twoRoutesDir);
        for (File file : resourceDir(BASIC_FEED).listFiles()) {
            if (file.getName().endsWith(".txt")) Files.copy(file.toPath(), twoRoutesDir.resolve(file.getName()));
        }
        Files.writeString(twoRoutesDir.resolve("routes.txt"), "A,R2,2,3,,\n", StandardOpenOption.APPEND);
        Files.writeString(twoRoutesDir.resolve("trips.txt"), "R2,S,T4,0,SH\n", StandardOpenOption.APPEND);
        Files.writeString(twoRoutesDir.resolve("stop_times.txt"), String.join("\n",
              "T4,08:10:00,08:10:00,A,1,,", "T4,08:12:00,08:12:00,B,2,0,0", "T4,08:16:00,08:16:00,C,3,,",
              "T4,08:18:00,08:18:00,D,4,,") + "\n", StandardOpenOption.APPEND);
        Path zip = zipDirectory(twoRoutesDir.toFile(), "two-routes.zip");

        TransportNetwork merged = buildNetwork(zip);
        TripPattern first = patternForTrip(merged, "T1");
        TripPattern second = patternForTrip(merged, "T4");
        assertNotEquals(first, second);
        assertArrayEquals(first.hopPointsOnHop(1), second.hopPointsOnHop(1), "Both routes should use the same stops");
        int nHopPoints = first.hopPointsOnHop(1).length;
        assertEquals(4 + nHopPoints, merged.transitLayer.getStopCount());
        int secondIndex = merged.transitLayer.tripPatterns.indexOf(second);
        for (int hopPoint : second.hopPointsOnHop(1)) {
            assertTrue(merged.transitLayer.patternsForStop.get(hopPoint).contains(secondIndex),
                  "Riders should be able to board the second route at shared hop points");
        }

        TransportNetworkConfig config = new TransportNetworkConfig();
        config.continuousStopMergeMeters = 0.0;
        TransportNetwork separate = buildNetwork(zip, config);
        assertEquals(4 + 2 * nHopPoints, separate.transitLayer.getStopCount(), "Without merging each route has its own");
    }

    /// A feed without continuous stopping gets no hop points: the network has exactly the feed's stops.
    @Test
    void virtualStopCopyGetsNoHopPoints () throws Exception {
        Path virtualDir = tempDir.resolve("virtual-no-hop-points");
        int nVirtualStops = VirtualStopFeed.write(resourceDir(BASIC_FEED).toPath(), virtualDir,
                VIRTUAL_STOP_SPACING_METERS);
        TransportNetwork network = buildNetwork(zipDirectory(virtualDir.toFile(), "virtual-no-hop-points.zip"));
        assertEquals(4 + nVirtualStops, network.transitLayer.getStopCount());
        for (TripPattern pattern : network.transitLayer.tripPatterns) {
            assertNull(pattern.hopPointStops);
        }
    }

    /// The route's values are the default for every hop, and values in stop_times.txt override them. The value on the
    /// last stop time has no hop to apply to.
    @Test
    void routeDefaultAndStopTimeOverride () {
        Route route = new Route();
        route.route_id = "R";
        route.continuous_pickup = 0;
        // continuous_drop_off left blank on the route

        int[] pickups = { Entity.INT_MISSING, 1, Entity.INT_MISSING, 0 };
        int[] dropOffs = { Entity.INT_MISSING, 3, Entity.INT_MISSING, 0 };
        List<StopTime> stopTimes = new ArrayList<>();
        TObjectIntMap<String> stopIndex = new TObjectIntHashMap<>();
        for (int s = 0; s < pickups.length; s++) {
            StopTime st = new StopTime();
            st.stop_id = "S" + s;
            st.stop_sequence = s + 1;
            st.continuous_pickup = pickups[s];
            st.continuous_drop_off = dropOffs[s];
            stopTimes.add(st);
            stopIndex.put(st.stop_id, s);
        }

        TripPattern pattern = new TripPattern("F:R", route, stopTimes, stopIndex);
        assertEquals(bits(0, 2), pattern.continuousPickupHops, "Route default with an override on hop 1");
        assertEquals(bits(1), pattern.continuousDropOffHops, "Code 3 (coordinate with driver) allows drop-off");

        // Without a route, only the stop times' own values count.
        TripPattern noRoute = new TripPattern("F:R", null, stopTimes, stopIndex);
        assertNull(noRoute.continuousPickupHops);
        assertEquals(bits(1), noRoute.continuousDropOffHops);
    }

    /// Stop times and routes read back from a GTFS cache written before the continuous stopping fields existed have
    /// those fields at 0, which would mean "continuous stopping", and continuous_fields_known false. Such objects must
    /// give patterns without continuous stopping, as they did before.
    @Test
    void objectsCachedBeforeTheFieldsExistedHaveNoContinuousStopping () {
        Route route = new Route();
        route.route_id = "R";
        route.continuous_pickup = 0;
        route.continuous_drop_off = 0;
        route.continuous_fields_known = false;
        List<StopTime> stopTimes = new ArrayList<>();
        TObjectIntMap<String> stopIndex = new TObjectIntHashMap<>();
        for (int s = 0; s < 3; s++) {
            StopTime st = new StopTime();
            st.stop_id = "S" + s;
            st.stop_sequence = s + 1;
            st.continuous_pickup = 0;
            st.continuous_drop_off = 0;
            st.continuous_fields_known = false;
            stopTimes.add(st);
            stopIndex.put(st.stop_id, s);
        }
        TripPattern pattern = new TripPattern("F:R", route, stopTimes, stopIndex);
        assertFalse(pattern.hasContinuousStopping(), "Old cached values of 0 should not mean continuous stopping");
        TripPatternKey key = new TripPatternKey(route);
        stopTimes.forEach(key::addStopTime);
        assertTrue(key.continuousPickups.forEach(code -> code == StopTime.NO_CONTINUOUS_STOPPING));
        assertTrue(key.continuousDropOffs.forEach(code -> code == StopTime.NO_CONTINUOUS_STOPPING));
    }

    @Test
    void codeOneOnTheRouteMeansNoContinuousStopping () {
        assertEquals(StopTime.NO_CONTINUOUS_STOPPING, StopTime.continuousStopping(Entity.INT_MISSING,
                Entity.INT_MISSING));
        assertEquals(0, StopTime.continuousStopping(Entity.INT_MISSING, 0));
        assertEquals(1, StopTime.continuousStopping(1, 0));
        assertEquals(2, StopTime.continuousStopping(2, Entity.INT_MISSING));
    }

    /// The virtual-stop copy replaces the continuous hop with ordinary stops at most 50 m apart, and has no continuous
    /// stopping left. It is the baseline that native continuous stopping will be compared with once routing uses it.
    @Test
    void virtualStopCopyReplacesContinuousHop () throws Exception {
        Path virtualDir = tempDir.resolve("virtual");
        int nVirtualStops = VirtualStopFeed.write(resourceDir(BASIC_FEED).toPath(), virtualDir,
                VIRTUAL_STOP_SPACING_METERS);

        // Stops B and C are on the same latitude, 0.01 degrees of longitude apart.
        double hopLength = VirtualStopFeed.distanceMeters(new double[] {39.98, -83.015}, new double[] {39.98, -83.005});
        int expectedVirtualStops = (int) Math.ceil(hopLength / VIRTUAL_STOP_SPACING_METERS) - 1;
        assertTrue(expectedVirtualStops > 10, "Hop should be long enough to need many virtual stops");
        assertEquals(expectedVirtualStops, nVirtualStops);

        TransportNetwork network = buildNetwork(zipDirectory(virtualDir.toFile(), "virtual.zip"));
        for (TripPattern pattern : network.transitLayer.tripPatterns) {
            assertFalse(pattern.hasContinuousStopping(), "Virtual-stop copy should have no continuous stopping");
        }

        TripPattern virtual = patternForTrip(network, "T1");
        assertEquals(patternForTrip(network, "T2"), virtual);
        assertEquals(4 + expectedVirtualStops, virtual.stops.length);
        assertEquals(4, patternForTrip(network, "T3").stops.length);

        // Consecutive virtual stops are no more than the spacing apart and times never decrease.
        TripSchedule schedule = virtual.tripSchedules.get(0);
        for (int s = 1; s < virtual.stops.length; s++) {
            assertTrue(schedule.arrivals[s] >= schedule.departures[s - 1], "Time decreases at stop position " + s);
        }
        for (int s = 2; s < virtual.stops.length - 1; s++) {
            double spacing = distance(network, virtual.stops[s - 1], virtual.stops[s]);
            assertTrue(spacing <= VIRTUAL_STOP_SPACING_METERS + 0.5, "Virtual stops " + spacing + " m apart");
        }
    }

    private static BitSet bits (int... indexes) {
        BitSet bitSet = new BitSet();
        for (int i : indexes) bitSet.set(i);
        return bitSet;
    }

    private static double distance (TransportNetwork network, int fromStop, int toStop) {
        var from = network.transitLayer.stopForIndex.get(fromStop);
        var to = network.transitLayer.stopForIndex.get(toStop);
        return VirtualStopFeed.distanceMeters(new double[] {from.stop_lat, from.stop_lon},
                new double[] {to.stop_lat, to.stop_lon});
    }

    private static TripPattern patternForTrip (TransportNetwork network, String tripId) {
        for (TripPattern pattern : network.transitLayer.tripPatterns) {
            for (TripSchedule schedule : pattern.tripSchedules) {
                if (schedule.tripId.endsWith(tripId)) return pattern;
            }
        }
        throw new AssertionError("No pattern contains trip " + tripId);
    }

    private static List<StopTime> stopTimes (GTFSFeed feed, String tripId) {
        List<StopTime> stopTimes = new ArrayList<>();
        feed.getOrderedStopTimesForTrip(tripId).forEach(stopTimes::add);
        return stopTimes;
    }

    private GTFSFeed loadFeed (Path gtfsZip) throws Exception {
        GTFSFeed loaded = GTFSFeed.newWritableInMemory();
        loaded.loadFromFile(new ZipFile(gtfsZip.toFile()), null);
        return loaded;
    }

    private TransportNetwork buildNetwork (Path gtfsZip) throws IOException {
        return buildNetwork(gtfsZip, null);
    }

    private TransportNetwork buildNetwork (Path gtfsZip, TransportNetworkConfig config) throws IOException {
        Path pbf = tempDir.resolve("columbus.osm.pbf");
        if (!Files.exists(pbf)) {
            try (InputStream is = ContinuousStoppingTest.class.getResourceAsStream(COLUMBUS_OSM_RESOURCE)) {
                assertNotNull(is, "OSM fixture not found on classpath: " + COLUMBUS_OSM_RESOURCE);
                Files.copy(is, pbf);
            }
        }
        if (config == null) return TransportNetwork.fromFiles(pbf.toString(), List.of(gtfsZip.toString()));
        OSM osm = OSM.openOrCreateFile(new File(pbf + ".mapdb"), pbf.toString());
        return TransportNetwork.build(config, osm,
              Stream.of(GTFSFeed.readOnlyTempFileFromGtfs(gtfsZip.toString())), true);
    }

    /// Zip the loose files of a fixture folder, as GTFSFeed and TransportNetwork read zipped feeds.
    private Path zipDirectory (File sourceDir, String zipName) throws IOException {
        Path zipTarget = tempDir.resolve(zipName);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(zipTarget.toFile()))) {
            for (File file : sourceDir.listFiles()) {
                if (!file.isFile() || !file.getName().endsWith(".txt")) continue;
                if (file.getName().equals("description.txt")) continue;
                zip.putNextEntry(new ZipEntry(file.getName()));
                Files.copy(file.toPath(), zip);
                zip.closeEntry();
            }
        }
        return zipTarget;
    }

    private static File resourceDir (String resourcePath) throws URISyntaxException {
        URL url = ContinuousStoppingTest.class.getResource("/" + resourcePath);
        if (url == null) throw new IllegalArgumentException("Test resource not found: " + resourcePath);
        return new File(url.toURI());
    }
}
