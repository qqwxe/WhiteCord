package com.ultra.discordauth;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class DaCommand implements CommandExecutor, TabCompleter {
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final DiscordAuthPlugin plugin;
    private final AuthService authService;
    private final LocalizationManager localizationManager;

    public DaCommand(DiscordAuthPlugin plugin, AuthService authService, LocalizationManager localizationManager) {
        this.plugin = plugin;
        this.authService = authService;
        this.localizationManager = localizationManager;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String language = localizationManager.resolveSenderLanguage(sender);

        if (args.length == 0) {
            sender.sendMessage(ChatColor.YELLOW + authService.tr(language, "command.usage_root"));
            return true;
        }

        String subCommand = args[0].toLowerCase(Locale.ROOT);
        switch (subCommand) {
            case "reload" -> {
                plugin.reloadAll();
                sender.sendMessage(ChatColor.GREEN + authService.tr(language, "command.reload_ok"));
                return true;
            }
            case "status" -> {
                if (args.length < 2) {
                    sender.sendMessage(ChatColor.RED + authService.tr(language, "command.usage_status"));
                    return true;
                }

                String nickname = args[1];
                authService.getStatusByNickname(nickname).ifPresentOrElse(linkInfo -> {
                    String approvedAt = TIME_FORMATTER.format(Instant.ofEpochMilli(linkInfo.approvedAt()));
                    sender.sendMessage(ChatColor.GREEN + authService.tr(language, "command.status_nick", Map.of("nick", linkInfo.nickname())));
                    sender.sendMessage(ChatColor.GRAY + authService.tr(language, "command.status_uuid", Map.of("uuid", linkInfo.uuid().toString())));
                    sender.sendMessage(ChatColor.GRAY + authService.tr(language, "command.status_discord_id", Map.of("discord_id", linkInfo.discordId())));
                    sender.sendMessage(ChatColor.GRAY + authService.tr(language, "command.status_state", Map.of("state", linkInfo.status())));
                    sender.sendMessage(ChatColor.GRAY + authService.tr(language, "command.status_when", Map.of("time", approvedAt)));
                }, () -> sender.sendMessage(ChatColor.YELLOW + authService.tr(language, "command.status_not_found", Map.of("nick", nickname))));
                return true;
            }
            case "unlink" -> {
                if (args.length < 2) {
                    sender.sendMessage(ChatColor.RED + authService.tr(language, "command.usage_unlink"));
                    return true;
                }

                String nickname = args[1];
                boolean removed = authService.unlinkByNickname(nickname);
                if (removed) {
                    sender.sendMessage(ChatColor.GREEN + authService.tr(language, "command.unlink_ok", Map.of("nick", nickname)));
                } else {
                    sender.sendMessage(ChatColor.YELLOW + authService.tr(language, "command.unlink_not_found", Map.of("nick", nickname)));
                }
                return true;
            }
            default -> {
                sender.sendMessage(ChatColor.YELLOW + authService.tr(language, "command.usage_root"));
                return true;
            }
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> variants = List.of("reload", "status", "unlink");
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return variants.stream().filter(value -> value.startsWith(prefix)).toList();
        }

        if (args.length == 2 && ("status".equalsIgnoreCase(args[0]) || "unlink".equalsIgnoreCase(args[0]))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> names = new ArrayList<>();
            plugin.getServer().getOnlinePlayers().forEach(player -> {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    names.add(player.getName());
                }
            });
            return names;
        }

        return List.of();
    }
}