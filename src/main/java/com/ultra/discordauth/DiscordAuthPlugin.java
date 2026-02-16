package com.ultra.discordauth;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.plugin.java.JavaPlugin;

public final class DiscordAuthPlugin extends JavaPlugin {
    private LocalizationManager localizationManager;
    private DatabaseManager databaseManager;
    private AuthService authService;
    private DiscordBotService discordBotService;
    private BukkitTask reminderTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.localizationManager = new LocalizationManager(this);
        localizationManager.initialize();

        this.databaseManager = new DatabaseManager(this);
        databaseManager.initialize();

        this.authService = new AuthService(this, databaseManager, localizationManager);
        this.discordBotService = new DiscordBotService(this, databaseManager, authService, localizationManager);

        Bukkit.getPluginManager().registerEvents(new PlayerAuthListener(authService), this);

        DaCommand daCommand = new DaCommand(this, authService, localizationManager);
        PluginCommand command = getCommand("da");
        if (command != null) {
            command.setExecutor(daCommand);
            command.setTabCompleter(daCommand);
        }

        reminderTask = Bukkit.getScheduler().runTaskTimer(this, authService::tickReminders, 40L, 40L);
        discordBotService.startAsync();

        getLogger().info("DiscordAuth enabled.");
    }

    @Override
    public void onDisable() {
        if (reminderTask != null) {
            reminderTask.cancel();
        }

        if (discordBotService != null) {
            discordBotService.shutdown();
        }

        getLogger().info("DiscordAuth disabled.");
    }

    public void reloadAll() {
        reloadConfig();
        localizationManager.reload();
        authService.reloadFromConfig();
        discordBotService.restartAsync();
    }
}
