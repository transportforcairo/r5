package com.conveyal.r5.tfc.service;

import com.conveyal.r5.common.JsonUtilities;
import com.conveyal.r5.tfc.service.ServiceConfig.CityConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import spark.Request;

import javax.servlet.MultipartConfigElement;
import javax.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Networks added from the interface by uploading an OSM extract and GTFS feeds. Each is kept in its own folder under
 * "added" in the cache directory, holding the uploaded files and a network.json with its settings (the same fields as
 * a city in the service configuration), and is loaded again at every start.
 */
final class AddedNetworks {

    private static final Logger LOG = LoggerFactory.getLogger(AddedNetworks.class);
    private static final String SETTINGS = "network.json";
    private static final String REMOVED = "removed.txt";

    private AddedNetworks () { }

    static Path directory (Path cacheDirectory, String id) {
        return cacheDirectory.resolve("added").resolve(id);
    }

    /** The networks added earlier, from their settings files. */
    static List<CityNetwork> load (Path cacheDirectory) {
        List<CityNetwork> networks = new ArrayList<>();
        Path added = cacheDirectory.resolve("added");
        if (!Files.isDirectory(added)) return networks;
        try (Stream<Path> folders = Files.list(added)) {
            for (Path folder : folders.sorted().toList()) {
                if (Files.exists(folder.resolve(REMOVED)) || folder.getFileName().toString().equals(".incoming")) {
                    try {
                        deleteFolder(folder);
                    } catch (IOException e) {
                        LOG.warn("Could not delete {}", folder, e);
                    }
                    continue;
                }
                Path settings = folder.resolve(SETTINGS);
                if (!Files.exists(settings)) continue;
                try {
                    CityConfig c = JsonUtilities.lenientObjectMapper.readValue(settings.toFile(), CityConfig.class);
                    networks.add(new CityNetwork(c, folder, cacheDirectory, true));
                } catch (IOException e) {
                    LOG.warn("Could not read the added network settings in {}", settings, e);
                }
            }
        } catch (IOException e) {
            LOG.warn("Could not list the added networks in {}", added, e);
        }
        return networks;
    }

    /** Save an uploaded network's files and settings; return its settings. */
    static CityConfig receive (Request req, Path cacheDirectory, Set<String> idsInUse) throws Exception {
        Path incoming = cacheDirectory.resolve("added").resolve(".incoming");
        Files.createDirectories(incoming);
        // Files are written to disk as they arrive rather than held in memory: an OSM extract can be large.
        req.attribute("org.eclipse.jetty.multipartConfig",
                new MultipartConfigElement(incoming.toString(), -1, -1, 1 << 20));

        String name = text(req, "name");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Give the network a name.");
        Part osm = req.raw().getPart("osm");
        if (osm == null || osm.getSize() == 0) {
            throw new IllegalArgumentException("Add an OpenStreetMap extract (.osm.pbf) covering the area.");
        }
        if (!osm.getSubmittedFileName().toLowerCase(Locale.ROOT).endsWith(".pbf")) {
            throw new IllegalArgumentException("The street map must be an OpenStreetMap .pbf extract.");
        }
        List<Part> feeds = new ArrayList<>();
        for (Part part : req.raw().getParts()) {
            if (part.getName().equals("gtfs") && part.getSize() > 0) {
                if (!part.getSubmittedFileName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    throw new IllegalArgumentException("GTFS feeds must be .zip files: " + part.getSubmittedFileName());
                }
                feeds.add(part);
            }
        }
        if (feeds.isEmpty()) throw new IllegalArgumentException("Add at least one GTFS feed (.zip).");

        CityConfig c = new CityConfig();
        c.id = uniqueId(name, idsInUse);
        c.name = name.trim();
        c.notes = blankToNull(text(req, "notes"));
        String date = blankToNull(text(req, "defaultDate"));
        if (date != null) {
            LocalDate.parse(date);
            c.defaultDate = date;
        }
        String currency = blankToNull(text(req, "currency"));
        if (currency != null) c.fares.currency = currency.trim().toUpperCase(Locale.ROOT);
        String fare = blankToNull(text(req, "defaultFare"));
        if (fare != null) {
            double f = Double.parseDouble(fare);
            if (f < 0) throw new IllegalArgumentException("The default fare must not be negative.");
            c.fares.defaultFare = f;
        }
        String spacing = blankToNull(text(req, "continuousStopSpacingMeters"));
        if (spacing != null) {
            double m = Double.parseDouble(spacing);
            if (m < 20 || m > 2000) {
                throw new IllegalArgumentException("The spacing of continuous stopping points must be 20 – 2,000 m.");
            }
            ObjectNode network = JsonUtilities.objectMapper.createObjectNode();
            network.put("continuousStopSpacingMeters", m);
            c.network = network;
        }

        Path folder = directory(cacheDirectory, c.id);
        Files.createDirectories(folder);
        try {
            c.osm = save(osm, folder, "streets.osm.pbf");
            for (int i = 0; i < feeds.size(); i++) c.gtfs.add(save(feeds.get(i), folder, "gtfs" + (i + 1) + ".zip"));
            JsonUtilities.objectMapper.writerWithDefaultPrettyPrinter().writeValue(folder.resolve(SETTINGS).toFile(), c);
        } catch (Exception e) {
            deleteFolder(folder);
            throw e;
        } finally {
            for (Part part : req.raw().getParts()) part.delete();
        }
        return c;
    }

    /**
     * Delete an added network's saved network files and folder. On Windows the street map's MapDB files can stay
     * locked until they are garbage collected; the folder is then marked as removed and deleted at the next start.
     * @return whether everything was deleted now
     */
    static boolean delete (Path cacheDirectory, CityNetwork city) throws IOException {
        String pattern = java.util.regex.Pattern.quote(city.config.id) + "_[0-9a-f]{16}\\.(dat|commit\\.txt)";
        try (Stream<Path> files = Files.list(cacheDirectory)) {
            for (Path f : files.toList()) if (f.getFileName().toString().matches(pattern)) Files.deleteIfExists(f);
        }
        Path folder = directory(cacheDirectory, city.config.id);
        Files.deleteIfExists(folder.resolve(SETTINGS));
        System.gc();
        try {
            deleteFolder(folder);
            return true;
        } catch (IOException e) {
            LOG.info("Some files of {} are still in use; they will be deleted at the next start", city.config.id);
            Files.writeString(folder.resolve(REMOVED), "removed\n");
            return false;
        }
    }

    private static void deleteFolder (Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (Stream<Path> paths = Files.walk(folder)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static String save (Part part, Path folder, String fileName) throws IOException {
        try (InputStream in = part.getInputStream()) {
            Files.copy(in, folder.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
        }
        return fileName;
    }

    private static String text (Request req, String field) throws Exception {
        Part part = req.raw().getPart(field);
        if (part == null) return null;
        try (InputStream in = part.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String blankToNull (String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** A short identifier from the name, such as "alexandria-2"; unique among the networks. */
    static String uniqueId (String name, Set<String> idsInUse) {
        String base = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        if (base.isEmpty()) base = "network";
        if (base.length() > 30) base = base.substring(0, 30);
        String id = base;
        for (int n = 2; idsInUse.contains(id) || id.equals(".incoming"); n++) id = base + "-" + n;
        return id;
    }
}
