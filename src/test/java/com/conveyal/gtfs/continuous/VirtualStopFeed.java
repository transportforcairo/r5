package com.conveyal.gtfs.continuous;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/// Test helper that turns a GTFS feed with continuous stopping into the "virtual stop" baseline: each hop that allows
/// continuous pick-up or drop-off is replaced by a run of ordinary stops at most a given distance apart, with times
/// interpolated linearly by distance, and the continuous_pickup and continuous_drop_off columns are removed. Routing on
/// the copy should converge on native continuous stopping as the spacing shrinks.
///
/// This works on folders of plain-text fixtures, not general GTFS: fields must not contain commas or quotes, stop times
/// must have arrival and departure times, and virtual stops are placed on the straight line between the two stops of
/// a hop rather than along the shape. That is enough for small synthetic test feeds with straight shapes.
public final class VirtualStopFeed {

    private static final double EARTH_RADIUS_METERS = 6_371_000;

    /// GTFS code for "no continuous stopping", the default when a value is blank in both stop_times.txt and routes.txt.
    private static final String NO_CONTINUOUS_STOPPING = "1";

    private VirtualStopFeed () { }

    /// Write the virtual-stop copy of the feed in sourceDir to targetDir.
    /// @return the number of virtual stops created
    public static int write (Path sourceDir, Path targetDir, double maxSpacingMeters) throws IOException {
        Files.createDirectories(targetDir);
        Table stops = Table.read(sourceDir.resolve("stops.txt"));
        Table routes = Table.read(sourceDir.resolve("routes.txt"));
        Table trips = Table.read(sourceDir.resolve("trips.txt"));
        Table stopTimes = Table.read(sourceDir.resolve("stop_times.txt"));

        Map<String, double[]> stopCoordinates = new LinkedHashMap<>();
        for (String[] stop : stops.rows) {
            stopCoordinates.put(stops.get(stop, "stop_id"), new double[] {
                    Double.parseDouble(stops.get(stop, "stop_lat")), Double.parseDouble(stops.get(stop, "stop_lon"))
            });
        }
        Map<String, String[]> routeForTrip = new LinkedHashMap<>();
        Map<String, String[]> routeById = new LinkedHashMap<>();
        routes.rows.forEach(r -> routeById.put(routes.get(r, "route_id"), r));
        trips.rows.forEach(t -> routeForTrip.put(trips.get(t, "trip_id"), routeById.get(trips.get(t, "route_id"))));

        Map<String, List<String[]>> stopTimesForTrip = stopTimes.rows.stream().collect(Collectors.groupingBy(
                st -> stopTimes.get(st, "trip_id"), LinkedHashMap::new, Collectors.toList()));

        List<String> newStopRows = new ArrayList<>();
        List<String> newStopTimeRows = new ArrayList<>();
        for (Map.Entry<String, List<String[]>> entry : stopTimesForTrip.entrySet()) {
            String tripId = entry.getKey();
            String[] route = routeForTrip.get(tripId);
            List<String[]> tripStopTimes = entry.getValue();
            tripStopTimes.sort(Comparator.comparingInt(st -> Integer.parseInt(stopTimes.get(st, "stop_sequence"))));
            int sequence = 1;
            for (int i = 0; i < tripStopTimes.size(); i++) {
                String[] st = tripStopTimes.get(i);
                newStopTimeRows.add(stopTimeRow(tripId, stopTimes.get(st, "arrival_time"),
                        stopTimes.get(st, "departure_time"), stopTimes.get(st, "stop_id"), sequence++,
                        stopTimes.get(st, "pickup_type"), stopTimes.get(st, "drop_off_type")));
                if (i == tripStopTimes.size() - 1) break;
                boolean pickup = allowsContinuousStopping(resolve(stopTimes.get(st, "continuous_pickup"),
                        routes.get(route, "continuous_pickup")));
                boolean dropOff = allowsContinuousStopping(resolve(stopTimes.get(st, "continuous_drop_off"),
                        routes.get(route, "continuous_drop_off")));
                if (!pickup && !dropOff) continue;
                // Replace the continuous hop with evenly spaced virtual stops.
                String[] next = tripStopTimes.get(i + 1);
                String fromStop = stopTimes.get(st, "stop_id");
                String toStop = stopTimes.get(next, "stop_id");
                double[] from = stopCoordinates.get(fromStop);
                double[] to = stopCoordinates.get(toStop);
                int nIntervals = (int) Math.ceil(distanceMeters(from, to) / maxSpacingMeters);
                int departure = parseTime(stopTimes.get(st, "departure_time"));
                int arrival = parseTime(stopTimes.get(next, "arrival_time"));
                for (int v = 1; v < nIntervals; v++) {
                    double fraction = (double) v / nIntervals;
                    String stopId = String.format("V_%s_%s_%03d", fromStop, toStop, v);
                    if (!stopCoordinates.containsKey(stopId)) {
                        double lat = from[0] + fraction * (to[0] - from[0]);
                        double lon = from[1] + fraction * (to[1] - from[1]);
                        stopCoordinates.put(stopId, new double[] {lat, lon});
                        newStopRows.add(String.format("%s,%s,%.7f,%.7f", stopId, stopId, lat, lon));
                    }
                    String time = formatTime((int) Math.round(departure + fraction * (arrival - departure)));
                    newStopTimeRows.add(stopTimeRow(tripId, time, time, stopId, sequence++,
                            pickup ? "0" : "1", dropOff ? "0" : "1"));
                }
            }
        }

        // Copy every file, then overwrite the tables that change.
        try (Stream<Path> files = Files.list(sourceDir)) {
            for (Path file : files.collect(Collectors.toList())) {
                Files.copy(file, targetDir.resolve(file.getFileName().toString()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        List<String> stopLines = new ArrayList<>();
        stopLines.add("stop_id,stop_name,stop_lat,stop_lon");
        for (String[] stop : stops.rows) {
            stopLines.add(String.join(",", stops.get(stop, "stop_id"), stops.get(stop, "stop_name"),
                    stops.get(stop, "stop_lat"), stops.get(stop, "stop_lon")));
        }
        stopLines.addAll(newStopRows);
        Files.write(targetDir.resolve("stops.txt"), stopLines, StandardCharsets.UTF_8);

        List<String> stopTimeLines = new ArrayList<>();
        stopTimeLines.add("trip_id,arrival_time,departure_time,stop_id,stop_sequence,pickup_type,drop_off_type");
        stopTimeLines.addAll(newStopTimeRows);
        Files.write(targetDir.resolve("stop_times.txt"), stopTimeLines, StandardCharsets.UTF_8);

        Files.write(targetDir.resolve("routes.txt"), routes.withoutColumns("continuous_pickup", "continuous_drop_off"),
                StandardCharsets.UTF_8);
        return newStopRows.size();
    }

    private static String stopTimeRow (String tripId, String arrival, String departure, String stopId, int sequence,
                                       String pickupType, String dropOffType) {
        return String.join(",", tripId, arrival, departure, stopId, Integer.toString(sequence), pickupType,
                dropOffType);
    }

    /// Apply the route's value when the stop time's value is blank, and "no continuous stopping" if both are blank.
    private static String resolve (String stopTimeValue, String routeValue) {
        if (!stopTimeValue.isEmpty()) return stopTimeValue;
        if (!routeValue.isEmpty()) return routeValue;
        return NO_CONTINUOUS_STOPPING;
    }

    private static boolean allowsContinuousStopping (String gtfsCode) {
        return !NO_CONTINUOUS_STOPPING.equals(gtfsCode);
    }

    /// Equirectangular approximation, accurate to well under a metre over the short hops in test feeds.
    static double distanceMeters (double[] fromLatLon, double[] toLatLon) {
        double meanLat = Math.toRadians((fromLatLon[0] + toLatLon[0]) / 2);
        double dy = Math.toRadians(toLatLon[0] - fromLatLon[0]);
        double dx = Math.toRadians(toLatLon[1] - fromLatLon[1]) * Math.cos(meanLat);
        return EARTH_RADIUS_METERS * Math.sqrt(dx * dx + dy * dy);
    }

    static int parseTime (String hhmmss) {
        String[] parts = hhmmss.trim().split(":");
        return Integer.parseInt(parts[0]) * 3600 + Integer.parseInt(parts[1]) * 60 + Integer.parseInt(parts[2]);
    }

    static String formatTime (int seconds) {
        return String.format("%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    /// A CSV table without quoting, read into memory. Missing columns read as empty strings.
    private static class Table {
        final List<String> header;
        final List<String[]> rows = new ArrayList<>();

        private Table (List<String> header) {
            this.header = header;
        }

        static Table read (Path file) throws IOException {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            Table table = new Table(List.of(lines.get(0).trim().split(",", -1)));
            for (String line : lines.subList(1, lines.size())) {
                if (!line.isBlank()) table.rows.add(line.trim().split(",", -1));
            }
            return table;
        }

        String get (String[] row, String column) {
            int index = header.indexOf(column);
            return (index < 0 || index >= row.length) ? "" : row[index].trim();
        }

        List<String> withoutColumns (String... columns) {
            List<String> drop = List.of(columns);
            List<String> kept = header.stream().filter(c -> !drop.contains(c)).collect(Collectors.toList());
            List<String> lines = new ArrayList<>();
            lines.add(String.join(",", kept));
            for (String[] row : rows) {
                lines.add(kept.stream().map(c -> get(row, c)).collect(Collectors.joining(",")));
            }
            return lines;
        }
    }
}
