package ru.shortener.infra;

import ru.shortener.core.Settings;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Properties;

public record AppConfig(Settings settings, Duration cleanupInterval, Path dataFile) {
    public static AppConfig load(Path path) throws IOException {
        Path configFile = path.toAbsolutePath().normalize();
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | IllegalArgumentException error) {
            throw new IOException("Не удалось прочитать настройки из " + configFile + ": "
                    + error.getMessage(), error);
        }

        try {
            Settings settings = new Settings(
                    baseUrl(properties), duration(properties, "links.ttl"),
                    integer(properties, "links.default-limit"), integer(properties, "links.max-limit"),
                    integer(properties, "short.code-length"));
            Duration interval = duration(properties, "cleanup.interval");
            if (interval.compareTo(Duration.ofMillis(1)) < 0 || interval.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException("cleanup.interval должен быть от PT0.001S до PT1H");
            }
            Path dataFile = configFile.getParent().resolve(required(properties, "storage.path")).normalize();
            if (dataFile.getFileName() == null || Files.isDirectory(dataFile)) {
                throw new IllegalArgumentException("storage.path должен указывать на файл");
            }
            if (isConfigFile(configFile, dataFile)) {
                throw new IllegalArgumentException("storage.path совпадает с файлом настроек");
            }
            return new AppConfig(settings, interval, dataFile);
        } catch (IOException | IllegalArgumentException error) {
            throw new IOException("Ошибка настроек в " + configFile + ": " + error.getMessage(), error);
        }
    }

    private static URI baseUrl(Properties properties) {
        String value = required(properties, "short.base-url");
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Некорректный URL в short.base-url", error);
        }
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Укажите значение " + key);
        }
        return value.strip();
    }

    private static int integer(Properties properties, String key) {
        String value = required(properties, key);
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(key + " должен быть целым числом", error);
        }
    }

    private static Duration duration(Properties properties, String key) {
        String value = required(properties, key);
        try {
            return Duration.parse(value);
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException(key + " должен быть длительностью в формате ISO 8601", error);
        }
    }

    private static boolean isConfigFile(Path configFile, Path dataFile) throws IOException {
        try {
            return configFile.equals(dataFile) || Files.isSameFile(configFile, dataFile);
        } catch (NoSuchFileException error) {
            return false;
        }
    }
}
