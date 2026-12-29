package app.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads, saves, and lists persisted route configuration.
 */
public class RouteConfigStore {
    private final Path configFile;
    private final ObjectMapper objectMapper;
    private final Map<String, String> mountRedirects = new LinkedHashMap<>();
    private final Map<String, String> legacyPaths = new LinkedHashMap<>();
    private final Map<String, RouteConfig> configs = new LinkedHashMap<>();

    /**
     * Creates a store backed by a JSON file.
     *
     * @param configFile route configuration file path
     * @param objectMapper JSON mapper used for persistence
     */
    public RouteConfigStore(Path configFile, ObjectMapper objectMapper) {
        this.configFile = configFile;
        this.objectMapper = objectMapper;
        load();
    }

    // Rewrite only registered sources, preserving custom mount names and explicit new configurations.
    public synchronized void renameSource(String oldPath, String newPath) {
        RouteConfig old = configs.get(oldPath);
        RouteConfig current = configs.get(newPath);
        if ((old == null || old.sourcePath().equals(oldPath))
                && (current == null || current.sourcePath().equals(newPath))) {
            legacyPaths.put(oldPath, newPath);
            if (old != null) {
                configs.remove(oldPath);
                configs.putIfAbsent(newPath, old.withPaths(newPath, newPath));
            }
        }
        configs.replaceAll((path, config) -> oldPath.equals(config.sourcePath())
                ? config.withPaths(path, newPath) : config);
    }

    public synchronized String canonicalPath(String path) {
        if (legacyPaths.containsKey(path)) return legacyPaths.get(path);
        String target = mountRedirects.get(path);
        if (target == null || configs.containsKey(path)) return path;
        RouteConfig mount = configs.get(target);
        return mount != null && mount.sourcePath().contains(":") ? target : path;
    }

    /**
     * Lists default registered route configs followed by saved mount aliases.
     *
     * @param routePaths registered route paths
     * @return route configs visible to the admin API
     */
    public synchronized List<RouteConfig> list(List<String> routePaths) {
        List<RouteConfig> result = new ArrayList<>();
        for (String path : routePaths) {
            result.add(get(path));
            configs.values().stream()
                    .filter(config -> !routePaths.contains(config.path()))
                    .filter(config -> path.equals(config.sourcePath()))
                    .forEach(result::add);
        }
        return result;
    }

    /**
     * Returns a saved configuration or a default configuration for the path.
     *
     * @param path route path
     * @return effective route configuration
     */
    public synchronized RouteConfig get(String path) {
        return configs.getOrDefault(path, RouteConfig.defaults(path));
    }

    /**
     * Persists a route configuration and updates the in-memory snapshot.
     *
     * @param config configuration to save
     * @return saved configuration
     */
    public synchronized RouteConfig save(RouteConfig config) {
        Map<String, RouteConfig> next = new LinkedHashMap<>(configs);
        next.put(config.path(), config);
        write(next, false);
        configs.clear();
        configs.putAll(next);
        return config;
    }

    /** Publish all new mounts together. An import must never replace an existing mount. */
    public synchronized void addAll(List<RouteConfig> mounts) {
        if (mounts.isEmpty()) return;
        Map<String, RouteConfig> next = new LinkedHashMap<>(configs);
        for (RouteConfig mount : mounts) {
            if (next.putIfAbsent(mount.path(), mount) != null) {
                throw new IllegalArgumentException("来源已存在，请重新预览。");
            }
        }
        write(next, true);
        configs.clear();
        configs.putAll(next);
    }

    /**
     * Removes a saved route configuration.
     * Registered routes revert to defaults on next access; mount aliases disappear from the list.
     *
     * @param path route path to remove
     */
    public synchronized void remove(String path) {
        Map<String, RouteConfig> next = new LinkedHashMap<>(configs);
        if (next.remove(path) != null) {
            write(next, false);
            configs.clear();
            configs.putAll(next);
        }
    }

    // A redirected feed key must stay on this site and within the same mount group.
    private static boolean siblingPaths(String from, String to) {
        return from.matches("(/[a-zA-Z0-9_-]+){2,}") && to.matches("(/[a-zA-Z0-9_-]+){2,}")
                && from.substring(0, from.lastIndexOf('/')).equals(to.substring(0, to.lastIndexOf('/')));
    }

    /**
     * Loads route configuration from disk when the file exists.
     */
    private void load() {
        if (!Files.exists(configFile)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(configFile.toFile());
            root.path("mountRedirects").fields().forEachRemaining(entry -> {
                String from = entry.getKey();
                String to = entry.getValue().asText("");
                if (siblingPaths(from, to)) mountRedirects.put(from, to);
            });
            JsonNode routes = root.path("routes");
            if (!routes.isObject()) {
                throw new RouteException(RouteError.INVALID_PARAMETER, "route config file must contain a routes object");
            }
            routes.fields().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                RouteConfig defaults = RouteConfig.defaults(entry.getKey());
                JsonNode cronNode = value.path("scheduleCron");
                String scheduleCron = (!cronNode.isMissingNode() && !cronNode.isNull())
                        ? cronNode.asText() : null;
                JsonNode feedUrlNode = value.path("feedUrl");
                String feedUrl = (!feedUrlNode.isMissingNode() && !feedUrlNode.isNull())
                        ? feedUrlNode.asText() : null;
                JsonNode aliasNode = value.path("alias");
                String alias = (!aliasNode.isMissingNode() && !aliasNode.isNull())
                        ? aliasNode.asText() : null;
                configs.put(entry.getKey(), new RouteConfig(
                        entry.getKey(),
                        value.path("sourcePath").asText(defaults.sourcePath()),
                        value.path("enabled").asBoolean(defaults.enabled()),
                        value.path("routeCacheTtlSeconds").asInt(defaults.routeCacheTtlSeconds()),
                        value.path("detailCacheTtlSeconds").asInt(defaults.detailCacheTtlSeconds()),
                        value.path("scheduleMinutes").asInt(0),
                        scheduleCron,
                        feedUrl,
                        alias,
                        value.path("category").isTextual() ? value.path("category").asText() : null));
            });
        } catch (IOException e) {
            throw new RouteException(RouteError.INVALID_PARAMETER, "failed to read route config: " + e.getMessage(), e);
        }
    }

    /**
     * Writes the supplied configuration snapshot to disk.
     *
     * @param configsToWrite complete route configuration map to persist
     */
    private void write(Map<String, RouteConfig> configsToWrite, boolean atomic) {
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            ObjectNode root = objectMapper.createObjectNode();
            if (!mountRedirects.isEmpty()) root.set("mountRedirects", objectMapper.valueToTree(mountRedirects));
            ObjectNode routes = root.putObject("routes");
            for (RouteConfig config : configsToWrite.values()) {
                ObjectNode node = routes.putObject(config.path());
                node.put("sourcePath", config.sourcePath());
                node.put("enabled", config.enabled());
                node.put("routeCacheTtlSeconds", config.routeCacheTtlSeconds());
                node.put("detailCacheTtlSeconds", config.detailCacheTtlSeconds());
                node.put("scheduleMinutes", config.scheduleMinutes());
                if (config.scheduleCron() != null) {
                    node.put("scheduleCron", config.scheduleCron());
                }
                if (config.feedUrl() != null) {
                    node.put("feedUrl", config.feedUrl());
                }
                if (config.alias() != null) {
                    node.put("alias", config.alias());
                }
                if (config.category() != null) {
                    node.put("category", config.category());
                }
            }
            if (!atomic) {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(configFile.toFile(), root);
                return;
            }
            Path target = Files.isSymbolicLink(configFile) ? configFile.toRealPath() : configFile.toAbsolutePath();
            Path temporary = Files.createTempFile(target.getParent(), ".routes-", ".tmp");
            try {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), root);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new RouteException(RouteError.INVALID_PARAMETER, "failed to write route config: " + e.getMessage(), e);
        }
    }
}
