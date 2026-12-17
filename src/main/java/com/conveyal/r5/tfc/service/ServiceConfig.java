package com.conveyal.r5.tfc.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration of the engine service, read from a JSON file. For example:
 * <pre>
 * {
 *   "port": 7070,
 *   "cacheDirectory": "D:/tfc-engine/cache",
 *   "cities": [{
 *     "id": "cairo",
 *     "name": "Greater Cairo",
 *     "osm": "D:/data/GCR.osm.pbf",
 *     "gtfs": ["D:/data/metro.zip", "D:/data/bus.zip"],
 *     "network": { "continuousStopSpacingMeters": 100 },
 *     "defaultDate": "2026-06-03",
 *     "fares": { "defaultFareByAgency": { "NAT": 20.0 }, "defaultFare": 10.0 }
 *   }]
 * }
 * </pre>
 * Paths may be absolute or relative to the configuration file.
 */
public class ServiceConfig {

    public int port = 7070;

    /** Where built networks are saved, so that later starts load them instead of building again. */
    public String cacheDirectory = "cache";

    /** Origins allowed to call the service from a browser (CORS). "*" allows any. */
    public String allowedOrigin = "*";

    /** Optional directory of static files (the web interface) served at the root path. */
    public String webDirectory;

    /**
     * Whether networks can be added from the interface by uploading an OSM extract and GTFS feeds. Their files and
     * settings are kept in the "added" folder of the cache directory and reloaded at every start.
     */
    public boolean allowAddingNetworks = true;

    /** Results kept in memory for repeated identical requests. */
    public int resultCacheSize = 32;

    public List<CityConfig> cities = new ArrayList<>();

    public static class CityConfig {
        /** Short identifier used in requests, such as "cairo". */
        public String id;
        public String name;
        /** Notes shown with every result, such as which fares are placeholders. */
        public String notes;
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
        /** Settings of the GTFS fare calculator for this city. */
        public FareConfig fares = new FareConfig();
    }

    /** Settings of {@link com.conveyal.r5.analyst.fare.GtfsFareRulesCalculator}, in currency units such as EGP. */
    public static class FareConfig {
        public String currency = "EGP";
        public int fareUnitsPerCurrencyUnit = 100;
        public Map<String, Double> defaultFareByAgency = new HashMap<>();
        /** Fare for rides no GTFS fare covers and whose agency has no default. Null means such rides are free. */
        public Double defaultFare;
    }
}
