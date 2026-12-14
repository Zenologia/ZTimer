package com.zenologia.ztimer.config;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import com.zenologia.ztimer.ZTimerPlugin;
import com.zenologia.ztimer.util.TimerIdNormalizer;

final class ConfigSynchronizer {

    private static final int CURRENT_CONFIG_VERSION = 2;
    private static final DateTimeFormatter BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String EMPTY_SECTION_MARKER = "__ztimer_empty_section__";

    private final ZTimerPlugin plugin;
    private final File dataFolder;
    private final File configFile;
    private final File messagesFile;

    private ConfigSynchronizer(ZTimerPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = plugin.getDataFolder();
        this.configFile = new File(dataFolder, "config.yml");
        this.messagesFile = new File(dataFolder, "messages.yml");
    }

    record Settings(YamlConfiguration config, YamlConfiguration messages) {}

    public static Settings synchronize(ZTimerPlugin plugin, boolean startup) {
        return new ConfigSynchronizer(plugin).synchronizeInternal(startup);
    }

    private Settings synchronizeInternal(boolean startup) {
        try {
            Files.createDirectories(dataFolder.toPath());
            YamlConfiguration currentMessages = messagesFile.exists()
                    ? loadFileConfiguration(messagesFile)
                    : new YamlConfiguration();
            if (startup && !configFile.exists()) {
                plugin.saveDefaultConfig();
            }
            YamlConfiguration currentConfig = loadFileConfiguration(configFile);
            int currentVersion = currentConfig.getInt("config_version", 1);
            if (currentVersion > CURRENT_CONFIG_VERSION) {
                plugin.getLogger().warning("Config version " + currentVersion
                        + " is newer than this build supports. Skipping automatic config migration.");
                return new Settings(currentConfig, currentMessages);
            }

            YamlConfiguration defaultConfig = loadBundledConfiguration("config.yml");
            YamlConfiguration finalConfig = buildConfigTarget(currentConfig, defaultConfig);
            YamlConfiguration defaultMessages = loadBundledConfiguration("messages.yml");
            YamlConfiguration finalMessages = buildMessagesTarget(currentConfig, currentMessages, defaultMessages);

            Settings settings = new Settings(finalConfig, finalMessages);
            FileWritePlan configPlan = createWritePlan(configFile, currentConfig, finalConfig);
            FileWritePlan messagesPlan = createWritePlan(messagesFile, currentMessages, finalMessages);
            if (!configPlan.shouldWrite && !messagesPlan.shouldWrite) {
                return settings;
            }

            String timestamp = LocalDateTime.now().format(BACKUP_STAMP);
            List<FileWritePlan> appliedPlans = new ArrayList<>();
            try {
                prepareWritePlan(configPlan, timestamp);
                prepareWritePlan(messagesPlan, timestamp);
                applyWritePlan(configPlan);
                if (configPlan.shouldWrite) {
                    appliedPlans.add(configPlan);
                }

                applyWritePlan(messagesPlan);
                if (messagesPlan.shouldWrite) {
                    appliedPlans.add(messagesPlan);
                }
            } catch (IOException ex) {
                rollbackAppliedPlans(appliedPlans);
                throw ex;
            } finally {
                cleanupTemp(configPlan);
                cleanupTemp(messagesPlan);
            }

            if (configPlan.shouldWrite) {
                plugin.getLogger().info("Synchronized config.yml to config version " + CURRENT_CONFIG_VERSION + ".");
            }
            if (messagesPlan.shouldWrite) {
                if (messagesPlan.targetExists) {
                    plugin.getLogger().info("Synchronized messages.yml with bundled defaults.");
                } else {
                    plugin.getLogger().info("Created messages.yml from bundled defaults.");
                }
            }
            return settings;
        } catch (IOException | InvalidConfigurationException ex) {
            throw new IllegalStateException("Failed to load ZTimer configuration: " + ex.getMessage(), ex);
        }
    }

    private YamlConfiguration buildConfigTarget(YamlConfiguration currentConfig, YamlConfiguration defaultConfig) {
        YamlConfiguration target = cloneConfiguration(defaultConfig);
        target.set("leaderboards.per_timer", null);
        target.set("mazes", null);
        target.set("timers", null);
        target.set("messages", null);

        copyLeafValues(currentConfig, target, path ->
                !path.equals("config_version")
                        && !isPathOrChild(path, "messages")
                        && !isPathOrChild(path, "mazes")
                        && !isPathOrChild(path, "timers"));
        copyEmptySections(currentConfig, target, path ->
                !path.equals("messages")
                        && !isPathOrChild(path, "messages")
                        && !path.equals("mazes")
                        && !isPathOrChild(path, "mazes")
                        && !path.equals("timers")
                        && !isPathOrChild(path, "timers"));

        copyCanonicalTimerSection(currentConfig, target, "mazes", true);
        copyCanonicalTimerSection(currentConfig, target, "timers", false);
        migrateLegacyMazeCommandLists(currentConfig, target);

        if (!currentConfig.contains("storage.type")) {
            target.set("storage.type", "sqlite");
        }

        target.set("config_version", CURRENT_CONFIG_VERSION);
        target.set("messages", null);
        return target;
    }

    private YamlConfiguration buildMessagesTarget(YamlConfiguration currentConfig,
                                                  YamlConfiguration currentMessages,
                                                  YamlConfiguration defaultMessages) {
        YamlConfiguration target = cloneConfiguration(defaultMessages);

        ConfigurationSection legacyMessages = currentConfig.getConfigurationSection("messages");
        if (legacyMessages != null) {
            copyLeafValues(legacyMessages, target, path -> true);
            copyEmptySections(legacyMessages, target, path -> true);
        }

        copyLeafValues(currentMessages, target, path -> true);
        copyEmptySections(currentMessages, target, path -> true);
        return target;
    }

    private void copyCanonicalTimerSection(YamlConfiguration sourceRoot,
                                           YamlConfiguration targetRoot,
                                           String sourcePath,
                                           boolean stripLegacyCommands) {
        ConfigurationSection sourceSection = sourceRoot.getConfigurationSection(sourcePath);
        if (sourceSection == null) {
            return;
        }

        for (String rawKey : sourceSection.getKeys(false)) {
            String normalized = TimerIdNormalizer.normalize(rawKey);
            ensureSection(targetRoot, sourcePath + "." + normalized);
            ConfigurationSection child = sourceSection.getConfigurationSection(rawKey);
            if (child == null) {
                continue;
            }

            for (String relativePath : child.getKeys(true)) {
                if (child.isConfigurationSection(relativePath)) {
                    ConfigurationSection nestedSection = child.getConfigurationSection(relativePath);
                    if (nestedSection != null && nestedSection.getKeys(false).isEmpty()) {
                        ensureSection(targetRoot, sourcePath + "." + normalized + "." + relativePath);
                    }
                    continue;
                }

                if (stripLegacyCommands && isLegacyMazeCommandPath(relativePath)) {
                    continue;
                }

                Object value = child.get(relativePath);
                targetRoot.set(sourcePath + "." + normalized + "." + relativePath, cloneValue(value));
            }
        }
    }

    private void migrateLegacyMazeCommandLists(YamlConfiguration sourceRoot,
                                               YamlConfiguration targetRoot) {
        ConfigurationSection mazesSection = sourceRoot.getConfigurationSection("mazes");
        if (mazesSection == null) {
            return;
        }

        for (String rawKey : mazesSection.getKeys(false)) {
            String normalized = TimerIdNormalizer.normalize(rawKey);
            ConfigurationSection mazeSection = mazesSection.getConfigurationSection(rawKey);
            if (mazeSection == null) {
                continue;
            }

            copyLegacyMazeCommandList(mazeSection, targetRoot, normalized, "relog-commands");
            copyLegacyMazeCommandList(mazeSection, targetRoot, normalized, "logout-commands");
        }
    }

    private void copyLegacyMazeCommandList(ConfigurationSection mazeSection,
                                           YamlConfiguration targetRoot,
                                           String timerId,
                                           String listPath) {
        String canonicalPath = "timers." + timerId + "." + listPath;
        if (targetRoot.contains(canonicalPath)) {
            return;
        }

        if (!mazeSection.contains(listPath)) {
            return;
        }

        List<String> commands = mazeSection.getStringList(listPath);
        targetRoot.set(canonicalPath, new ArrayList<>(commands));
    }

    private FileWritePlan createWritePlan(File targetFile, YamlConfiguration current, YamlConfiguration target) {
        boolean exists = targetFile.exists();
        boolean shouldWrite = !exists || !flattenConfiguration(current).equals(flattenConfiguration(target));
        return new FileWritePlan(targetFile, target, exists, shouldWrite);
    }

    private void prepareWritePlan(FileWritePlan plan, String timestamp) throws IOException {
        if (!plan.shouldWrite) {
            return;
        }

        plan.tempFile = new File(dataFolder, plan.targetFile.getName() + ".tmp");
        targetToFile(plan.targetConfig, plan.tempFile);

        if (plan.targetExists) {
            String name = plan.targetFile.getName() + ".bak-" + timestamp;
            for (int i = 0; ; i++) {
                File backup = new File(dataFolder, i == 0 ? name : name + "-" + i);
                try {
                    Files.copy(plan.targetFile.toPath(), backup.toPath());
                    plan.backupFile = backup;
                    break;
                } catch (FileAlreadyExistsException ignored) {
                    // Another migration ran in the same second.
                }
            }
        }
    }

    private void applyWritePlan(FileWritePlan plan) throws IOException {
        if (!plan.shouldWrite) {
            return;
        }

        try {
            Files.move(plan.tempFile.toPath(), plan.targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(plan.tempFile.toPath(), plan.targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        plan.applied = true;
    }

    private void rollbackAppliedPlans(List<FileWritePlan> plans) {
        for (int i = plans.size() - 1; i >= 0; i--) {
            FileWritePlan plan = plans.get(i);
            try {
                rollbackWritePlan(plan);
            } catch (IOException rollbackError) {
                plugin.getLogger().severe("Failed to roll back " + plan.targetFile.getName()
                        + " after a sync error: " + rollbackError.getMessage());
            }
        }
    }

    private void rollbackWritePlan(FileWritePlan plan) throws IOException {
        if (!plan.applied) {
            return;
        }

        if (plan.backupFile != null && plan.backupFile.exists()) {
            Files.copy(plan.backupFile.toPath(), plan.targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        }

        Files.deleteIfExists(plan.targetFile.toPath());
    }

    private void cleanupTemp(FileWritePlan plan) {
        if (plan.tempFile == null) {
            return;
        }

        try {
            Files.deleteIfExists(plan.tempFile.toPath());
        } catch (IOException ignored) {
        }
    }

    private void copyLeafValues(ConfigurationSection source,
                                YamlConfiguration target,
                                PathPredicate predicate) {
        for (String path : source.getKeys(true)) {
            if (source.isConfigurationSection(path)) {
                continue;
            }
            if (!predicate.shouldCopy(path)) {
                continue;
            }
            target.set(path, cloneValue(source.get(path)));
        }
    }

    private void copyEmptySections(ConfigurationSection source,
                                   YamlConfiguration target,
                                   PathPredicate predicate) {
        for (String path : source.getKeys(true)) {
            if (!source.isConfigurationSection(path)) {
                continue;
            }
            if (!predicate.shouldCopy(path)) {
                continue;
            }

            ConfigurationSection nestedSection = source.getConfigurationSection(path);
            if (nestedSection != null && nestedSection.getKeys(false).isEmpty()) {
                ensureSection(target, path);
            }
        }
    }

    private YamlConfiguration cloneConfiguration(YamlConfiguration source) {
        YamlConfiguration clone = new YamlConfiguration();
        try {
            clone.loadFromString(source.saveToString());
        } catch (InvalidConfigurationException ex) {
            throw new IllegalStateException("Failed to clone YAML configuration.", ex);
        }
        return clone;
    }

    private YamlConfiguration loadBundledConfiguration(String resourcePath) throws IOException, InvalidConfigurationException {
        try (InputStream stream = plugin.getResource(resourcePath)) {
            if (stream == null) {
                throw new IOException("Missing bundled resource: " + resourcePath);
            }

            String contents = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            YamlConfiguration configuration = new YamlConfiguration();
            configuration.loadFromString(contents);
            return configuration;
        }
    }

    private YamlConfiguration loadFileConfiguration(File file) throws IOException, InvalidConfigurationException {
        YamlConfiguration configuration = new YamlConfiguration();
        String contents = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        try {
            if (file.equals(configFile)) {
                validateTimerIds(contents);
            }
            configuration.loadFromString(contents);
        } catch (InvalidConfigurationException ex) {
            throw new InvalidConfigurationException(file.getName() + ": " + ex.getMessage(), ex);
        }
        return configuration;
    }

    private void validateTimerIds(String contents) throws InvalidConfigurationException {
        // Preserve literal dots in YAML keys until every timer ID has been checked.
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator('\u001f');
        yaml.loadFromString(contents);
        List<String> invalid = new ArrayList<>();
        checkIds(yaml.getConfigurationSection("timers"), invalid);
        checkIds(yaml.getConfigurationSection("mazes"), invalid);
        ConfigurationSection leaderboards = yaml.getConfigurationSection("leaderboards");
        if (leaderboards != null) {
            checkIds(leaderboards.getConfigurationSection("per_timer"), invalid);
        }
        if (!invalid.isEmpty()) {
            throw new InvalidConfigurationException("Invalid timer IDs: " + String.join(", ", invalid)
                    + ". " + TimerIdNormalizer.RULES);
        }
    }

    private void checkIds(ConfigurationSection section, List<String> invalid) {
        if (section == null) {
            return;
        }
        Map<String, String> seen = new LinkedHashMap<>();
        for (String key : section.getKeys(false)) {
            String id = TimerIdNormalizer.normalize(key);
            if (id == null) {
                invalid.add(section.getName() + "." + key);
            } else {
                String existing = seen.putIfAbsent(id, key);
                if (existing != null) {
                    invalid.add(section.getName() + "." + key + " duplicates " + existing);
                }
            }
        }
    }

    private void targetToFile(YamlConfiguration configuration, File targetFile) throws IOException {
        if (targetFile.exists()) {
            Files.delete(targetFile.toPath());
        }
        configuration.save(targetFile);
    }

    private Map<String, Object> flattenConfiguration(ConfigurationSection section) {
        Map<String, Object> flattened = new LinkedHashMap<>();
        for (String path : section.getKeys(true)) {
            if (section.isConfigurationSection(path)) {
                ConfigurationSection nestedSection = section.getConfigurationSection(path);
                if (nestedSection != null && nestedSection.getKeys(false).isEmpty()) {
                    flattened.put(path, EMPTY_SECTION_MARKER);
                }
                continue;
            }
            flattened.put(path, cloneValue(section.get(path)));
        }
        return flattened;
    }

    private Object cloneValue(Object value) {
        if (value instanceof List<?>) {
            return new ArrayList<>((List<?>) value);
        }
        return value;
    }

    private void ensureSection(YamlConfiguration configuration, String path) {
        if (configuration.isConfigurationSection(path)) {
            return;
        }
        configuration.createSection(path);
    }

    private boolean isPathOrChild(String path, String root) {
        return path.equals(root) || path.startsWith(root + ".");
    }

    private boolean isLegacyMazeCommandPath(String path) {
        return path.equals("relog-commands") || path.equals("logout-commands");
    }

    private interface PathPredicate {
        boolean shouldCopy(String path);
    }

    private static final class FileWritePlan {
        private final File targetFile;
        private final YamlConfiguration targetConfig;
        private final boolean targetExists;
        private final boolean shouldWrite;

        private File tempFile;
        private File backupFile;
        private boolean applied;

        private FileWritePlan(File targetFile,
                              YamlConfiguration targetConfig,
                              boolean targetExists,
                              boolean shouldWrite) {
            this.targetFile = targetFile;
            this.targetConfig = targetConfig;
            this.targetExists = targetExists;
            this.shouldWrite = shouldWrite;
        }
    }
}
