package com.zenologia.ztimer.timer;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import com.zenologia.ztimer.ZTimerPlugin;
import com.zenologia.ztimer.config.ConfigManager;
import com.zenologia.ztimer.db.LeaderboardEntry;
import com.zenologia.ztimer.db.Storage;
import com.zenologia.ztimer.util.TimeFormatter;
import com.zenologia.ztimer.util.TimerIdNormalizer;

public class TimerManager {

    private final ZTimerPlugin plugin;
    private final Storage storage;
    private final ConfigManager configManager;
    private final PendingTeleportManager pendingTeleportManager;

    private final Map<UUID, ActiveTimer> activeTimers = new ConcurrentHashMap<>();

    // A stop and its subsequent reset must reach storage in command order.
    private final ExecutorService writes = Executors.newSingleThreadExecutor(task ->
            new Thread(task, "ZTimer storage"));
    private final Map<String, Map<UUID, Long>> bestTimeCache = new ConcurrentHashMap<>();

    // Leaderboard cache per timer
    private volatile Map<String, List<LeaderboardEntry>> leaderboardCache = new ConcurrentHashMap<>();

    public TimerManager(ZTimerPlugin plugin,
                        Storage storage,
                        ConfigManager configManager,
                        PendingTeleportManager pendingTeleportManager) {
        this.plugin = plugin;
        this.storage = storage;
        this.configManager = configManager;
        this.pendingTeleportManager = pendingTeleportManager;
    }

    @FunctionalInterface
    private interface StorageWrite {
        void run() throws Exception;
    }

    private void enqueue(String description, StorageWrite write) {
        writes.execute(() -> {
            try {
                write.run();
            } catch (Exception ex) {
                plugin.getLogger().log(Level.SEVERE, "Failed to " + description + ": " + ex.getMessage(),
                        configManager.isDebugEnabled() && configManager.isDebugLogDbErrors() ? ex : null);
            }
        });
    }

    public void shutdown() {
        // Always close the connection after the last accepted write, even if the wait times out.
        writes.execute(storage::shutdown);
        writes.shutdown();
        try {
            if (!writes.awaitTermination(30, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("Still finishing queued storage updates after 30 seconds.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("Interrupted while waiting for storage updates.");
        }
    }

    private Map<UUID, Long> bestTimesFor(String timerId) {
        return bestTimeCache.computeIfAbsent(timerId, id -> new ConcurrentHashMap<>());
    }

    public TimerStartResult startTimer(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return null;
        }

        ActiveTimer active = activeTimers.get(player.getUniqueId());
        if (active != null) {
            if (active.getTimerId().equals(timerId)) {
                return TimerStartResult.alreadyRunning(timerId);
            }

            activeTimers.put(player.getUniqueId(), new ActiveTimer(timerId, System.currentTimeMillis()));

            if (configManager.isDebugEnabled() && configManager.isDebugLogStartStop()) {
                plugin.getLogger().info("Replaced timer '" + active.getTimerId() + "' with '" + timerId + "' for " + player.getName());
            }
            return TimerStartResult.replaced(timerId, active.getTimerId());
        }

        activeTimers.put(player.getUniqueId(), new ActiveTimer(timerId, System.currentTimeMillis()));

        if (configManager.isDebugEnabled() && configManager.isDebugLogStartStop()) {
            plugin.getLogger().info("Started timer '" + timerId + "' for " + player.getName());
        }
        return TimerStartResult.started(timerId);
    }

    public Long stopTimer(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return null;
        }

        ActiveTimer active = activeTimers.get(player.getUniqueId());
        if (active == null || !active.getTimerId().equals(timerId)) {
            return null;
        }

        activeTimers.remove(player.getUniqueId());
        long elapsed = active.getElapsedMillis();
        long now = System.currentTimeMillis();

        UUID uuid = player.getUniqueId();
        String name = player.getName();
        enqueue("save time for " + name + " on " + timerId, () -> {
            Long currentBest = storage.getBestTime(uuid, timerId);
            if (currentBest == null || elapsed < currentBest) {
                storage.updateBestTime(uuid, name, timerId, elapsed, now);
                bestTimesFor(timerId).put(uuid, elapsed);
                refreshLeaderboardCache(timerId);
            }
        });

        if (configManager.isDebugEnabled() && configManager.isDebugLogStartStop()) {
            plugin.getLogger().info("Stopped timer '" + timerId + "' for " + player.getName() +
                    " elapsed=" + elapsed + "ms");
        }

        return elapsed;
    }

    public boolean resetTimer(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return false;
        }

        // Remove active timer if matching
        ActiveTimer active = activeTimers.get(player.getUniqueId());
        if (active != null && active.getTimerId().equals(timerId)) {
            activeTimers.remove(player.getUniqueId());
        }

        UUID uuid = player.getUniqueId();
        enqueue("reset time for " + player.getName() + " on " + timerId, () -> {
            storage.resetBestTime(uuid, timerId);
            bestTimesFor(timerId).remove(uuid);
            refreshLeaderboardCache(timerId);
        });

        return true;
    }

    public void resetAllTimes(String timerId) {
        enqueue("reset all times on " + timerId, () -> {
            storage.resetBestTimeForTimer(timerId);
            clearCachesForTimer(timerId);
            refreshLeaderboardCache(timerId);
        });
    }

    public boolean cancelTimer(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return false;
        }

        ActiveTimer active = activeTimers.get(player.getUniqueId());
        if (active == null || !active.getTimerId().equals(timerId)) {
            return false;
        }

        activeTimers.remove(player.getUniqueId());

        teleportToExit(player, timerId);

        if (configManager.isDebugEnabled() && configManager.isDebugLogStartStop()) {
            plugin.getLogger().info("Canceled timer '" + timerId + "' for " + player.getName());
        }

        return true;
    }

    public void handleLogout(Player player) {
        ActiveTimer active = activeTimers.remove(player.getUniqueId());
        if (active != null) {
            // Determine relog commands from config (optional)
            List<String> relogCommands = configManager.getRelogCommandsForTimer(active.getTimerId());

            // Determine logout commands from config (optional) and run them immediately
            List<String> logoutCommands = configManager.getLogoutCommandsForTimer(active.getTimerId());
            if (logoutCommands != null && !logoutCommands.isEmpty()) {
                try {
                    // Run logout commands immediately on the main thread (player still available in event)
                    runRelogCommands(player, logoutCommands);
                } catch (Exception ex) {
                    if (configManager.isDebugEnabled()) {
                        plugin.getLogger().severe("Error running logout commands for " + player.getName() +
                                " timer '" + active.getTimerId() + "': " + ex.getMessage());
                        ex.printStackTrace();
                    }
                }
            }

            // Persist pending teleport (file-backed) with relog commands (unchanged)
            pendingTeleportManager.setPendingTeleport(player.getUniqueId(), active.getTimerId(), relogCommands);

            if (configManager.isDebugEnabled() && configManager.isDebugLogStartStop()) {
                plugin.getLogger().info("Player " + player.getName() +
                        " logged out during timer '" + active.getTimerId() + "', pending teleport set.");
            }
        }
    }

    public void handleJoin(Player player) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        enqueue("update player name for " + name, () -> {
            storage.updatePlayerName(uuid, name);
            leaderboardCache.replaceAll((timerId, entries) -> {
                if (entries.stream().noneMatch(entry -> entry.getPlayerUuid().equals(uuid)
                        && !name.equals(entry.getPlayerName()))) {
                    return entries;
                }
                return entries.stream().map(entry -> entry.getPlayerUuid().equals(uuid)
                        ? new LeaderboardEntry(uuid, name, entry.getBestMillis()) : entry).toList();
            });
        });

        PendingTeleport pt = pendingTeleportManager.consumePendingTeleport(player.getUniqueId());
        if (pt != null) {
            // teleport immediately on main thread
            Bukkit.getScheduler().runTask(plugin, () -> teleportToExit(player, pt.getTimerId()));

            // Run relog commands 1 tick later so player entity is fully initialized for commands targeting the player
            Bukkit.getScheduler().runTaskLater(plugin, () -> runRelogCommands(player, pt.getCommands()), 1L);
        }
    }

    private void teleportToExit(Player player, String timerId) {
        Location target = configManager.getExitLocationForTimer(timerId);

        if (target == null && configManager.isFallbackExitEnabled()) {
            target = configManager.getFallbackExitLocation();
        }

        if (target == null) {
            // Final fallback: overworld spawn (world "world" or first world), then player's world spawn
            World overworld = Bukkit.getWorld("world");
            if (overworld == null && !Bukkit.getWorlds().isEmpty()) {
                overworld = Bukkit.getWorlds().get(0);
            }
            if (overworld != null) {
                target = overworld.getSpawnLocation();
            } else {
                World world = player.getWorld();
                if (world != null) {
                    target = world.getSpawnLocation();
                }
            }
        }

        if (target != null) {
            player.teleport(target);
        }
    }

    private void runRelogCommands(Player player, List<String> commands) {
        if (commands == null || commands.isEmpty()) return;
        for (String rawCmd : commands) {
            if (rawCmd == null || rawCmd.trim().isEmpty()) continue;
            String cmd = rawCmd.replace("%player%", player.getName())
                    .replace("%player_uuid%", player.getUniqueId().toString());
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
            } catch (Exception ex) {
                if (configManager.isDebugEnabled()) {
                    plugin.getLogger().severe("Error running relog/logout command for " + player.getName() + ": " + ex.getMessage());
                    ex.printStackTrace();
                }
            }
        }
    }

    public Long getCurrentElapsedMillis(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return null;
        }
        ActiveTimer active = activeTimers.get(player.getUniqueId());
        if (active == null || !active.getTimerId().equals(timerId)) {
            return null;
        }
        return active.getElapsedMillis();
    }

    public boolean isActive(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return false;
        }
        ActiveTimer active = activeTimers.get(player.getUniqueId());
        return active != null && active.getTimerId().equals(timerId);
    }

    /**
     * New: check whether any player currently has an active timer with the given timerId.
     * Accepts rawTimerId (it will be normalized here).
     */
    public boolean isAnyActive(String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return false;
        }
        return activeTimers.values().stream().anyMatch(a -> a.getTimerId().equals(timerId));
    }

    public Long getBestTimeMillis(Player player, String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return null;
        }
        UUID uuid = player.getUniqueId();
        // Cache a miss atomically with respect to a reset removing this player's entry.
        return bestTimesFor(timerId).computeIfAbsent(uuid, id -> {
            try {
                return storage.getBestTime(id, timerId);
            } catch (Exception ex) {
                if (configManager.isDebugEnabled() && configManager.isDebugLogDbErrors()) {
                    plugin.getLogger().log(Level.SEVERE, "Error fetching best time for " + id + " on " + timerId, ex);
                }
                return null;
            }
        });
    }

    public String formatMillisOrDefault(Long millis) {
        if (millis == null) {
            return configManager.getTimeDefault();
        }
        return TimeFormatter.formatMillis(millis, configManager.getTimePattern());
    }

    public List<LeaderboardEntry> getLeaderboard(String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return Collections.emptyList();
        }
        List<LeaderboardEntry> entries = leaderboardCache.computeIfAbsent(timerId, id -> {
            try {
                return storage.getTopN(id, configManager.getTopNForTimer(id));
            } catch (Exception ex) {
                if (configManager.isDebugEnabled() && configManager.isDebugLogDbErrors()) {
                    plugin.getLogger().log(Level.SEVERE, "Error loading leaderboard for " + id, ex);
                }
                return null;
            }
        });
        return entries == null ? Collections.emptyList() : entries;
    }

    public void invalidateLeaderboards() {
        // A lookup already in flight can only populate the old map.
        leaderboardCache = new ConcurrentHashMap<>();
    }

    public void clearCachesForTimer(String timerId) {
        if (timerId == null) {
            return;
        }
        bestTimeCache.remove(timerId);
        leaderboardCache.remove(timerId);
    }

    public void refreshLeaderboardCache(String rawTimerId) {
        String timerId = TimerIdNormalizer.normalize(rawTimerId);
        if (timerId == null) {
            return;
        }
        leaderboardCache.remove(timerId);
        getLeaderboard(timerId);
    }
}
