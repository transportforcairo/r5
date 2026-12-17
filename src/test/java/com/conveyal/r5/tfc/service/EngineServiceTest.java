package com.conveyal.r5.tfc.service;

import com.conveyal.r5.common.JsonUtilities;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts the engine service on the synthetic continuous-stopping feed (a bus along one street in Columbus, Ohio, with
 * a flat default fare) and calls its endpoints over HTTP.
 */
public class EngineServiceTest {

    private static final double ORIGIN_LAT = 39.9803, ORIGIN_LON = -83.02;

    private static Path tempDir;
    private static EngineService service;
    private static int port;
    private static final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void start () throws Exception {
        tempDir = Files.createTempDirectory("engine-service-test");
        try (InputStream is = EngineServiceTest.class.getResourceAsStream("/com/conveyal/r5/analyst/scenario/columbus.osm.pbf")) {
            Files.copy(is, tempDir.resolve("columbus.osm.pbf"));
        }
        Path feed = new File(EngineServiceTest.class.getClassLoader().getResource("gtfs/continuous/basic").toURI()).toPath();
        zip(feed, tempDir.resolve("bus.zip"));
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String config = """
                {
                  "port": %d,
                  "cacheDirectory": "cache",
                  "cities": [{
                    "id": "columbus",
                    "name": "Test street",
                    "osm": "columbus.osm.pbf",
                    "gtfs": ["bus.zip"],
                    "network": { "continuousStopSpacingMeters": 50 },
                    "defaultDate": "2026-06-03"
                  }]
                }
                """.formatted(port);
        service = startService(config);
    }

    private static EngineService startService (String configJson) throws Exception {
        ServiceConfig config = JsonUtilities.lenientObjectMapper.readValue(configJson, ServiceConfig.class);
        EngineService s = new EngineService(config, tempDir);
        s.start();
        s.prepareNetworks();
        s.awaitNetworks();
        return s;
    }

    @AfterAll
    static void stop () {
        if (service != null) service.stop();
        try (Stream<Path> paths = Files.walk(tempDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException e) {
            // best effort on Windows
        }
    }

    @Test
    void healthAndCitiesReportTheNetwork () throws Exception {
        JsonNode health = get("/health");
        assertEquals("ok", health.get("status").asText());
        assertEquals("READY", health.get("cities").get(0).get("status").asText());
        JsonNode city = get("/cities").get(0);
        assertEquals("columbus", city.get("id").asText());
        assertTrue(city.get("stops").asInt() > 0);
        assertEquals(16, city.get("networkKey").asText().length());
        // Fares come from the feed: its one route has a fare, in US dollars.
        assertEquals("USD", city.get("currency").asText());
        JsonNode feed = city.get("feeds").get(0);
        assertEquals(1, feed.get("routes").asInt());
        assertEquals(1, feed.get("routesWithFares").asInt());
        assertEquals(0, city.get("unlinkedStops").asInt(), "the street map covers every stop");
    }

    @Test
    void isochroneGivesOneGridPerFareCap () throws Exception {
        String body = """
                {"lat": %f, "lon": %f, "fromTime": "07:50", "toTime": "08:10", "maxTripMinutes": 45,
                 "fareCaps": [0, 200], "samples": 5}
                """.formatted(ORIGIN_LAT, ORIGIN_LON);
        HttpResponse<String> response = post("/isochrone", body);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JsonUtilities.objectMapper.readTree(response.body());
        JsonNode grid = result.get("grid");
        int cells = grid.get("width").asInt() * grid.get("height").asInt();
        JsonNode results = result.get("results");
        assertEquals(2, results.size());
        int[] reached = new int[2];
        for (int c = 0; c < 2; c++) {
            JsonNode times = results.get(c).get("travelTimes").get(0);
            assertEquals(cells, times.size());
            for (JsonNode t : times) if (t.asInt() >= 0) reached[c]++;
        }
        // With a zero cap only walking is possible; paying for the bus reaches more of the street.
        assertTrue(reached[0] > 0, "walking reaches some cells");
        assertTrue(reached[1] > reached[0], "the bus reaches more: " + reached[0] + " vs " + reached[1]);
        assertEquals("fare-aware (McRAPTOR)", result.get("provenance").get("router").asText());

        // Without fare caps the time-only router answers, reaching at least as much as the highest cap.
        HttpResponse<String> timeOnly = post("/isochrone", """
                {"lat": %f, "lon": %f, "fromTime": "07:50", "toTime": "08:10", "maxTripMinutes": 45}
                """.formatted(ORIGIN_LAT, ORIGIN_LON));
        assertEquals(200, timeOnly.statusCode(), timeOnly.body());
        JsonNode plain = JsonUtilities.objectMapper.readTree(timeOnly.body()).get("results");
        assertEquals(1, plain.size());
        int reachedTimeOnly = 0;
        for (JsonNode t : plain.get(0).get("travelTimes").get(0)) if (t.asInt() >= 0) reachedTimeOnly++;
        assertTrue(reachedTimeOnly >= reached[1]);
    }

    @Test
    void hailAndRideCanBeSwitchedOffPerRequestAndCompared () throws Exception {
        assertEquals(1, city("columbus").get("hailAndRideRoutes").get("bus").asInt());
        String body = """
                {"city": "columbus", "lat": %f, "lon": %f, "fromTime": "07:50", "toTime": "08:10",
                 "maxTripMinutes": 45, "fareCaps": [200], "samples": 5%s}
                """;
        HttpResponse<String> compared = post("/isochrone",
                body.formatted(ORIGIN_LAT, ORIGIN_LON, ", \"compareWithoutHailAndRide\": true"));
        assertEquals(200, compared.statusCode(), compared.body());
        JsonNode result = JsonUtilities.objectMapper.readTree(compared.body());
        JsonNode with = result.get("results").get(0).get("travelTimes").get(0);
        JsonNode without = result.get("withoutHailAndRide").get("results").get(0).get("travelTimes").get(0);
        assertEquals("[\"bus\"]", result.get("withoutHailAndRide").get("hailAndRideOff").toString());
        int better = 0;
        for (int i = 0; i < with.size(); i++) {
            int w = with.get(i).asInt(), wo = without.get(i).asInt();
            if (wo >= 0) assertTrue(w >= 0 && w <= wo, "hail-and-ride never makes a place slower or unreachable");
            if (w >= 0 && (wo < 0 || w < wo)) better++;
        }
        assertTrue(better > 0, "hail-and-ride gets riders somewhere sooner");

        // Switching it off in the request gives exactly the comparison's results.
        HttpResponse<String> off = post("/isochrone",
                body.formatted(ORIGIN_LAT, ORIGIN_LON, ", \"hailAndRideOff\": [\"bus\"]"));
        assertEquals(200, off.statusCode(), off.body());
        JsonNode offResult = JsonUtilities.objectMapper.readTree(off.body());
        assertEquals(without, offResult.get("results").get(0).get("travelTimes").get(0));
        assertTrue(offResult.get("provenance").get("hailAndRide").asText().contains("bus"));
        assertEquals(400, post("/isochrone",
                body.formatted(ORIGIN_LAT, ORIGIN_LON, ", \"hailAndRideOff\": [\"tram\"]")).statusCode());

        // The route options then never begin or end a ride between stops.
        HttpResponse<String> routes = post("/routes", """
                {"city": "columbus", "fromLat": %f, "fromLon": %f, "toLat": %f, "toLon": -83.008, "fromTime": "07:54",
                 "toTime": "07:57", "maxTripMinutes": 45, "samples": 5, "hailAndRideOff": ["bus"]}
                """.formatted(ORIGIN_LAT, ORIGIN_LON, ORIGIN_LAT));
        assertEquals(200, routes.statusCode(), routes.body());
        for (JsonNode option : JsonUtilities.objectMapper.readTree(routes.body()).get("options")) {
            for (JsonNode leg : option.get("legs")) {
                if (!leg.get("type").asText().equals("ride")) continue;
                assertTrue(!leg.get("alight").get("onStreet").asBoolean() && !leg.get("board").get("onStreet").asBoolean(),
                        "a ride between stops only: " + leg);
            }
        }
    }

    @Test
    void routesExplainTheBusRideWithItsFare () throws Exception {
        // From the start of the street to a point on the continuous-stopping hop near stop C, where riders can get off,
        // just before the 08:00 bus leaves stop A.
        HttpResponse<String> response = post("/routes", """
                {"fromLat": %f, "fromLon": %f, "toLat": %f, "toLon": -83.008, "fromTime": "07:54", "toTime": "07:57",
                 "maxTripMinutes": 45, "samples": 5}
                """.formatted(ORIGIN_LAT, ORIGIN_LON, ORIGIN_LAT));
        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JsonUtilities.objectMapper.readTree(response.body());
        assertEquals(5, result.get("departuresSampled").asInt());
        JsonNode bus = null;
        for (JsonNode option : result.get("options")) {
            for (JsonNode leg : option.get("legs")) if (leg.get("type").asText().equals("ride")) bus = option;
        }
        assertTrue(bus != null, "a bus option: " + response.body());
        assertEquals(200, bus.get("lowestFare").asInt(), "one ride at the USD 2 GTFS fare");
        JsonNode ride = null;
        for (JsonNode leg : bus.get("legs")) if (leg.get("type").asText().equals("ride")) ride = leg;
        assertTrue(ride.get("alight").get("onStreet").asBoolean(), "alights on the street, mid-hop: " + ride);
        assertTrue(ride.get("geometry").size() >= 2);
        // Walking all the way is slower; any option kept after it must be cheaper, and none is.
        int busSeconds = bus.get("medianSeconds").asInt();
        Integer walk = result.get("walkOnlySeconds").isNull() ? null : result.get("walkOnlySeconds").asInt();
        assertTrue(walk == null || walk > busSeconds, "the bus is faster than walking");

        // With a fare limit below the bus fare, only walking remains.
        HttpResponse<String> cheap = post("/routes", """
                {"fromLat": %f, "fromLon": %f, "toLat": %f, "toLon": -83.008, "fromTime": "07:54", "toTime": "07:57",
                 "maxTripMinutes": 45, "samples": 5, "maxFare": 100}
                """.formatted(ORIGIN_LAT, ORIGIN_LON, ORIGIN_LAT));
        assertEquals(200, cheap.statusCode(), cheap.body());
        for (JsonNode option : JsonUtilities.objectMapper.readTree(cheap.body()).get("options")) {
            assertEquals(0, option.get("lowestFare").asInt(), cheap.body());
            assertTrue(option.get("highestFare").asInt() <= 100, "no journey over the limit: " + cheap.body());
        }
    }

    @Test
    void networksCanBeAddedFromUploadedFilesAndRemoved () throws Exception {
        // No default date is given, so the busiest date in the feed is used.
        HttpResponse<String> added = postForm("/networks", List.of(
                new String[] {"name", "Test town (uploaded)"},
                new String[] {"continuousStopSpacingMeters", "50"}),
                List.of(new Object[] {"osm", tempDir.resolve("columbus.osm.pbf")},
                        new Object[] {"gtfs", tempDir.resolve("bus.zip")}));
        assertEquals(201, added.statusCode(), added.body());
        String id = JsonUtilities.objectMapper.readTree(added.body()).get("id").asText();
        assertEquals("test-town-uploaded", id);
        try {
            service.awaitNetworks();
            JsonNode network = null;
            for (JsonNode c : get("/cities")) if (c.get("id").asText().equals(id)) network = c;
            assertEquals("READY", network.get("status").asText(), network.toString());
            assertTrue(network.get("added").asBoolean());
            assertEquals("USD", network.get("currency").asText());
            assertTrue(network.get("defaultDate").asText().startsWith("20"), network.toString());
            assertTrue(Files.exists(tempDir.resolve("cache/added").resolve(id).resolve("network.json")));

            HttpResponse<String> times = post("/isochrone", """
                    {"city": "%s", "lat": %f, "lon": %f, "fromTime": "07:50", "toTime": "08:10", "fareCaps": [150]}
                    """.formatted(id, ORIGIN_LAT, ORIGIN_LON));
            assertEquals(200, times.statusCode(), times.body());

            editingAddsAndRemovesFeedsAndKeepsTheOldVersionIfTheNewOneFails(id);

            // A network from the configuration file cannot be removed from the interface.
            assertEquals(403, delete("/networks/columbus").statusCode());
            assertEquals(400, postForm("/networks", List.<String[]>of(new String[] {"name", "No files"}),
                    List.of()).statusCode());
        } finally {
            HttpResponse<String> removed = delete("/networks/" + id);
            assertEquals(200, removed.statusCode(), removed.body());
        }
        // Its saved network and settings are gone at once; on Windows the rest of its folder may go at the next start.
        assertTrue(!Files.exists(tempDir.resolve("cache/added").resolve(id).resolve("network.json")));
        for (JsonNode c : get("/cities")) assertTrue(!c.get("id").asText().equals(id));
    }

    private void editingAddsAndRemovesFeedsAndKeepsTheOldVersionIfTheNewOneFails (String id) throws Exception {
        Path folder = tempDir.resolve("cache/added").resolve(id);
        JsonNode before = city(id);
        String feed = before.get("gtfs").get(0).asText();
        assertEquals("bus.zip", feed, "uploaded files keep their names");

        // Add a second feed: the network is built again, and the new version replaces the old one when ready.
        Path extra = tempDir.resolve("extra.zip");
        Files.copy(tempDir.resolve("bus.zip"), extra, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        HttpResponse<String> edited = sendForm("PUT", "/networks/" + id, List.of(
                new String[] {"name", "Test town (uploaded)"}, new String[] {"keepGtfs", feed},
                new String[] {"continuousStopSpacingMeters", "50"}),
                List.<Object[]>of(new Object[] {"gtfs", extra}));
        assertEquals(202, edited.statusCode(), edited.body());
        service.awaitNetworks();
        JsonNode after = city(id);
        assertEquals("READY", after.get("status").asText(), after.toString());
        assertEquals(List.of("bus.zip", "extra.zip"), names(after.get("gtfs")));
        assertEquals(2, after.get("feeds").size());
        assertTrue(after.get("update") == null && after.get("updateError") == null, after.toString());
        String oldKey = before.get("networkKey").asText(), newKey = after.get("networkKey").asText();
        assertTrue(!oldKey.equals(newKey));
        assertTrue(!Files.exists(tempDir.resolve("cache").resolve(id + "_" + oldKey + ".dat")), "old version deleted");
        assertTrue(Files.exists(folder.resolve("extra.zip")));

        // Renaming alone needs no rebuild.
        HttpResponse<String> renamed = sendForm("PUT", "/networks/" + id, List.of(
                new String[] {"name", "Test town, two feeds"}, new String[] {"keepGtfs", "bus.zip"},
                new String[] {"keepGtfs", "extra.zip"}, new String[] {"continuousStopSpacingMeters", "50"}), List.of());
        assertEquals(200, renamed.statusCode(), renamed.body());
        assertEquals("Test town, two feeds", city(id).get("name").asText());
        assertEquals(newKey, city(id).get("networkKey").asText());

        // A feed that cannot be read: the edit fails, the current version stays and the bad file is deleted.
        Path broken = tempDir.resolve("broken.zip");
        Files.writeString(broken, "not a zip file");
        HttpResponse<String> bad = sendForm("PUT", "/networks/" + id, List.of(
                new String[] {"name", "Test town, two feeds"}, new String[] {"keepGtfs", "bus.zip"},
                new String[] {"keepGtfs", "extra.zip"}, new String[] {"continuousStopSpacingMeters", "50"}),
                List.<Object[]>of(new Object[] {"gtfs", broken}));
        assertEquals(202, bad.statusCode(), bad.body());
        service.awaitNetworks();
        JsonNode failed = city(id);
        assertEquals("READY", failed.get("status").asText());
        assertEquals(newKey, failed.get("networkKey").asText());
        assertTrue(failed.get("updateError").asText().contains("previous version"), failed.toString());
        assertTrue(!Files.exists(folder.resolve("broken.zip")), "the failed edit's file is deleted");

        // Remove the extra feed; keeping no feed at all is refused.
        assertEquals(400, sendForm("PUT", "/networks/" + id, List.<String[]>of(
                new String[] {"name", "Test town"}), List.of()).statusCode());
        HttpResponse<String> removed = sendForm("PUT", "/networks/" + id, List.of(
                new String[] {"name", "Test town"}, new String[] {"keepGtfs", "bus.zip"},
                new String[] {"continuousStopSpacingMeters", "50"}), List.of());
        assertEquals(202, removed.statusCode(), removed.body());
        service.awaitNetworks();
        JsonNode one = city(id);
        assertEquals(List.of("bus.zip"), names(one.get("gtfs")));
        assertTrue(one.get("updateError") == null, one.toString());
        assertTrue(!Files.exists(folder.resolve("extra.zip")), "the removed feed's file is deleted");

        // Networks from the configuration file are edited there.
        assertEquals(403, sendForm("PUT", "/networks/columbus", List.<String[]>of(
                new String[] {"name", "x"}), List.of()).statusCode());
    }

    private static JsonNode city (String id) throws Exception {
        for (JsonNode c : get("/cities")) if (c.get("id").asText().equals(id)) return c;
        return null;
    }

    private static List<String> names (JsonNode array) {
        List<String> names = new java.util.ArrayList<>();
        array.forEach(n -> names.add(n.asText()));
        return names;
    }

    @Test
    void badRequestsGetClearErrors () throws Exception {
        HttpResponse<String> outside = post("/isochrone", "{\"lat\": 30.0, \"lon\": 31.2}");
        assertEquals(400, outside.statusCode());
        assertTrue(outside.body().contains("outside"));
        HttpResponse<String> times = post("/isochrone",
                "{\"lat\": %f, \"lon\": %f, \"fromTime\": \"09:00\", \"toTime\": \"08:00\"}".formatted(ORIGIN_LAT, ORIGIN_LON));
        assertEquals(400, times.statusCode());
        HttpResponse<String> city = post("/isochrone", "{\"city\": \"nowhere\", \"lat\": 0, \"lon\": 0}");
        assertEquals(400, city.statusCode());
    }

    @Test
    void aSecondStartLoadsTheSavedNetwork () throws Exception {
        File[] saved = tempDir.resolve("cache").toFile().listFiles((dir, name) -> name.startsWith("columbus_") && name.endsWith(".dat"));
        assertEquals(1, saved.length);
        long modified = saved[0].lastModified();
        int otherPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            otherPort = socket.getLocalPort();
        }
        String config = """
                {"port": %d, "cacheDirectory": "cache", "cities": [{"id": "columbus", "osm": "columbus.osm.pbf",
                 "gtfs": ["bus.zip"], "network": { "continuousStopSpacingMeters": 50 }, "defaultDate": "2026-06-03"}]}
                """.formatted(otherPort);
        EngineService second = startService(config);
        try {
            assertEquals(CityNetwork.Status.READY, second.city("columbus").status());
            assertEquals(service.city("columbus").key(), second.city("columbus").key());
            assertEquals(modified, saved[0].lastModified(), "the saved network was reused, not rebuilt");
        } finally {
            second.stop();
        }
    }

    private static JsonNode get (String path) throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JsonUtilities.objectMapper.readTree(response.body());
    }

    private static HttpResponse<String> delete (String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** POST a multipart form: text fields as {name, value} and files as {name, Path}. */
    private static HttpResponse<String> postForm (String path, List<String[]> fields, List<Object[]> files)
            throws Exception {
        return sendForm("POST", path, fields, files);
    }

    private static HttpResponse<String> sendForm (String method, String path, List<String[]> fields,
                                                  List<Object[]> files) throws Exception {
        String boundary = "----tfc" + System.nanoTime();
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        for (String[] f : fields) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f[0] + "\"\r\n\r\n" + f[1]
                    + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        for (Object[] f : files) {
            Path file = (Path) f[1];
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f[0] + "\"; filename=\""
                    + file.getFileName() + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            body.write(Files.readAllBytes(file));
            body.write("\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post (String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void zip (Path sourceDir, Path target) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(target.toFile()))) {
            for (File file : sourceDir.toFile().listFiles()) {
                if (!file.isFile() || !file.getName().endsWith(".txt") || file.getName().equals("description.txt")) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(file.getName()));
                Files.copy(file.toPath(), zip);
                zip.closeEntry();
            }
            // A flat GTFS fare of USD 2 on the feed's one route.
            zip.putNextEntry(new ZipEntry("fare_attributes.txt"));
            zip.write("fare_id,price,currency_type,payment_method,transfers,transfer_duration\nF1,2.00,USD,0,0,\n"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("fare_rules.txt"));
            zip.write("fare_id,route_id\nF1,R\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
