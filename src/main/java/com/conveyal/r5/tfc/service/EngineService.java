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
 *     {@link RoutesRequest}).</li>
 * </ul>
 * Networks are built or loaded in the background when the service starts; requests for a city whose network is not
 * ready get HTTP 503. One routing request runs at a time (each already uses every processor core); others wait.
 */
public class EngineService {

    private static final Logger LOG = LoggerFactory.getLogger(EngineService.class);
    private static final ObjectMapper JSON = JsonUtilities.objectMapper;

    private final ServiceConfig config;
    private final Map<String, CityNetwork> cities = new LinkedHashMap<>();
    private final ReentrantLock routingLock = new ReentrantLock(true);
    private final Map<String, String> resultCache;
    private Service http;

    public EngineService (ServiceConfig config, Path baseDirectory) {
        this.config = config;
        Path cache = baseDirectory.resolve(config.cacheDirectory);
        for (CityConfig city : config.cities) {
            if (city.id == null || cities.containsKey(city.id)) {
                throw new IllegalArgumentException("Every city needs a distinct id.");
            }
            cities.put(city.id, new CityNetwork(city, baseDirectory, cache));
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
        http = Service.ignite().port(config.port);
        if (config.webDirectory != null) {
            Path web = Path.of(config.webDirectory).toAbsolutePath();
            if (Files.isDirectory(web)) http.staticFiles.externalLocation(web.toString());
            else LOG.warn("Web directory {} not found; the interface will not be served.", web);
        }
        http.before((req, res) -> {
            res.header("Access-Control-Allow-Origin", config.allowedOrigin);
            res.header("Access-Control-Allow-Headers", "Content-Type");
            res.header("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        });
        http.options("/*", (req, res) -> "");
        http.get("/health", (req, res) -> json(res, health()));
        http.get("/cities", (req, res) -> json(res, cities.values().stream().map(CityNetwork::describe).toList()));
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

    /** Build or load every city's network, one after another, on a background thread. */
    public Thread prepareNetworks () {
        Thread thread = new Thread(() -> cities.values().forEach(CityNetwork::prepare), "network-preparation");
        thread.setDaemon(false);
        thread.start();
        return thread;
    }

    public void stop () {
        if (http != null) {
            http.stop();
        }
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
        for (CityNetwork city : cities.values()) {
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
            if (cities.size() == 1) id = cities.keySet().iterator().next();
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
