package com.ultra.discordauth;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.UUID;

public final class DatabaseManager {
    public record CodeSession(String code, UUID uuid, String nickname, long createdAt, long expiresAt, boolean used) {}

    public record LinkInfo(UUID uuid, String nickname, String discordId, String status, long approvedAt) {}

    private final DiscordAuthPlugin plugin;
    private final File databaseFile;
    private final String jdbcUrl;

    public DatabaseManager(DiscordAuthPlugin plugin) {
        this.plugin = plugin;
        this.databaseFile = new File(plugin.getDataFolder(), "data.db");
        this.jdbcUrl = "jdbc:sqlite:" + databaseFile.getAbsolutePath();
    }

    public void initialize() {
        if (!plugin.getDataFolder().exists() && !plugin.getDataFolder().mkdirs()) {
            throw new IllegalStateException("Unable to create plugin data folder: " + plugin.getDataFolder());
        }

        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("SQLite JDBC driver not found", e);
        }

        try (Connection connection = getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL;");
            statement.execute("PRAGMA foreign_keys=ON;");

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS links (
                        uuid TEXT PRIMARY KEY,
                        nickname TEXT NOT NULL,
                        discord_id TEXT NOT NULL UNIQUE,
                        status TEXT NOT NULL,
                        approved_at INTEGER NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS codes (
                        code TEXT PRIMARY KEY,
                        uuid TEXT NOT NULL,
                        nickname TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        expires_at INTEGER NOT NULL,
                        used INTEGER NOT NULL DEFAULT 0,
                        used_by_discord_id TEXT
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS surveys (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        code TEXT NOT NULL,
                        discord_id TEXT NOT NULL,
                        uuid TEXT NOT NULL,
                        nickname TEXT NOT NULL,
                        why_answer TEXT NOT NULL,
                        plans_answer TEXT NOT NULL,
                        extra_answer TEXT,
                        created_at INTEGER NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS bot_state (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """);

            statement.execute("CREATE INDEX IF NOT EXISTS idx_codes_uuid ON codes(uuid);");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_codes_expires ON codes(expires_at);");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_surveys_code_discord ON surveys(code, discord_id);");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_links_nickname ON links(nickname);");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize database", e);
        }
    }

    public synchronized void storeCode(String code, UUID uuid, String nickname, long createdAt, long expiresAt) {
        String sql = "INSERT INTO codes(code, uuid, nickname, created_at, expires_at, used) VALUES (?, ?, ?, ?, ?, 0)";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            statement.setString(2, uuid.toString());
            statement.setString(3, nickname);
            statement.setLong(4, createdAt);
            statement.setLong(5, expiresAt);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to store auth code", e);
        }
    }

    public boolean codeExists(String code) {
        String sql = "SELECT 1 FROM codes WHERE code = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to check code", e);
        }
    }

    public Optional<CodeSession> getCode(String code) {
        String sql = "SELECT code, uuid, nickname, created_at, expires_at, used FROM codes WHERE code = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                UUID uuid = parseUuid(resultSet.getString("uuid"));
                if (uuid == null) {
                    return Optional.empty();
                }

                return Optional.of(new CodeSession(
                        resultSet.getString("code"),
                        uuid,
                        resultSet.getString("nickname"),
                        resultSet.getLong("created_at"),
                        resultSet.getLong("expires_at"),
                        resultSet.getInt("used") == 1
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load code", e);
        }
    }

    public Optional<CodeSession> getActiveCodeByUuid(UUID uuid, long nowEpochMillis) {
        String sql = """
                SELECT code, uuid, nickname, created_at, expires_at, used
                FROM codes
                WHERE uuid = ? AND used = 0 AND expires_at > ?
                ORDER BY created_at DESC
                LIMIT 1
                """;
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            statement.setLong(2, nowEpochMillis);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                UUID parsedUuid = parseUuid(resultSet.getString("uuid"));
                if (parsedUuid == null) {
                    return Optional.empty();
                }

                return Optional.of(new CodeSession(
                        resultSet.getString("code"),
                        parsedUuid,
                        resultSet.getString("nickname"),
                        resultSet.getLong("created_at"),
                        resultSet.getLong("expires_at"),
                        resultSet.getInt("used") == 1
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load active code", e);
        }
    }

    public boolean isCodeUsable(String code, long nowEpochMillis) {
        String sql = "SELECT 1 FROM codes WHERE code = ? AND used = 0 AND expires_at > ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            statement.setLong(2, nowEpochMillis);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to validate code", e);
        }
    }

    public synchronized void markCodeUsed(String code, String discordId) {
        String sql = "UPDATE codes SET used = 1, used_by_discord_id = ? WHERE code = ?";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, discordId);
            statement.setString(2, code);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark code as used", e);
        }
    }

    public synchronized void saveSurvey(String code,
                                        String discordId,
                                        UUID uuid,
                                        String nickname,
                                        String whyAnswer,
                                        String plansAnswer,
                                        String extraAnswer,
                                        long createdAt) {
        String sql = """
                INSERT INTO surveys(code, discord_id, uuid, nickname, why_answer, plans_answer, extra_answer, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            statement.setString(2, discordId);
            statement.setString(3, uuid.toString());
            statement.setString(4, nickname);
            statement.setString(5, whyAnswer);
            statement.setString(6, plansAnswer);
            statement.setString(7, extraAnswer);
            statement.setLong(8, createdAt);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save survey", e);
        }
    }

    public boolean hasSurvey(String code, String discordId) {
        String sql = "SELECT 1 FROM surveys WHERE code = ? AND discord_id = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, code);
            statement.setString(2, discordId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify survey", e);
        }
    }

    public synchronized void upsertLink(UUID uuid, String nickname, String discordId, String status, long approvedAt) {
        String deleteSql = "DELETE FROM links WHERE uuid = ? OR discord_id = ?";
        String insertSql = "INSERT INTO links(uuid, nickname, discord_id, status, approved_at) VALUES (?, ?, ?, ?, ?)";

        try (Connection connection = getConnection()) {
            connection.setAutoCommit(false);

            try (PreparedStatement deleteStatement = connection.prepareStatement(deleteSql)) {
                deleteStatement.setString(1, uuid.toString());
                deleteStatement.setString(2, discordId);
                deleteStatement.executeUpdate();
            }

            try (PreparedStatement insertStatement = connection.prepareStatement(insertSql)) {
                insertStatement.setString(1, uuid.toString());
                insertStatement.setString(2, nickname);
                insertStatement.setString(3, discordId);
                insertStatement.setString(4, status);
                insertStatement.setLong(5, approvedAt);
                insertStatement.executeUpdate();
            }

            connection.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save link", e);
        }
    }

    public Optional<LinkInfo> getLinkByUuid(UUID uuid) {
        String sql = "SELECT uuid, nickname, discord_id, status, approved_at FROM links WHERE uuid = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                UUID parsedUuid = parseUuid(resultSet.getString("uuid"));
                if (parsedUuid == null) {
                    return Optional.empty();
                }

                return Optional.of(new LinkInfo(
                        parsedUuid,
                        resultSet.getString("nickname"),
                        resultSet.getString("discord_id"),
                        resultSet.getString("status"),
                        resultSet.getLong("approved_at")
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load link by uuid", e);
        }
    }

    public Optional<LinkInfo> getLinkByNickname(String nickname) {
        String sql = "SELECT uuid, nickname, discord_id, status, approved_at FROM links WHERE lower(nickname) = lower(?) LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, nickname);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                UUID parsedUuid = parseUuid(resultSet.getString("uuid"));
                if (parsedUuid == null) {
                    return Optional.empty();
                }

                return Optional.of(new LinkInfo(
                        parsedUuid,
                        resultSet.getString("nickname"),
                        resultSet.getString("discord_id"),
                        resultSet.getString("status"),
                        resultSet.getLong("approved_at")
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load link by nickname", e);
        }
    }

    public Optional<LinkInfo> getLinkByDiscordId(String discordId) {
        String sql = "SELECT uuid, nickname, discord_id, status, approved_at FROM links WHERE discord_id = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, discordId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                UUID parsedUuid = parseUuid(resultSet.getString("uuid"));
                if (parsedUuid == null) {
                    return Optional.empty();
                }

                return Optional.of(new LinkInfo(
                        parsedUuid,
                        resultSet.getString("nickname"),
                        resultSet.getString("discord_id"),
                        resultSet.getString("status"),
                        resultSet.getLong("approved_at")
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load link by discord id", e);
        }
    }

    public synchronized Optional<UUID> unlinkByNickname(String nickname) {
        Optional<LinkInfo> linkInfo = getLinkByNickname(nickname);
        if (linkInfo.isEmpty()) {
            return Optional.empty();
        }

        String sql = "DELETE FROM links WHERE uuid = ?";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, linkInfo.get().uuid().toString());
            statement.executeUpdate();
            return Optional.of(linkInfo.get().uuid());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to unlink by nickname", e);
        }
    }

    public synchronized Optional<UUID> unlinkByDiscordId(String discordId) {
        Optional<LinkInfo> linkInfo = getLinkByDiscordId(discordId);
        if (linkInfo.isEmpty()) {
            return Optional.empty();
        }

        String sql = "DELETE FROM links WHERE discord_id = ?";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, discordId);
            statement.executeUpdate();
            return Optional.of(linkInfo.get().uuid());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to unlink by discord id", e);
        }
    }

    public synchronized void setState(String key, String value) {
        String sql = "INSERT INTO bot_state(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            statement.setString(2, value);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to set bot state", e);
        }
    }

    public Optional<String> getState(String key) {
        String sql = "SELECT value FROM bot_state WHERE key = ? LIMIT 1";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(resultSet.getString("value"));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read bot state", e);
        }
    }

    public synchronized void cleanupCodes(long nowEpochMillis) {
        String sql = "DELETE FROM codes WHERE expires_at < ? AND used = 0";
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowEpochMillis - (24L * 60L * 60L * 1000L));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to cleanup codes", e);
        }
    }

    private Connection getConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl);
    }

    private UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException exception) {
            plugin.getLogger().warning("Invalid UUID in database: " + raw);
            return null;
        }
    }
}
