package com.conveyal.r5.tfc.service;

import com.conveyal.r5.SoftwareVersion;
import com.conveyal.r5.common.JsonUtilities;
import com.conveyal.r5.tfc.service.ServiceConfig.CityConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import spark.Request;
import spark.Response;
import spark.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * TfC's engine service. Endpoints:
 * <ul>
 *     <li>GET /health: service status, R5 version and the state of each city's network;</li>
 *     <li>GET /cities: the configured cities, their networks, default dates and fare settings;</li>
 *     <li>POST /isochrone: travel times from one origin to every grid cell, per fare cap (see
 *     {@link IsochroneRequest});</li>
 *     <li>POST /routes: the route options between two places, with their legs, travel times and fares (see
 *     {@link RoutesRequest});</li>
 *     <li>POST /networks: add a network from an uploaded OSM extract and GTFS feeds (multipart form: name, osm, gtfs
 *     (one or more), and optionally continuousStopSpacingMeters and defaultDate);</li>
 *     <li>PUT /networks/:id: edit a network added that way (multipart form: name, keepGtfs (each feed file to
 *     keep), gtfs (feeds to add), osm (a new street map, or none to keep it), continuousStopSpacingMeters and
 *     defaultDate). The network is built again in the background; the current version answers requests until the
 *     new one is ready, and stays if the new one fails;</li>
 *     <li>DELETE /networks/:id: remove a network added that way, with its files.</li>
 * </ul>
 * "City" in the request fields and in /cities means one of these networks.
 * Networks are built or loaded in the background when the service starts; requests for a city whose network is not
 * ready get HTTP 503. One routing request runs at a time (each already uses every processor core); others wait.
 */
public class EngineService {

    private static final Logger LOG = LoggerFactory.getLogger(EngineService.class);
    private static final ObjectMapper JSON = JsonUtilities.objectMapper;

    private final ServiceConfig config;
    private final Map<String, CityNetwork> cities = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private final Path baseDirectory;
    private final Path cacheDirectory;
    /** Builds and loads networks one at a time, as each can need most of the memory. */
    private final java.util.concurrent.ExecutorService builder = java.util.concurrent.Executors.newSingleThreadExecutor(
            r -> {
                Thread t = new Thread(r, "network-preparation");
                t.setDaemon(true);
                return t;
            });
    private final ReentrantLock routingLock = new ReentrantLock(true);
    private final Map<String, String> resultCache;
    private Service http;

    public EngineService (ServiceConfig config, Path baseDirectory) {
        this.config = config;
        this.baseDirectory = baseDirectory;
        Path cache = baseDirectory.resolve(config.cacheDirectory);
        this.cacheDirectory = cache;
        for (CityConfig city : config.cities) {
            if (city.id == null || cities.containsKey(city.id)) {
                throw new IllegalArgumentException("Every city needs a distinct id.");
            }
            cities.put(city.id, new CityNetwork(city, baseDirectory, cache));
        }
        for (CityNetwork added : AddedNetworks.load(cache)) {
            if (cities.containsKey(added.config.id)) LOG.warn("Ignoring added network {}: id in use", added.config.id);
            else cities.put(added.config.id, added);
        }
        int size = Math.max(0, config.resultCacheSize);
        resultCache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry (Map.Entry<String, String> eldest) {
                return size() > size;
            }
        };
    }

    public static void main (String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: EngineService <configuration.json>");
            System.exit(2);
        }
        Path configFile = Path.of(args[0]).toAbsolutePath();
        ServiceConfig config = JsonUtilities.lenientObjectMapper.readValue(configFile.toFile(), ServiceConfig.class);
        EngineService service = new EngineService(config, configFile.getParent());
        service.start();
        service.prepareNetworks();
    }

    /** Start answering HTTP requests. */
    public void start () {
        http = Service.ignite().ipAddress(config.host).port(config.port);
        if (config.webDirectory != null) {
            Path web = baseDirectory.resolve(config.webDirectory).toAbsolutePath().normalize();
            if (Files.isDirectory(web)) http.staticFiles.externalLocation(web.toString());
            else LOG.warn("Web directory {} not found; the interface will not be served.", web);
        }
        http.before((req, res) -> {
            res.header("Access-Control-Allow-Origin", config.allowedOrigin);
            res.header("Access-Control-Allow-Headers", "Content-Type");
            res.header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        });
        http.options("/*", (req, res) -> "");
        http.get("/health", (req, res) -> json(res, health()));
        http.get("/cities", (req, res) -> json(res, networks().stream().map(CityNetwork::describe).toList()));
        http.post("/networks", this::addNetwork);
        http.delete("/networks/:id", this::removeNetwork);
        http.put("/networks/:id", this::editNetwork);
        http.post("/isochrone", this::isochrone);
        http.post("/routes", this::routes);
        http.exception(IllegalArgumentException.class, (e, req, res) -> error(res, 400, e.getMessage()));
        http.exception(Exception.class, (e, req, res) -> {
            LOG.error("Request failed", e);
            error(res, 500, e.toString());
        });
        http.init();
        http.awaitInitialization();
        LOG.info("TfC engine service listening on port {}", config.port);
    }

    /** Build or load every network, one after another, on a background thread. */
    public void prepareNetworks () {
        for (CityNetwork city : networks()) builder.submit(city::prepare);
    }

    /** Wait until every network queued so far has been built or loaded, or failed. */
    void awaitNetworks () throws Exception {
        builder.submit(() -> { }).get();
    }

    public void stop () {
        if (http != null) {
            http.stop();
        }
        builder.shutdownNow();
    }

    private List<CityNetwork> networks () {
        synchronized (cities) {
            return new ArrayList<>(cities.values());
        }
    }

    private Object addNetwork (Request req, Response res) throws Exception {
        if (!config.allowAddingNetworks) {
            return error(res, 403, "Adding networks is turned off in this service's configuration.");
        }
        CityConfig added = AddedNetworks.receive(req, cacheDirectory, cities.keySet());
        CityNetwork city = new CityNetwork(added, AddedNetworks.directory(cacheDirectory, added.id), cacheDirectory,
                true);
        cities.put(added.id, city);
        builder.submit(city::prepare);
        LOG.info("Added network {} ({}); queued for building", added.id, added.name);
        res.status(201);
        return json(res, city.describe());
    }

    private Object removeNetwork (Request req, Response res) throws Exception {
        String id = req.params("id");
        CityNetwork city = cities.get(id);
        if (city == null) throw new IllegalArgumentException("Unknown network " + id);
        if (!city.added) {
            return error(res, 403, "The " + id + " network is set in the service's configuration file; remove it there.");
        }
        CityNetwork.Status status = city.status();
        if (status == CityNetwork.Status.BUILDING || status == CityNetwork.Status.LOADING || city.update != null) {
            return error(res, 409, "The " + id + " network is being prepared; remove it once that has finished.");
        }
        routingLock.lock();
        try {
            cities.remove(id);
            synchronized (resultCache) {
                resultCache.clear();
            }
        } finally {
            routingLock.unlock();
        }
        boolean allDeleted = AddedNetworks.delete(cacheDirectory, city);
        LOG.info("Removed network {}", id);
        return json(res, Map.of("removed", id, "filesDeleted", allDeleted));
    }

    private Object editNetwork (Request req, Response res) throws Exception {
        String id = req.params("id");
        CityNetwork city = cities.get(id);
        if (city == null) throw new IllegalArgumentException("Unknown network " + id);
        if (!city.added) {
            return error(res, 403, "The " + id + " network is set in the service's configuration file; edit it there.");
        }
        synchronized (city) {
            CityNetwork.Status status = city.status();
            if (status == CityNetwork.Status.BUILDING || status == CityNetwork.Status.LOADING || city.update != null) {
                return error(res, 409, "The " + id + " network is being prepared; edit it once that has finished.");
            }
            CityConfig edited = AddedNetworks.receiveEdit(req, cacheDirectory, city.config);
            Path folder = AddedNetworks.directory(cacheDirectory, id);
            city.updateError = null;
            if (AddedNetworks.onlyNameChanged(edited, city.config)) {
                AddedNetworks.writeSettings(folder, edited);
                city.config.name = edited.name;
                LOG.info("Renamed network {} to {}", id, edited.name);
                return json(res, city.describe());
            }
            CityNetwork next = new CityNetwork(edited, folder, cacheDirectory, true);
            city.update = next;
            builder.submit(() -> finishEdit(city, next));
            LOG.info("Edited network {}; queued for building", id);
            res.status(202);
            return json(res, city.describe());
        }
    }

    /** Build an edited network; once it is ready, use it in place of the current version and save its settings. */
    private void finishEdit (CityNetwork current, CityNetwork next) {
        String id = current.config.id;
        Path folder = AddedNetworks.directory(cacheDirectory, id);
        next.prepare();
        if (next.status() != CityNetwork.Status.READY) {
            current.updateError = "The edited network could not be built, so the previous version is still used: "
                    + next.describeError();
            current.update = null;
            AddedNetworks.cleanUp(cacheDirectory, current.config, current.key());   // the files of the failed edit
            return;
        }
        try {
            AddedNetworks.writeSettings(folder, next.config);
        } catch (Exception e) {
            LOG.error("Could not save the settings of {}", id, e);
            current.updateError = "The edited network was built but its settings could not be saved: " + e;
            current.update = null;
            return;
        }
        routingLock.lock();
        try {
            cities.replace(id, current, next);
            synchronized (resultCache) {
                resultCache.clear();
            }
        } finally {
            routingLock.unlock();
        }
        current.update = null;
        System.gc();   // lets Windows release the replaced street map's files
        AddedNetworks.cleanUp(cacheDirectory, next.config, next.key());
        LOG.info("The edited {} network is now in use", id);
    }

    CityNetwork city (String id) {
        return cities.get(id);
    }

    private Map<String, Object> health () {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("status", "ok");
        h.put("r5Version", SoftwareVersion.instance.version);
        h.put("r5Commit", SoftwareVersion.instance.commit);
        h.put("r5Branch", SoftwareVersion.instance.branch);
        h.put("processors", Runtime.getRuntime().availableProcessors());
        h.put("maxMemoryMB", Runtime.getRuntime().maxMemory() >> 20);
        List<Map<String, Object>> c = new ArrayList<>();
        for (CityNetwork city : networks()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", city.config.id);
            d.put("status", city.status());
            c.add(d);
        }
        h.put("cities", c);
        h.put("busy", routingLock.isLocked());
        return h;
    }

    private Object isochrone (Request req, Response res) throws Exception {
        IsochroneRequest r = read(req, IsochroneRequest.class);
        CityNetwork city = readyCity(r.city, res);
        if (city == null) return res.body();
        r.city = city.config.id;
        IsochroneComputer.validate(r, city);
        return cached(req, res, "isochrone", city, r, () -> {
            LOG.info("Isochrone from {}, {} in {}, caps {}, {} samples", r.lat, r.lon, r.city, r.fareCaps, r.samples);
            return IsochroneComputer.compute(r, city);
        });
    }

    private Object routes (Request req, Response res) throws Exception {
        RoutesRequest r = read(req, RoutesRequest.class);
        CityNetwork city = readyCity(r.city, res);
        if (city == null) return res.body();
        r.city = city.config.id;
        RouteExplainer.validate(r, city);
        return cached(req, res, "routes", city, r, () -> {
            LOG.info("Routes from {}, {} to {}, {} in {}, fare limit {}", r.fromLat, r.fromLon, r.toLat, r.toLon,
                    r.city, r.maxFare);
            return RouteExplainer.explain(r, city);
        });
    }

    private static <T> T read (Request req, Class<T> type) {
        try {
            return JsonUtilities.lenientObjectMapper.readValue(req.body(), type);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not read the request: " + e.getMessage());
        }
    }

    /** The city named, or the only one; null after writing a 503 response if its network is not ready. */
    private CityNetwork readyCity (String id, Response res) {
        if (id == null) {
            List<CityNetwork> all = networks();
            if (all.size() == 1) id = all.get(0).config.id;
            else throw new IllegalArgumentException("Give the city.");
        }
        CityNetwork city = cities.get(id);
        if (city == null) throw new IllegalArgumentException("Unknown city " + id);
        if (city.status() != CityNetwork.Status.READY) {
            error(res, 503, "The " + id + " network is " + city.status().name().toLowerCase() + "; try again shortly.");
            return null;
        }
        return city;
    }

    /** Answer from memory if the same request was answered before; otherwise compute, one request at a time. */
    private Object cached (Request req, Response res, String kind, CityNetwork city, Object request,
                           java.util.function.Supplier<Object> compute) throws Exception {
        String key = kind + city.key() + JSON.writeValueAsString(request);
        String body;
        synchronized (resultCache) {
            body = resultCache.get(key);
        }
        if (body == null) {
            routingLock.lock();
            try {
                synchronized (resultCache) {
                    body = resultCache.get(key);
                }
                if (body == null) {
                    body = JSON.writeValueAsString(compute.get());
                    synchronized (resultCache) {
                        resultCache.put(key, body);
                    }
                }
            } finally {
                routingLock.unlock();
            }
        }
        res.type("application/json");
        String accept = req.headers("Accept-Encoding");
        if (accept != null && accept.contains("gzip")) res.header("Content-Encoding", "gzip");
        return body;
    }

    private static String json (Response res, Object value) throws Exception {
        res.type("application/json");
        return JSON.writeValueAsString(value);
    }

    private static String error (Response res, int status, String message) {
        res.status(status);
        res.type("application/json");
        try {
            res.body(JSON.writeValueAsString(Map.of("error", message == null ? "error" : message)));
        } catch (Exception e) {
            res.body("{\"error\":\"error\"}");
        }
        return res.body();
    }
}
