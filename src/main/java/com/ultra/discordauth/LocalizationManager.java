package com.ultra.discordauth;

import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class LocalizationManager {
    private static final List<String> BUILT_IN_LANGS = List.of("en", "ru", "es", "de", "fr", "pt-br");

    private final DiscordAuthPlugin plugin;
    private final Map<String, FileConfiguration> translations = new ConcurrentHashMap<>();

    private String defaultLanguage = "en";
    private String fallbackLanguage = "en";
    private boolean autoDetectMinecraftLocale = true;
    private boolean autoDetectDiscordLocale = true;

    public LocalizationManager(DiscordAuthPlugin plugin) {
        this.plugin = plugin;
    }

    public void initialize() {
        ensureLanguageFiles();
        reload();
    }

    public void reload() {
        defaultLanguage = normalizeTag(plugin.getConfig().getString("localization.default_language", "en"));
        fallbackLanguage = normalizeTag(plugin.getConfig().getString("localization.fallback_language", "en"));
        autoDetectMinecraftLocale = plugin.getConfig().getBoolean("localization.auto_detect_minecraft_locale", true);
        autoDetectDiscordLocale = plugin.getConfig().getBoolean("localization.auto_detect_discord_locale", true);

        File langDir = new File(plugin.getDataFolder(), "lang");
        if (!langDir.exists() && !langDir.mkdirs()) {
            plugin.getLogger().warning("Unable to create lang directory: " + langDir.getAbsolutePath());
        }

        translations.clear();
        File[] files = langDir.listFiles((dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".yml"));
        if (files != null) {
            for (File file : files) {
                String fileName = file.getName();
                String language = normalizeTag(fileName.substring(0, fileName.length() - 4));
                try {
                    FileConfiguration configuration = YamlConfiguration.loadConfiguration(file);
                    translations.put(language, configuration);
                } catch (Exception exception) {
                    plugin.getLogger().warning("Failed to load language file " + fileName + ": " + exception.getMessage());
                }
            }
        }

        if (translations.isEmpty()) {
            plugin.getLogger().warning("No language files loaded. Creating defaults again.");
            ensureLanguageFiles();
            reload();
            return;
        }

        if (!translations.containsKey(defaultLanguage)) {
            plugin.getLogger().warning("Default language '" + defaultLanguage + "' not found. Using fallback.");
            defaultLanguage = resolveAvailableLanguage(fallbackLanguage).orElseGet(() -> translations.keySet().iterator().next());
        }

        if (!translations.containsKey(fallbackLanguage)) {
            fallbackLanguage = defaultLanguage;
        }
    }

    public String defaultLanguage() {
        return defaultLanguage;
    }

    public String resolvePlayerLanguage(Player player) {
        if (!autoDetectMinecraftLocale) {
            return defaultLanguage;
        }

        return resolveLanguageTag(player.getLocale());
    }

    public String resolveSenderLanguage(CommandSender sender) {
        if (sender instanceof Player player) {
            return resolvePlayerLanguage(player);
        }
        return defaultLanguage;
    }

    public String resolveDiscordLanguage(String localeTag) {
        if (!autoDetectDiscordLocale) {
            return defaultLanguage;
        }

        return resolveLanguageTag(localeTag);
    }

    public String message(String language, String key) {
        return message(language, key, Map.of());
    }

    public String message(String language, String key, Map<String, String> placeholders) {
        String template = rawMessage(language, key)
                .or(() -> rawMessage(fallbackLanguage, key))
                .or(() -> rawMessage(defaultLanguage, key))
                .orElse(key);

        if (placeholders.isEmpty()) {
            return template;
        }

        String result = template;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            String value = entry.getValue() == null ? "" : entry.getValue();
            result = result.replace("{" + entry.getKey() + "}", value);
        }

        return result;
    }

    public String messageDefault(String key) {
        return message(defaultLanguage, key);
    }

    public String messageDefault(String key, Map<String, String> placeholders) {
        return message(defaultLanguage, key, placeholders);
    }

    public Set<String> loadedLanguages() {
        return translations.keySet();
    }

    private Optional<String> rawMessage(String language, String key) {
        String resolved = resolveAvailableLanguage(language).orElse(null);
        if (resolved == null) {
            return Optional.empty();
        }

        FileConfiguration config = translations.get(resolved);
        if (config == null) {
            return Optional.empty();
        }

        String value = config.getString(key);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }

        return Optional.of(value);
    }

    private String resolveLanguageTag(String rawTag) {
        String normalized = normalizeTag(rawTag);

        if (translations.containsKey(normalized)) {
            return normalized;
        }

        String aliasedFull = alias(normalized);
        if (translations.containsKey(aliasedFull)) {
            return aliasedFull;
        }

        int splitIndex = normalized.indexOf('-');
        String primary = splitIndex > 0 ? normalized.substring(0, splitIndex) : normalized;

        if (translations.containsKey(primary)) {
            return primary;
        }

        String aliasedPrimary = alias(primary);
        if (translations.containsKey(aliasedPrimary)) {
            return aliasedPrimary;
        }

        return defaultLanguage;
    }

    private Optional<String> resolveAvailableLanguage(String requestedTag) {
        String normalized = normalizeTag(requestedTag);
        if (translations.containsKey(normalized)) {
            return Optional.of(normalized);
        }

        String aliased = alias(normalized);
        if (translations.containsKey(aliased)) {
            return Optional.of(aliased);
        }

        int splitIndex = normalized.indexOf('-');
        String primary = splitIndex > 0 ? normalized.substring(0, splitIndex) : normalized;
        if (translations.containsKey(primary)) {
            return Optional.of(primary);
        }

        String aliasedPrimary = alias(primary);
        if (translations.containsKey(aliasedPrimary)) {
            return Optional.of(aliasedPrimary);
        }

        return Optional.empty();
    }

    private String alias(String language) {
        return switch (language) {
            case "pt" -> "pt-br";
            default -> language;
        };
    }

    private String normalizeTag(String languageTag) {
        if (languageTag == null || languageTag.isBlank()) {
            return "en";
        }

        return languageTag.trim().replace('_', '-').toLowerCase(Locale.ROOT);
    }

    private void ensureLanguageFiles() {
        File langDir = new File(plugin.getDataFolder(), "lang");
        if (!langDir.exists() && !langDir.mkdirs()) {
            plugin.getLogger().warning("Unable to create lang directory: " + langDir.getAbsolutePath());
            return;
        }

        for (String language : BUILT_IN_LANGS) {
            File outFile = new File(langDir, language + ".yml");
            if (!outFile.exists()) {
                plugin.saveResource("lang/" + language + ".yml", false);
            }
        }
    }
}