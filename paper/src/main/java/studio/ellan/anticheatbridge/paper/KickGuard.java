package studio.ellan.anticheatbridge.paper;

import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerKickEvent;
import studio.ellan.anticheatbridge.protocol.AlertData;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compatibility layer for running Vulcan and GrimAC on the same backend.
 *
 * <p>Both anti-cheats drive the confirmation (ping/pong) channel and GrimAC
 * cancels some of those packets, so Vulcan occasionally sees a confirmation
 * reply out of order and disconnects the player with a fake vanilla
 * {@code Internal Exception: io.netty.handler.timeout.ReadTimeoutException}.
 * Vulcan hardcodes those kicks and offers no way to disable them.</p>
 *
 * <p>Vulcan performs the disconnect through {@code Player#kickPlayer(String)},
 * which fires a cancellable {@link PlayerKickEvent}; Paper aborts the
 * disconnect when the event is cancelled. This listener therefore keeps the
 * player online without touching the anti-cheat jars themselves.</p>
 *
 * <p>Only kick reasons that match a configured pattern are affected, so staff
 * kicks, bans and native anti-cheat punishments keep working normally.</p>
 */
final class KickGuard implements Listener {

    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String DEFAULT_PATTERN =
        "Internal Exception: io.netty.handler.timeout.ReadTimeoutException";

    private final EllanAntiCheatPaperPlugin plugin;
    private final Map<String, long[]> counters = new ConcurrentHashMap<>();
    private final Map<String, Long> lastReport = new ConcurrentHashMap<>();
    private final AtomicLong matched = new AtomicLong();
    private final AtomicLong cancelled = new AtomicLong();

    private volatile Settings settings = Settings.disabled();
    private File logFile;

    KickGuard(EllanAntiCheatPaperPlugin plugin) {
        this.plugin = plugin;
    }

    void reload(FileConfiguration config) {
        List<String> patterns = new ArrayList<>();
        for (String pattern : config.getStringList("kick-guard.patterns")) {
            if (pattern != null && !pattern.isBlank()) {
                patterns.add(pattern.toLowerCase(Locale.ROOT));
            }
        }
        if (patterns.isEmpty()) {
            patterns.add(DEFAULT_PATTERN.toLowerCase(Locale.ROOT));
        }

        String mode = config.getString("kick-guard.mode", "cancel");
        boolean cancel = !"log".equalsIgnoreCase(mode);

        settings = new Settings(
            config.getBoolean("kick-guard.enabled", true),
            cancel,
            List.copyOf(patterns),
            config.getBoolean("kick-guard.log-file", true),
            config.getBoolean("kick-guard.notify-player", false),
            config.getString("kick-guard.notify-message", ""),
            config.getBoolean("kick-guard.report-to-staff", true)
        );

        logFile = new File(plugin.getDataFolder(), "kick-guard.log");
    }

    void enable() {
        if (!settings.enabled()) {
            return;
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info(
            "Kick guard enabled (mode=" + (settings.cancel() ? "cancel" : "log") + ")."
        );
    }

    boolean isEnabled() {
        return settings.enabled();
    }

    boolean isCancelling() {
        return settings.enabled() && settings.cancel();
    }

    long matchedCount() {
        return matched.get();
    }

    long cancelledCount() {
        return cancelled.get();
    }

    List<String> patterns() {
        return settings.patterns();
    }

    /**
     * Runtime switch used by {@code /ellanac kickguard cancel|log}, so staff can
     * turn the interception off without restarting the server or editing files.
     */
    void setCancelling(boolean cancel) {
        Settings current = settings;
        settings = new Settings(
            current.enabled(),
            cancel,
            current.patterns(),
            current.logFile(),
            current.notifyPlayer(),
            current.notifyMessage(),
            current.reportToStaff()
        );
    }

    /**
     * Fires a kick with the same reason Vulcan uses. If the guard is working the
     * player stays online and a {@code CANCELLED} line is written to
     * {@code kick-guard.log}.
     */
    void testKick(Player player) {
        player.kickPlayer(DEFAULT_PATTERN);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onKick(PlayerKickEvent event) {
        Settings current = settings;
        if (!current.enabled() || current.patterns().isEmpty()) {
            return;
        }

        String reason = plainReason(event);
        if (reason.isEmpty()) {
            return;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        if (current.patterns().stream().noneMatch(lower::contains)) {
            return;
        }

        matched.incrementAndGet();
        Player player = event.getPlayer();
        if (current.cancel()) {
            event.setCancelled(true);
            cancelled.incrementAndGet();
        }

        String playerName = player.getName();
        long now = System.currentTimeMillis();
        long[] slot = counters.computeIfAbsent(playerName, key -> new long[]{now, 0L});
        if (now - slot[0] > 60_000L) {
            slot[0] = now;
            slot[1] = 0L;
        }
        slot[1]++;

        String line = LocalDateTime.now().format(LOG_TIME)
            + " | " + playerName
            + " | " + event.getCause().name()
            + " | " + (current.cancel() ? "CANCELLED" : "WOULD-CANCEL")
            + " | " + slot[1] + "/min"
            + " | " + reason.replace('\n', ' ');
        if (current.logFile()) {
            append(line);
        }
        plugin.getLogger().warning("[KickGuard] " + line);

        if (current.cancel() && current.notifyPlayer() && !current.notifyMessage().isBlank()) {
            player.sendMessage(MiniMessage.miniMessage().deserialize(
                current.notifyMessage().replace("%reason%", reason)
            ));
        }
        if (current.reportToStaff()) {
            report(player, reason, current.cancel(), now);
        }
    }

    private void report(Player player, String reason, boolean didCancel, long now) {
        // A desynced player can trigger this several times in a row; only push one
        // staff alert per player per five minutes.
        Long previous = lastReport.put(player.getName(), now);
        if (previous != null && now - previous < 300_000L) {
            return;
        }
        AlertData alert = new AlertData(
            UUID.randomUUID(),
            now,
            plugin.serverName(),
            "KickGuard",
            didCancel ? "CANCEL" : "WOULD_CANCEL",
            player.getName(),
            player.getUniqueId(),
            "ConnectionGuard",
            "A",
            "Vulcan/Grim 确认包冲突导致的踢人",
            reason,
            1.0,
            1.0,
            Bukkit.getTPS()[0],
            player.getPing(),
            "",
            "",
            "",
            false
        );
        plugin.report(alert, player);
    }

    private static String plainReason(PlayerKickEvent event) {
        try {
            if (event.reason() != null) {
                return PlainTextComponentSerializer.plainText().serialize(event.reason());
            }
        } catch (Throwable ignored) {
            // Fall through to the legacy accessor for older server builds.
        }
        String legacy = event.getReason();
        return legacy == null ? "" : legacy;
    }

    private void append(String line) {
        try (FileWriter writer = new FileWriter(logFile, true)) {
            writer.write(line);
            writer.write(System.lineSeparator());
        } catch (IOException exception) {
            plugin.getLogger().warning("[KickGuard] Could not write log: " + exception.getMessage());
        }
    }

    private record Settings(
        boolean enabled,
        boolean cancel,
        List<String> patterns,
        boolean logFile,
        boolean notifyPlayer,
        String notifyMessage,
        boolean reportToStaff
    ) {
        static Settings disabled() {
            return new Settings(false, false, List.of(), false, false, "", false);
        }
    }
}
