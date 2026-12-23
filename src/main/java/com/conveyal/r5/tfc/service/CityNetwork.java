package com.conveyal.r5.tfc.service;

import com.conveyal.gtfs.model.Service;
import com.conveyal.r5.SoftwareVersion;
import com.conveyal.r5.analyst.fare.EstimatedRouteFares;
import com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator;
import com.conveyal.r5.kryo.KryoNetworkSerializer;
import com.conveyal.r5.tfc.service.ServiceConfig.CityConfig;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TransportNetwork;
import com.conveyal.r5.transit.TripPattern;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.conveyal.r5.streets.VertexStore.fixedDegreesToFloating;

/**
 * The R5 network of one city, built from its OSM and GTFS files or loaded from the cache. Networks are cached under a
 * key made from the input files' contents, the build settings and R5's network format version, so a change to any of
 * them builds a new network. The R5 commit that built a saved network is recorded beside it; code changes that alter
 * how networks are built without changing the format version need the cache cleared by hand.
 */
public class CityNetwork {

    private static final Logger LOG = LoggerFactory.getLogger(CityNetwork.class);

    public enum Status { WAITING, BUILDING, LOADING, READY, FAILED }

    public final CityConfig config;
    private final Path baseDirectory;
    private final Path cacheDirectory;

    private volatile Status status = Status.WAITING;
    private volatile String error;
    private volatile TransportNetwork network;
    private volatile String key;
    private volatile Map<String, String> inputHashes;
    private volatile Instant readySince;
    private volatile long secondsToReady;
    private volatile Envelope analysisEnvelope;
    private volatile String builtByCommit;
    private volatile String suggestedDate;
    private volatile List<GtfsFareRulesCalculator.FeedFares> feedFares;
    /** The number of routes of each feed (by feed ID) where hail-and-ride is allowed; feeds without any are left out. */
    private volatile Map<String, Integer> hailAndRideRoutes = Map.of();

    /** Fares estimated for routes no GTFS fare covers, used in every fare-aware calculation. */
    private volatile EstimatedRouteFares estimatedFares = EstimatedRouteFares.NONE;
    /** Stops not linked to any street, a sign that the street map does not cover the whole area. */
    private volatile int unlinkedStops;
    /** A new version of this network being built after an edit; this one is used until it is ready. */
    volatile CityNetwork update;
    /** Why the last edit could not be built, if it could not. */
    volatile String updateError;
    /** Whether the network was added through the interface (and can be removed there) rather than configured. */
    final boolean added;

    public CityNetwork (CityConfig config, Path baseDirectory, Path cacheDirectory) {
        this(config, baseDirectory, cacheDirectory, false);
    }

    CityNetwork (CityConfig config, Path baseDirectory, Path cacheDirectory, boolean added) {
        this.added = added;
        this.config = config;
        this.baseDirectory = baseDirectory;
        this.cacheDirectory = cacheDirectory;
    }

    /** Build or load the network. Meant to run once, on a background thread. */
    public void prepare () {
        long start = System.nanoTime();
        try {
            status = Status.LOADING;
            Path osm = resolve(config.osm);
            List<Path> gtfs = new ArrayList<>();
            for (String feed : config.gtfs) gtfs.add(resolve(feed));
            String networkJson = config.network == null ? null : config.network.toString();

            Map<String, String> hashes = new LinkedHashMap<>();
            hashes.put(osm.getFileName().toString(), sha256(osm));
            for (Path feed : gtfs) hashes.put(feed.getFileName().toString(), sha256(feed));
            inputHashes = hashes;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> e : hashes.entrySet()) update(digest, e.getKey() + "=" + e.getValue());
            update(digest, "network=" + networkJson);
            update(digest, "format=" + KryoNetworkSerializer.NETWORK_FORMAT_VERSION);
            key = HexFormat.of().formatHex(digest.digest()).substring(0, 16);

            File cached = cacheDirectory.resolve(config.id + "_" + key + ".dat").toFile();
            TransportNetwork loaded;
            if (cached.exists()) {
                LOG.info("Loading the {} network from {}", config.id, cached);
                // The saved network includes its distance tables and linked grid, as R5's own network cache assumes.
                loaded = KryoNetworkSerializer.read(cached);
            } else {
                status = Status.BUILDING;
                LOG.info("Building the {} network (key {}); this can take several minutes", config.id, key);
                List<String> feeds = gtfs.stream().map(Path::toString).toList();
                loaded = TransportNetwork.fromFiles(osm.toString(), feeds, networkJson);
                Files.createDirectories(cacheDirectory);
                File partial = new File(cached.getPath() + ".partial");
                KryoNetworkSerializer.write(loaded, partial);
                Files.move(partial.toPath(), cached.toPath());
                Files.writeString(builtByFile(cached), SoftwareVersion.instance.commit + "\n");
                LOG.info("Saved the {} network to {}", config.id, cached);
            }
            analysisEnvelope = analysisEnvelope(loaded);
            if (config.defaultDate == null) suggestedDate = busiestDate(loaded);
            feedFares = GtfsFareRulesCalculator.faresByFeed(loaded.transitLayer);
            hailAndRideRoutes = hailAndRideRoutesByFeed(loaded.transitLayer);
            estimatedFares = EstimatedRouteFares.of(loaded.transitLayer);
            estimatedFares.routesByFeed.forEach((feed, n) -> LOG.info("{}: estimated fares for {} routes of {}",
                    config.id, n, feed));
            int unlinked = 0;
            for (int s = 0; s < loaded.transitLayer.getStopCount(); s++) {
                if (loaded.transitLayer.streetVertexForStop.get(s) < 0) unlinked++;
            }
            unlinkedStops = unlinked;
            if (unlinked > 0) LOG.warn("{} stops of {} are not near any street in the map", unlinked, config.id);
            Path builtBy = builtByFile(cached);
            builtByCommit = Files.exists(builtBy) ? Files.readString(builtBy).trim() : null;
            network = loaded;
            secondsToReady = (System.nanoTime() - start) / 1_000_000_000;
            readySince = Instant.now();
            status = Status.READY;
            LOG.info("The {} network is ready after {} s: {} stops", config.id, secondsToReady,
                    loaded.transitLayer.getStopCount());
        } catch (Throwable t) {
            LOG.error("Could not prepare the {} network", config.id, t);
            error = t.toString();
            status = Status.FAILED;
        }
    }

    /**
     * The area results are given for: the configured bounds, or else every transit stop with a margin for walking at
     * either end, within the street network. The OSM extract often reaches well beyond the transit network, and cells
     * out there could only be reached on foot from an origin near them.
     */
    private Envelope analysisEnvelope (TransportNetwork n) {
        Envelope streets = n.streetLayer.envelope;
        if (config.analysisBounds != null && config.analysisBounds.size() == 4) {
            List<Double> b = config.analysisBounds;
            Envelope e = new Envelope(b.get(0), b.get(2), b.get(1), b.get(3));
            return e.intersection(streets);
        }
        Envelope stops = new Envelope();
        for (int s = 0; s < n.transitLayer.getStopCount(); s++) {
            Coordinate c = n.transitLayer.getCoordinateForStopFixed(s);
            if (c != null) stops.expandToInclude(fixedDegreesToFloating(c.x), fixedDegreesToFloating(c.y));
        }
        if (stops.isNull()) return streets;
        double marginLat = MARGIN_METERS / 111_000.0;
        double marginLon = marginLat / Math.cos(Math.toRadians(stops.centre().y));
        stops.expandBy(marginLon, marginLat);
        return stops.intersection(streets);
    }

    /**
     * The date on which the most services run, within the feeds' calendars (at most two years from the first date),
     * the earliest if several tie. Used when the configuration gives no default date.
     */
    static String busiestDate (TransportNetwork n) {
        LocalDate first = null, last = null;
        for (Service service : n.transitLayer.services) {
            if (service.calendar != null) {
                first = earlier(first, date(service.calendar.start_date));
                last = later(last, date(service.calendar.end_date));
            }
            for (LocalDate d : service.calendar_dates.keySet()) {
                first = earlier(first, d);
                last = later(last, d);
            }
        }
        if (first == null) return LocalDate.now().toString();
        if (last.isAfter(first.plusYears(2))) last = first.plusYears(2);
        LocalDate best = first;
        int most = -1;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            int active = n.transitLayer.getActiveServicesForDate(d).cardinality();
            if (active > most) {
                most = active;
                best = d;
            }
        }
        return best.toString();
    }

    private static LocalDate date (int yyyymmdd) {
        return LocalDate.of(yyyymmdd / 10000, yyyymmdd / 100 % 100, yyyymmdd % 100);
    }

    private static LocalDate earlier (LocalDate a, LocalDate b) { return a == null || b.isBefore(a) ? b : a; }

    private static LocalDate later (LocalDate a, LocalDate b) { return a == null || b.isAfter(a) ? b : a; }

    /** Margin around the transit stops: about half an hour's walk. */
    static final double MARGIN_METERS = 2_500;

    private static Path builtByFile (File cached) {
        return Path.of(cached.getPath().replace(".dat", ".commit.txt"));
    }

    private Path resolve (String path) {
        if (path == null) throw new IllegalArgumentException("Missing input file in the configuration of " + config.id);
        Path p = baseDirectory.resolve(path);
        if (!Files.exists(p)) throw new IllegalArgumentException("Input file not found: " + p);
        return p;
    }

    private static String sha256 (Path file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1 << 20];
        try (InputStream in = Files.newInputStream(file)) {
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void update (MessageDigest digest, String text) {
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    public Status status () { return status; }
    String describeError () { return error; }
    public TransportNetwork network () { return network; }
    public String key () { return key; }
    public Envelope analysisEnvelope () { return analysisEnvelope; }

    /** The configured default date or, failing that, the busiest date in the feeds (once the network is ready). */
    public String defaultDate () { return config.defaultDate != null ? config.defaultDate : suggestedDate; }

    /** The IDs of the network's feeds (empty until it is ready). */
    public java.util.Set<String> feedIds () {
        java.util.Set<String> ids = new java.util.TreeSet<>();
        List<GtfsFareRulesCalculator.FeedFares> fares = feedFares;
        if (fares != null) for (GtfsFareRulesCalculator.FeedFares f : fares) ids.add(f.feedId);
        return ids;
    }

    /** Fares estimated for routes no GTFS fare covers. */
    EstimatedRouteFares estimatedFares () {
        return estimatedFares;
    }

    /** The IDs of the feeds with hail-and-ride on some route, which can be switched off per request. */
    public java.util.Set<String> hailAndRideFeeds () {
        return new java.util.TreeSet<>(hailAndRideRoutes.keySet());
    }

    private static Map<String, Integer> hailAndRideRoutesByFeed (TransitLayer transitLayer) {
        Map<String, java.util.Set<Integer>> routes = new java.util.TreeMap<>();
        for (TripPattern pattern : transitLayer.tripPatterns) {
            if (pattern.hopPointStops == null) continue;
            routes.computeIfAbsent(TransitLayer.feedIdOfRoute(pattern.routeId), k -> new java.util.HashSet<>())
                    .add(pattern.routeIndex);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        routes.forEach((feed, r) -> counts.put(feed, r.size()));
        return counts;
    }

    /** A summary for /health and /cities. */
    public Map<String, Object> describe () {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", config.id);
        d.put("name", config.name);
        d.put("status", status);
        if (error != null) d.put("error", error);
        d.put("networkKey", key);
        d.put("networkBuiltByCommit", builtByCommit);
        d.put("inputs", inputHashes);
        d.put("networkSettings", config.network);
        d.put("added", added);
        d.put("defaultDate", defaultDate());
        d.put("configuredDefaultDate", config.defaultDate);
        d.put("osm", config.osm);
        d.put("gtfs", config.gtfs);
        CityNetwork u = update;
        if (u != null) d.put("update", Map.of("status", u.status(), "name", u.config.name));
        if (updateError != null) d.put("updateError", updateError);
        List<GtfsFareRulesCalculator.FeedFares> fares = feedFares;
        if (fares != null) {
            d.put("feeds", fares);
            java.util.Set<String> currencies = new java.util.TreeSet<>();
            for (GtfsFareRulesCalculator.FeedFares f : fares) currencies.addAll(f.currencies);
            // One currency for display; null if the feeds have no fares or disagree (then shown as plain numbers).
            d.put("currency", currencies.size() == 1 ? currencies.iterator().next() : null);
            d.put("currencies", currencies);
        }
        d.put("fareUnitsPerCurrencyUnit", 100);
        d.put("hailAndRideRoutes", hailAndRideRoutes);
        d.put("estimatedFareRoutes", estimatedFares.routesByFeed);
        d.put("fareEstimates", estimatedFares.methodByFeedAndAgency);
        TransportNetwork n = network;
        if (n != null) {
            d.put("stops", n.transitLayer.getStopCount());
            d.put("unlinkedStops", unlinkedStops);
            d.put("patterns", n.transitLayer.tripPatterns.size());
            Envelope env = analysisEnvelope;
            d.put("bounds", List.of(env.getMinX(), env.getMinY(), env.getMaxX(), env.getMaxY()));
            d.put("readySince", readySince.toString());
            d.put("secondsToReady", secondsToReady);
        }
        return d;
    }
}
