package com.conveyal.r5.tfc.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration of the engine service, read from a JSON file. For example:
 * <pre>
 * {
 *   "port": 7070,
 *   "cacheDirectory": "D:/tfc-engine/cache",
 *   "cities": [{
 *     "id": "cairo",
 *     "name": "Greater Cairo",
 *     "osm": "D:/data/region.osm.pbf",
 *     "gtfs": ["D:/data/rail.zip", "D:/data/bus.zip"],
 *     "network": { "continuousStopSpacingMeters": 100 },
 *     "defaultDate": "2026-06-03"
 *   }]
 * }
 * </pre>
 * Paths may be absolute or relative to the configuration file. Fares come only from the feeds' GTFS fare rules
 * (fare_attributes.txt and fare_rules.txt); rides that no fare applies to cost nothing.
 */
public class ServiceConfig {

    public int port = 7070;

    /** Where built networks are saved, so that later starts load them instead of building again. */
    public String cacheDirectory = "cache";

    /** Origins allowed to call the service from a browser (CORS). "*" allows any. */
    public String allowedOrigin = "*";

    /** Optional directory of static files (the web interface) served at the root path, relative to this file. */
    public String webDirectory;

    /**
     * Whether networks can be added from the interface by uploading an OSM extract and GTFS feeds. Their files and
     * settings are kept in the "added" folder of the cache directory and reloaded at every start.
     */
    public boolean allowAddingNetworks = true;

    /**
     * Network address to listen on. The default answers only this computer. Use "0.0.0.0" to answer other computers
     * too, but only on a network you trust: the service has no sign-in, and anyone who can reach it can add, edit
     * and remove networks unless allowAddingNetworks is false.
     */
    public String host = "127.0.0.1";

    /** Results kept in memory for repeated identical requests. */
    public int resultCacheSize = 32;

    public List<CityConfig> cities = new ArrayList<>();

    public static class CityConfig {
        /** Short identifier used in requests, such as "cairo". */
        public String id;
        public String name;
        /** OpenStreetMap extract (.pbf). */
        public String osm;
        /** GTFS feeds (.zip). */
        public List<String> gtfs = new ArrayList<>();
        /** R5 network build settings (TransportNetworkConfig), for example continuousStopSpacingMeters. */
        public JsonNode network;
        /**
         * Service date used when a request gives none, as yyyy-mm-dd. It must fall within the feeds' calendars. If
         * missing, the date on which the most services run is used.
         */
        public String defaultDate;
        /**
         * Area to give results for, as [west, south, east, north] in degrees. By default every transit stop with a
         * margin for walking.
         */
        public List<Double> analysisBounds;
    }
}
