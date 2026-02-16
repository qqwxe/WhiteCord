package com.ultra.discordauth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class AuthService {
    public enum SubmitStatus {
        OK,
        CODE_NOT_FOUND,
        CODE_USED_OR_EXPIRED,
        REQUIRED_FIELDS_EMPTY
    }

    public enum ConfirmStatus {
        APPROVED,
        CODE_NOT_FOUND,
        CODE_USED_OR_EXPIRED,
        SURVEY_NOT_FOUND,
        PENDING_MODERATION
    }

    public record SubmitOutcome(SubmitStatus status, String code, String nickname) {}

    public record ConfirmOutcome(ConfirmStatus status, UUID uuid, String nickname) {}

    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 6;

    private final DiscordAuthPlugin plugin;
    private final DatabaseManager databaseManager;
    private final LocalizationManager localizationManager;
    private final Map<UUID, String> blockedPlayers = new ConcurrentHashMap<>();

    private volatile boolean runtimeAuthEnabled;
    private int codeTtlMinutes;
    private boolean moderationEnabled;
    private String inviteUrl;
    private List<String> allowedCommandsBeforeAuth;
    private int cleanupTicker;

    public AuthService(DiscordAuthPlugin plugin, DatabaseManager databaseManager, LocalizationManager localizationManager) {
        this.plugin = plugin;
        this.databaseManager = databaseManager;
        this.localizationManager = localizationManager;
        reloadFromConfig();
    }

    public void reloadFromConfig() {
        codeTtlMinutes = Math.max(1, plugin.getConfig().getInt("advanced.code_ttl_minutes", 10));
        moderationEnabled = plugin.getConfig().getBoolean("advanced.moderation_enabled", false);

        inviteUrl = plugin.getConfig().getString("discord.invite_url", "https://discord.gg/your-invite");

        allowedCommandsBeforeAuth = plugin.getConfig().getStringList("advanced.allowed_commands_before_auth")
                .stream()
                .map(command -> command.trim().toLowerCase(Locale.ROOT))
                .filter(command -> !command.isEmpty())
                .toList();

        if (!isDiscordConfigured()) {
            runtimeAuthEnabled = false;
            blockedPlayers.clear();
        }
    }

    public boolean isDiscordConfigured() {
        String token = plugin.getConfig().getString("discord.bot_token", "").trim();
        String guildId = plugin.getConfig().getString("discord.guild_id", "").trim();
        String channelId = plugin.getConfig().getString("discord.channel_id", "").trim();
        return !token.isEmpty() && !guildId.isEmpty() && !channelId.isEmpty();
    }

    public String getDiscordToken() {
        return plugin.getConfig().getString("discord.bot_token", "").trim();
    }

    public String getGuildId() {
        return plugin.getConfig().getString("discord.guild_id", "").trim();
    }

    public String getChannelId() {
        return plugin.getConfig().getString("discord.channel_id", "").trim();
    }

    public String getAutoRoleId() {
        return plugin.getConfig().getString("advanced.auto_role_id", "").trim();
    }

    public String defaultLanguage() {
        return localizationManager.defaultLanguage();
    }

    public String resolvePlayerLanguage(Player player) {
        return localizationManager.resolvePlayerLanguage(player);
    }

    public String resolveSenderLanguage(CommandSender sender) {
        return localizationManager.resolveSenderLanguage(sender);
    }

    public String resolveDiscordLanguage(String localeTag) {
        return localizationManager.resolveDiscordLanguage(localeTag);
    }

    public String tr(String language, String key) {
        return localizationManager.message(language, key);
    }

    public String tr(String language, String key, Map<String, String> placeholders) {
        return localizationManager.message(language, key, placeholders);
    }

    public String getDiscordPanelText(String language) {
        return tr(language, "discord.panel", invitePlaceholders(null));
    }

    public String getDiscordConfirmText(String language) {
        return tr(language, "discord.confirm_prompt");
    }

    public void handleJoin(Player player) {
        if (!isAuthEnforced()) {
            blockedPlayers.remove(player.getUniqueId());
            return;
        }

        UUID uuid = player.getUniqueId();
        if (isApproved(uuid)) {
            blockedPlayers.remove(uuid);
            ensureWhitelisted(uuid);
            return;
        }

        String code = getOrCreateCode(uuid, player.getName());
        blockedPlayers.put(uuid, code);
        sendFullPrompt(player, code);
    }

    public void handleQuit(Player player) {
        blockedPlayers.remove(player.getUniqueId());
    }

    public boolean isBlocked(UUID uuid) {
        return isAuthEnforced() && blockedPlayers.containsKey(uuid);
    }

    public void sendBlockedCommandMessage(Player player) {
        String code = getCurrentCode(player.getUniqueId());
        String language = resolvePlayerLanguage(player);
        player.sendMessage(tr(language, "player.command_blocked", invitePlaceholders(code)));
    }

    public boolean isCommandAllowed(String rawCommand) {
        String lowered = rawCommand.toLowerCase(Locale.ROOT);
        if (lowered.startsWith("/da")) {
            return true;
        }

        return allowedCommandsBeforeAuth.stream().anyMatch(lowered::startsWith);
    }

    public SubmitOutcome submitSurvey(String rawCode,
                                      String discordId,
                                      String nickname,
                                      String whyAnswer,
                                      String plansAnswer,
                                      String extraAnswer) {
        String code = normalizeCode(rawCode);
        if (whyAnswer == null || whyAnswer.isBlank() || plansAnswer == null || plansAnswer.isBlank()) {
            return new SubmitOutcome(SubmitStatus.REQUIRED_FIELDS_EMPTY, code, nickname);
        }

        Optional<DatabaseManager.CodeSession> sessionOptional = databaseManager.getCode(code);
        if (sessionOptional.isEmpty()) {
            return new SubmitOutcome(SubmitStatus.CODE_NOT_FOUND, code, nickname);
        }

        DatabaseManager.CodeSession session = sessionOptional.get();
        long now = System.currentTimeMillis();
        if (session.used() || session.expiresAt() <= now) {
            return new SubmitOutcome(SubmitStatus.CODE_USED_OR_EXPIRED, code, nickname);
        }

        String resolvedNick = (nickname == null || nickname.isBlank()) ? session.nickname() : nickname.trim();
        String resolvedExtra = extraAnswer == null ? "" : extraAnswer.trim();

        databaseManager.saveSurvey(
                code,
                discordId,
                session.uuid(),
                resolvedNick,
                whyAnswer.trim(),
                plansAnswer.trim(),
                resolvedExtra,
                now
        );

        return new SubmitOutcome(SubmitStatus.OK, code, resolvedNick);
    }

    public ConfirmOutcome confirmSurvey(String rawCode, String discordId) {
        String code = normalizeCode(rawCode);
        Optional<DatabaseManager.CodeSession> sessionOptional = databaseManager.getCode(code);
        if (sessionOptional.isEmpty()) {
            return new ConfirmOutcome(ConfirmStatus.CODE_NOT_FOUND, null, null);
        }

        DatabaseManager.CodeSession session = sessionOptional.get();
        long now = System.currentTimeMillis();
        if (session.used() || session.expiresAt() <= now) {
            return new ConfirmOutcome(ConfirmStatus.CODE_USED_OR_EXPIRED, session.uuid(), session.nickname());
        }

        if (!databaseManager.hasSurvey(code, discordId)) {
            return new ConfirmOutcome(ConfirmStatus.SURVEY_NOT_FOUND, session.uuid(), session.nickname());
        }

        databaseManager.markCodeUsed(code, discordId);

        if (moderationEnabled) {
            databaseManager.upsertLink(session.uuid(), session.nickname(), discordId, "PENDING", now);
            return new ConfirmOutcome(ConfirmStatus.PENDING_MODERATION, session.uuid(), session.nickname());
        }

        databaseManager.upsertLink(session.uuid(), session.nickname(), discordId, "APPROVED", now);
        grantAccess(session.uuid(), session.nickname());
        return new ConfirmOutcome(ConfirmStatus.APPROVED, session.uuid(), session.nickname());
    }

    public boolean isApproved(UUID uuid) {
        return databaseManager.getLinkByUuid(uuid)
                .map(linkInfo -> "APPROVED".equalsIgnoreCase(linkInfo.status()))
                .orElse(false);
    }

    public Optional<DatabaseManager.LinkInfo> getStatusByNickname(String nickname) {
        return databaseManager.getLinkByNickname(nickname);
    }

    public boolean unlinkByNickname(String nickname) {
        Optional<UUID> uuidOptional = databaseManager.unlinkByNickname(nickname);
        if (uuidOptional.isEmpty()) {
            return false;
        }

        UUID uuid = uuidOptional.get();
        Bukkit.getScheduler().runTask(plugin, () -> {
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
            offlinePlayer.setWhitelisted(false);
            blockedPlayers.remove(uuid);

            Player online = Bukkit.getPlayer(uuid);
            if (online != null) {
                handleJoin(online);
            }
        });
        return true;
    }

    public boolean unlinkByDiscordId(String discordId) {
        Optional<UUID> uuidOptional = databaseManager.unlinkByDiscordId(discordId);
        if (uuidOptional.isEmpty()) {
            return false;
        }

        UUID uuid = uuidOptional.get();
        Bukkit.getScheduler().runTask(plugin, () -> {
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
            offlinePlayer.setWhitelisted(false);
            blockedPlayers.remove(uuid);

            Player online = Bukkit.getPlayer(uuid);
            if (online != null) {
                handleJoin(online);
            }
        });

        return true;
    }

    public void tickReminders() {
        if (!isAuthEnforced()) {
            blockedPlayers.clear();
            return;
        }

        if (++cleanupTicker >= 60) {
            cleanupTicker = 0;
            databaseManager.cleanupCodes(System.currentTimeMillis());
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            if (isApproved(uuid)) {
                blockedPlayers.remove(uuid);
                continue;
            }

            if (!blockedPlayers.containsKey(uuid)) {
                blockedPlayers.put(uuid, getOrCreateCode(uuid, player.getName()));
            }

            String code = blockedPlayers.get(uuid);
            if (code == null) {
                continue;
            }

            if (!databaseManager.isCodeUsable(code, System.currentTimeMillis())) {
                code = getOrCreateCode(uuid, player.getName());
                blockedPlayers.put(uuid, code);
                String language = resolvePlayerLanguage(player);
                player.sendMessage(tr(language, "player.code_expired", invitePlaceholders(code)));
            }

            sendActionBar(player, code);
        }
    }

    public String getOrCreateCode(UUID uuid, String nickname) {
        long now = System.currentTimeMillis();
        Optional<DatabaseManager.CodeSession> active = databaseManager.getActiveCodeByUuid(uuid, now);
        if (active.isPresent()) {
            return active.get().code();
        }

        String code = generateUniqueCode();
        long expiresAt = now + Duration.ofMinutes(codeTtlMinutes).toMillis();
        databaseManager.storeCode(code, uuid, nickname, now, expiresAt);
        return code;
    }

    public String getCurrentCode(UUID uuid) {
        return blockedPlayers.get(uuid);
    }

    public void setRuntimeAuthEnabled(boolean enabled) {
        this.runtimeAuthEnabled = enabled;
        if (!enabled) {
            blockedPlayers.clear();
        }
    }

    public boolean isAuthEnforced() {
        return runtimeAuthEnabled && isDiscordConfigured();
    }

    public void grantAccess(UUID uuid, String nickname) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            ensureWhitelisted(uuid);
            blockedPlayers.remove(uuid);
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                String language = resolvePlayerLanguage(player);
                player.sendMessage(tr(language, "player.access_granted", Map.of("nick", nickname == null ? "" : nickname)));
            }
        });
    }

    private void ensureWhitelisted(UUID uuid) {
        OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
        if (!offlinePlayer.isWhitelisted()) {
            offlinePlayer.setWhitelisted(true);
        }
    }

    private String generateUniqueCode() {
        String code;
        do {
            StringBuilder builder = new StringBuilder(CODE_LENGTH);
            ThreadLocalRandom random = ThreadLocalRandom.current();
            for (int i = 0; i < CODE_LENGTH; i++) {
                builder.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
            }
            code = builder.toString();
        } while (databaseManager.codeExists(code));

        return code;
    }

    private void sendFullPrompt(Player player, String code) {
        String language = resolvePlayerLanguage(player);
        Map<String, String> placeholders = invitePlaceholders(code);

        player.showTitle(Title.title(
                Component.text(tr(language, "player.title", placeholders)),
                Component.text(tr(language, "player.subtitle", placeholders))
        ));
        sendActionBar(player, code);
        player.sendMessage(tr(language, "player.chat", placeholders));
    }

    private void sendActionBar(Player player, String code) {
        String language = resolvePlayerLanguage(player);
        player.sendActionBar(Component.text(tr(language, "player.actionbar", invitePlaceholders(code))));
    }

    private Map<String, String> invitePlaceholders(String code) {
        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("invite_url", inviteUrl == null ? "" : inviteUrl);
        placeholders.put("code", code == null ? "" : code);
        return placeholders;
    }

    private String normalizeCode(String rawCode) {
        if (rawCode == null) {
            return "";
        }
        return rawCode.replace(" ", "").trim().toUpperCase(Locale.ROOT);
    }
}