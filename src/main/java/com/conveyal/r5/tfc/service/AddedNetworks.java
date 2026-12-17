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
                    cleanUp(cacheDirectory, c, null);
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
        String date = blankToNull(text(req, "defaultDate"));
        if (date != null) {
            LocalDate.parse(date);
            c.defaultDate = date;
        }
        c.network = spacingSettings(text(req, "continuousStopSpacingMeters"));

        Path folder = directory(cacheDirectory, c.id);
        Files.createDirectories(folder);
        try {
            // Files keep their own names (R5 names a feed without feed_info after its file), made safe and distinct.
            c.osm = save(osm, folder);
            for (Part feed : feeds) c.gtfs.add(save(feed, folder));
            writeSettings(folder, c);
        } catch (Exception e) {
            deleteFolder(folder);
            throw e;
        } finally {
            for (Part part : req.raw().getParts()) part.delete();
        }
        return c;
    }

    /**
     * Save the files of an edit to an added network and return its new settings, without changing the settings in
     * use: they are written by {@link #writeSettings} once the new version has been built. Fields: name, keepGtfs
     * (once per feed file to keep), gtfs (new feeds), osm (a new street map, or none to keep the current one),
     * continuousStopSpacingMeters and defaultDate (blank for none).
     */
    static CityConfig receiveEdit (Request req, Path cacheDirectory, CityConfig current) throws Exception {
        Path incoming = cacheDirectory.resolve("added").resolve(".incoming");
        Files.createDirectories(incoming);
        req.attribute("org.eclipse.jetty.multipartConfig",
                new MultipartConfigElement(incoming.toString(), -1, -1, 1 << 20));
        CityConfig c = new CityConfig();
        c.id = current.id;
        String name = blankToNull(text(req, "name"));
        c.name = name == null ? current.name : name;
        Set<String> keep = new java.util.LinkedHashSet<>();
        Part osm = null;
        List<Part> feeds = new ArrayList<>();
        for (Part part : req.raw().getParts()) {
            switch (part.getName()) {
                case "keepGtfs" -> keep.add(textOf(part));
                case "gtfs" -> {
                    if (part.getSize() == 0) continue;
                    if (!part.getSubmittedFileName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                        throw new IllegalArgumentException("GTFS feeds must be .zip files: " + part.getSubmittedFileName());
                    }
                    feeds.add(part);
                }
                case "osm" -> {
                    if (part.getSize() == 0) continue;
                    if (!part.getSubmittedFileName().toLowerCase(Locale.ROOT).endsWith(".pbf")) {
                        throw new IllegalArgumentException("The street map must be an OpenStreetMap .pbf extract.");
                    }
                    osm = part;
                }
                default -> { }
            }
        }
        for (String f : keep) {
            if (!current.gtfs.contains(f)) throw new IllegalArgumentException("This network has no feed " + f + ".");
        }
        if (keep.isEmpty() && feeds.isEmpty()) {
            throw new IllegalArgumentException("Keep or add at least one GTFS feed.");
        }
        String date = blankToNull(text(req, "defaultDate"));
        if (date != null) LocalDate.parse(date);
        c.defaultDate = date;
        c.network = spacingSettings(text(req, "continuousStopSpacingMeters"));
        boolean changed = osm != null || !feeds.isEmpty() || !keep.equals(new java.util.LinkedHashSet<>(current.gtfs))
                || !java.util.Objects.equals(c.defaultDate, current.defaultDate)
                || !java.util.Objects.equals(String.valueOf(c.network), String.valueOf(current.network))
                || !c.name.equals(current.name);
        if (!changed) throw new IllegalArgumentException("Nothing has changed.");

        Path folder = directory(cacheDirectory, c.id);
        List<String> saved = new ArrayList<>();
        try {
            c.osm = osm == null ? current.osm : save(osm, folder);
            if (osm != null) saved.add(c.osm);
            c.gtfs.addAll(keep);
            for (Part feed : feeds) {
                String file = save(feed, folder);
                saved.add(file);
                c.gtfs.add(file);
            }
        } catch (Exception e) {
            for (String file : saved) Files.deleteIfExists(folder.resolve(file));
            throw e;
        } finally {
            for (Part part : req.raw().getParts()) part.delete();
        }
        return c;
    }

    /** Whether only the name differs, so the network need not be built again. */
    static boolean onlyNameChanged (CityConfig a, CityConfig b) {
        return a.osm.equals(b.osm) && a.gtfs.equals(b.gtfs) && java.util.Objects.equals(a.defaultDate, b.defaultDate)
                && java.util.Objects.equals(String.valueOf(a.network), String.valueOf(b.network));
    }

    static void writeSettings (Path folder, CityConfig c) throws IOException {
        Path partial = folder.resolve(SETTINGS + ".partial");
        JsonUtilities.objectMapper.writerWithDefaultPrettyPrinter().writeValue(partial.toFile(), c);
        Files.move(partial, folder.resolve(SETTINGS), StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Delete the files of an added network that its settings no longer use (replaced street maps and their MapDB
     * files, removed feeds) and its saved networks other than the current one. Files Windows still holds open are
     * left for the next start.
     */
    static void cleanUp (Path cacheDirectory, CityConfig c, String currentKey) {
        Path folder = directory(cacheDirectory, c.id);
        List<String> used = new ArrayList<>(c.gtfs);
        used.add(c.osm);
        try (Stream<Path> files = Files.list(folder)) {
            for (Path f : files.toList()) {
                String name = f.getFileName().toString();
                if (name.equals(SETTINGS) || used.stream().anyMatch(name::startsWith)) continue;
                tryDelete(f);
            }
        } catch (IOException e) {
            LOG.warn("Could not list {}", folder, e);
        }
        if (currentKey == null) return;
        String pattern = java.util.regex.Pattern.quote(c.id) + "_([0-9a-f]{16})\\.(dat|commit\\.txt)";
        try (Stream<Path> files = Files.list(cacheDirectory)) {
            for (Path f : files.toList()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(f.getFileName().toString());
                if (m.matches() && !m.group(1).equals(currentKey)) tryDelete(f);
            }
        } catch (IOException e) {
            LOG.warn("Could not list {}", cacheDirectory, e);
        }
    }

    private static void tryDelete (Path f) {
        try {
            Files.deleteIfExists(f);
        } catch (IOException e) {
            LOG.info("{} is still in use; it will be deleted at the next start", f.getFileName());
        }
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

    /** Network build settings for the given hail-and-ride point spacing in metres; null (off) if blank. */
    private static ObjectNode spacingSettings (String spacing) {
        if (blankToNull(spacing) == null) return null;
        double m = Double.parseDouble(spacing.trim());
        if (m < 20 || m > 2000) {
            throw new IllegalArgumentException("The spacing of continuous stopping points must be 20 – 2,000 m.");
        }
        ObjectNode network = JsonUtilities.objectMapper.createObjectNode();
        network.put("continuousStopSpacingMeters", m);
        return network;
    }

    /** Save an uploaded file under its own name, made safe and distinct from the folder's other files. */
    private static String save (Part part, Path folder) throws IOException {
        String fileName = freeName(folder, part.getSubmittedFileName());
        try (InputStream in = part.getInputStream()) {
            Files.copy(in, folder.resolve(fileName));
        }
        return fileName;
    }

    /** The file name made of safe characters, with "-2", "-3"… before the extension if taken (by any prefix). */
    static String freeName (Path folder, String submitted) throws IOException {
        String name = Path.of(submitted == null ? "file" : submitted.replace('\\', '/')).getFileName().toString();
        name = name.replaceAll("[^A-Za-z0-9._-]+", "_");
        String lower = name.toLowerCase(Locale.ROOT);
        String extension = lower.endsWith(".osm.pbf") ? ".osm.pbf" : lower.endsWith(".pbf") ? ".pbf"
                : lower.endsWith(".zip") ? ".zip" : "";
        String base = name.substring(0, name.length() - extension.length());
        if (base.isEmpty() || base.startsWith(".")) base = "file" + base;
        List<String> existing;
        try (Stream<Path> files = Files.list(folder)) {
            existing = files.map(f -> f.getFileName().toString()).toList();
        }
        String candidate = base + extension;
        for (int n = 2; ; n++) {
            String c = candidate;
            boolean taken = c.equals(SETTINGS) || existing.stream().anyMatch(e -> e.startsWith(c) || c.startsWith(e));
            if (!taken) return candidate;
            candidate = base + "-" + n + extension;
        }
    }

    private static String textOf (Part part) throws IOException {
        try (InputStream in = part.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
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
