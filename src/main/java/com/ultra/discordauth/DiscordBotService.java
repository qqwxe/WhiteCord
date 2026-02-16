package com.ultra.discordauth;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import org.bukkit.Bukkit;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DiscordBotService extends ListenerAdapter {
    private static final String PANEL_BUTTON_ID = "da_survey";
    private static final String MODAL_ID = "da_modal";
    private static final String CONFIRM_PREFIX = "da_confirm:";
    private static final String CANCEL_PREFIX = "da_cancel:";
    private static final String PANEL_STATE_KEY = "panel_message_id";

    private final DiscordAuthPlugin plugin;
    private final DatabaseManager databaseManager;
    private final AuthService authService;
    private final LocalizationManager localizationManager;
    private final AtomicBoolean startStopLock = new AtomicBoolean(false);

    private volatile JDA jda;

    public DiscordBotService(DiscordAuthPlugin plugin,
                             DatabaseManager databaseManager,
                             AuthService authService,
                             LocalizationManager localizationManager) {
        this.plugin = plugin;
        this.databaseManager = databaseManager;
        this.authService = authService;
        this.localizationManager = localizationManager;
    }

    public void startAsync() {
        if (!authService.isDiscordConfigured()) {
            authService.setRuntimeAuthEnabled(false);
            plugin.getLogger().warning("Discord config is incomplete. Fill bot_token, guild_id and channel_id in config.yml");
            return;
        }

        if (!startStopLock.compareAndSet(false, true)) {
            return;
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                shutdownInternal();
                startBlocking();
            } finally {
                startStopLock.set(false);
            }
        });
    }

    public void restartAsync() {
        startAsync();
    }

    public void shutdown() {
        shutdownInternal();
    }

    public void postPanelNow() {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, this::upsertSurveyPanel);
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String buttonId = event.getButton().getId();
        if (buttonId == null) {
            return;
        }

        String language = userLanguage(String.valueOf(event.getUserLocale()));

        if (PANEL_BUTTON_ID.equals(buttonId)) {
            Modal modal = Modal.create(MODAL_ID, tr(language, "discord.modal.title"))
                    .addActionRow(TextInput.create("code", tr(language, "discord.modal.code.label"), TextInputStyle.SHORT)
                            .setPlaceholder(tr(language, "discord.modal.code.placeholder"))
                            .setRequired(true)
                            .setMinLength(6)
                            .setMaxLength(12)
                            .build())
                    .addActionRow(TextInput.create("why", tr(language, "discord.modal.why.label"), TextInputStyle.PARAGRAPH)
                            .setRequired(true)
                            .setMinLength(2)
                            .setMaxLength(500)
                            .build())
                    .addActionRow(TextInput.create("plans", tr(language, "discord.modal.plans.label"), TextInputStyle.PARAGRAPH)
                            .setRequired(true)
                            .setMinLength(2)
                            .setMaxLength(500)
                            .build())
                    .addActionRow(TextInput.create("nick", tr(language, "discord.modal.nick.label"), TextInputStyle.SHORT)
                            .setPlaceholder(tr(language, "discord.modal.nick.placeholder"))
                            .setRequired(false)
                            .setMaxLength(32)
                            .build())
                    .addActionRow(TextInput.create("extra", tr(language, "discord.modal.extra.label"), TextInputStyle.PARAGRAPH)
                            .setRequired(false)
                            .setMaxLength(500)
                            .build())
                    .build();

            event.replyModal(modal).queue();
            return;
        }

        if (buttonId.startsWith(CONFIRM_PREFIX)) {
            String code = buttonId.substring(CONFIRM_PREFIX.length());
            AuthService.ConfirmOutcome outcome = authService.confirmSurvey(code, event.getUser().getId());

            switch (outcome.status()) {
                case APPROVED -> {
                    assignAutoRole(event.getUser().getId());
                    String nickname = outcome.nickname() == null ? "player" : outcome.nickname();
                    event.reply(tr(language, "discord.reply.approved", Map.of("nick", nickname)))
                            .setEphemeral(true)
                            .queue();
                }
                case PENDING_MODERATION -> event.reply(tr(language, "discord.reply.pending"))
                        .setEphemeral(true)
                        .queue();
                case CODE_NOT_FOUND -> event.reply(tr(language, "discord.reply.code_not_found"))
                        .setEphemeral(true)
                        .queue();
                case CODE_USED_OR_EXPIRED -> event.reply(tr(language, "discord.reply.code_expired"))
                        .setEphemeral(true)
                        .queue();
                case SURVEY_NOT_FOUND -> event.reply(tr(language, "discord.reply.survey_missing"))
                        .setEphemeral(true)
                        .queue();
            }
            return;
        }

        if (buttonId.startsWith(CANCEL_PREFIX)) {
            event.reply(tr(language, "discord.reply.cancelled"))
                    .setEphemeral(true)
                    .queue();
        }
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!MODAL_ID.equals(event.getModalId())) {
            return;
        }

        String language = userLanguage(String.valueOf(event.getUserLocale()));
        String code = value(event, "code");
        String why = value(event, "why");
        String plans = value(event, "plans");
        String nick = value(event, "nick");
        String extra = value(event, "extra");

        AuthService.SubmitOutcome outcome = authService.submitSurvey(code, event.getUser().getId(), nick, why, plans, extra);

        switch (outcome.status()) {
            case OK -> event.reply(authService.getDiscordConfirmText(language))
                    .addActionRow(
                            Button.success(CONFIRM_PREFIX + outcome.code(), tr(language, "discord.button.confirm")),
                            Button.danger(CANCEL_PREFIX + outcome.code(), tr(language, "discord.button.cancel"))
                    )
                    .setEphemeral(true)
                    .queue();
            case REQUIRED_FIELDS_EMPTY -> event.reply(tr(language, "discord.reply.required_fields"))
                    .setEphemeral(true)
                    .queue();
            case CODE_NOT_FOUND -> event.reply(tr(language, "discord.reply.form_code_not_found"))
                    .setEphemeral(true)
                    .queue();
            case CODE_USED_OR_EXPIRED -> event.reply(tr(language, "discord.reply.form_code_expired"))
                    .setEphemeral(true)
                    .queue();
        }
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (!"da".equals(event.getName())) {
            return;
        }

        String language = userLanguage(String.valueOf(event.getUserLocale()));
        Member member = event.getMember();
        if (member == null || !member.hasPermission(Permission.ADMINISTRATOR)) {
            event.reply(tr(language, "discord.reply.no_permission"))
                    .setEphemeral(true)
                    .queue();
            return;
        }

        String sub = event.getSubcommandName();
        if (sub == null) {
            event.reply(tr(language, "discord.reply.slash_usage"))
                    .setEphemeral(true)
                    .queue();
            return;
        }

        switch (sub) {
            case "post" -> {
                Bukkit.getScheduler().runTaskAsynchronously(plugin, this::upsertSurveyPanel);
                event.reply(tr(language, "discord.reply.posting"))
                        .setEphemeral(true)
                        .queue();
            }
            case "reset" -> {
                OptionMapping option = event.getOption("user");
                if (option == null || option.getAsUser() == null) {
                    event.reply(tr(language, "discord.reply.reset_usage"))
                            .setEphemeral(true)
                            .queue();
                    return;
                }

                String discordId = option.getAsUser().getId();
                boolean removed = authService.unlinkByDiscordId(discordId);
                if (removed) {
                    event.reply(tr(language, "discord.reply.reset_ok"))
                            .setEphemeral(true)
                            .queue();
                } else {
                    event.reply(tr(language, "discord.reply.reset_not_found"))
                            .setEphemeral(true)
                            .queue();
                }
            }
            default -> event.reply(tr(language, "discord.reply.unknown_command"))
                    .setEphemeral(true)
                    .queue();
        }
    }

    private void startBlocking() {
        String token = authService.getDiscordToken();
        try {
            JDA localJda = JDABuilder.createDefault(token)
                    .enableIntents(GatewayIntent.GUILD_MEMBERS)
                    .setMemberCachePolicy(MemberCachePolicy.ALL)
                    .addEventListeners(this)
                    .build();

            localJda.awaitReady();
            this.jda = localJda;

            registerSlashCommands();
            upsertSurveyPanel();
            authService.setRuntimeAuthEnabled(true);

            plugin.getLogger().info("Discord bot connected.");
        } catch (InterruptedException e) {
            authService.setRuntimeAuthEnabled(false);
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("Discord startup interrupted.");
        } catch (Exception e) {
            authService.setRuntimeAuthEnabled(false);
            plugin.getLogger().severe("Failed to start Discord bot: " + e.getMessage());
        }
    }

    private void registerSlashCommands() {
        JDA localJda = jda;
        if (localJda == null) {
            return;
        }

        Guild guild = localJda.getGuildById(authService.getGuildId());
        if (guild == null) {
            plugin.getLogger().warning("Guild not found by id: " + authService.getGuildId());
            return;
        }

        String language = localizationManager.defaultLanguage();
        guild.updateCommands()
                .addCommands(
                        Commands.slash("da", tr(language, "discord.slash.root_desc"))
                                .addSubcommands(
                                        new SubcommandData("post", tr(language, "discord.slash.post_desc")),
                                        new SubcommandData("reset", tr(language, "discord.slash.reset_desc"))
                                                .addOption(OptionType.USER, "user", tr(language, "discord.slash.reset_user_desc"), true)
                                )
                )
                .queue(
                        success -> plugin.getLogger().info("Discord slash commands registered."),
                        error -> plugin.getLogger().warning("Failed to register slash commands: " + error.getMessage())
                );
    }

    private void upsertSurveyPanel() {
        JDA localJda = jda;
        if (localJda == null) {
            return;
        }

        TextChannel channel = localJda.getTextChannelById(authService.getChannelId());
        if (channel == null) {
            plugin.getLogger().warning("Channel not found by id: " + authService.getChannelId());
            return;
        }

        String language = localizationManager.defaultLanguage();
        String panelText = authService.getDiscordPanelText(language);
        Button surveyButton = Button.primary(PANEL_BUTTON_ID, tr(language, "discord.button.survey"));

        Message panelMessage = resolvePanelMessage(channel, localJda.getSelfUser().getId());
        try {
            if (panelMessage != null) {
                panelMessage.editMessage(panelText)
                        .setComponents(ActionRow.of(surveyButton))
                        .complete();
                databaseManager.setState(PANEL_STATE_KEY, panelMessage.getId());
                return;
            }

            Message newMessage = channel.sendMessage(panelText)
                    .setComponents(ActionRow.of(surveyButton))
                    .complete();
            databaseManager.setState(PANEL_STATE_KEY, newMessage.getId());
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to post/update survey panel: " + e.getMessage());
        }
    }

    private Message resolvePanelMessage(TextChannel channel, String selfUserId) {
        Optional<String> storedId = databaseManager.getState(PANEL_STATE_KEY);
        if (storedId.isPresent()) {
            try {
                return channel.retrieveMessageById(storedId.get()).complete();
            } catch (Exception ignored) {
                // Search recent messages next.
            }
        }

        List<Message> recentMessages = channel.getHistory().retrievePast(30).complete();
        for (Message message : recentMessages) {
            if (!message.getAuthor().getId().equals(selfUserId)) {
                continue;
            }
            if (message.getButtons().stream().anyMatch(button -> PANEL_BUTTON_ID.equals(button.getId()))) {
                return message;
            }
        }

        return null;
    }

    private void assignAutoRole(String discordId) {
        String roleId = authService.getAutoRoleId();
        if (roleId.isEmpty()) {
            return;
        }

        JDA localJda = jda;
        if (localJda == null) {
            return;
        }

        Guild guild = localJda.getGuildById(authService.getGuildId());
        if (guild == null) {
            return;
        }

        Role role = guild.getRoleById(roleId);
        if (role == null) {
            plugin.getLogger().warning("Auto role not found by id: " + roleId);
            return;
        }

        guild.retrieveMemberById(discordId).queue(member ->
                        guild.addRoleToMember(member, role).queue(
                                success -> {
                                },
                                error -> plugin.getLogger().warning("Failed to assign auto-role: " + error.getMessage())
                        ),
                error -> plugin.getLogger().warning("Failed to retrieve member for auto-role: " + error.getMessage())
        );
    }

    private void shutdownInternal() {
        authService.setRuntimeAuthEnabled(false);
        JDA local = this.jda;
        this.jda = null;
        if (local != null) {
            local.shutdownNow();
        }
    }

    private String value(ModalInteractionEvent event, String id) {
        return Optional.ofNullable(event.getValue(id))
                .map(mapping -> mapping.getAsString().trim())
                .orElse("");
    }

    private String userLanguage(String localeTag) {
        return authService.resolveDiscordLanguage(localeTag);
    }

    private String tr(String language, String key) {
        return authService.tr(language, key);
    }

    private String tr(String language, String key, Map<String, String> placeholders) {
        return authService.tr(language, key, placeholders);
    }
}