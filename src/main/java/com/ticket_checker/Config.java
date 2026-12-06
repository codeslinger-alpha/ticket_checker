package com.ticket_checker;

import io.github.cdimascio.dotenv.Dotenv;

public final class Config {

    private static final Dotenv DOTENV = Dotenv.configure()
            .ignoreIfMissing()
            .ignoreIfMalformed()
            .load();

    private Config() {}

    public static String get(String key) {
        return DOTENV.get(key);
    }

    public static String get(String key, String defaultValue) {
        return DOTENV.get(key, defaultValue);
    }

    public static String require(String key) {
        String value = get(key);

        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing required configuration: " + key);
        }

        return value;
    }
}