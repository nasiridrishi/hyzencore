package com.hyzensmp.core.storage;

import org.bukkit.configuration.ConfigurationSection;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Connection settings for {@link PostgresDatabase}, read from {@code storage.postgres} in config.yml. */
public record DatabaseSettings(
        String host, int port, String database, String user, String password, int poolSize) {

    // Credentials are ${ENV_VAR} references so they live in the environment, never in the repo.
    private static final Pattern ENV_REFERENCE = Pattern.compile("^\\$\\{([A-Za-z_][A-Za-z0-9_]*)}$");

    public static DatabaseSettings from(ConfigurationSection section) {
        if (section == null) {
            throw new IllegalStateException("storage.postgres is missing from config.yml");
        }
        String port = resolve(section.getString("port", "5432"), "port");
        int parsedPort;
        try {
            parsedPort = Integer.parseInt(port.trim());
        } catch (NumberFormatException bad) {
            throw new IllegalStateException("storage.postgres.port is not a number: " + port);
        }
        return new DatabaseSettings(
                resolve(section.getString("host", "127.0.0.1"), "host"),
                parsedPort,
                resolve(section.getString("database", "hyzen"), "database"),
                resolve(section.getString("user", "hyzen"), "user"),
                resolve(section.getString("password", ""), "password"),
                Math.max(2, Math.min(32, section.getInt("pool-size", 6))));
    }

    public String jdbcUrl() {
        return "jdbc:postgresql://" + host + ":" + port + "/" + database;
    }

    private static String resolve(String raw, String key) {
        if (raw == null) {
            return "";
        }
        Matcher matcher = ENV_REFERENCE.matcher(raw.trim());
        if (!matcher.matches()) {
            return raw;
        }
        String name = matcher.group(1);
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "storage.postgres." + key + " points at environment variable " + name + ", which is not set");
        }
        return value;
    }
}
