package ru.shortener.infra;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.shortener.core.Settings;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AppConfigTest {
    private static final String CONFIG = """
            short.base-url=https://s.example
            short.code-length=8
            links.ttl=PT10M
            links.default-limit=5
            links.max-limit=50
            cleanup.interval=PT15S
            storage.path=data/links.tsv
            """;

    @TempDir
    Path directory;

    @Test
    void loadsSettingsAndResolvesStorageBesideConfig() throws IOException {
        Path configFile = Files.createDirectories(directory.resolve("settings")).resolve("app.properties");

        AppConfig config = AppConfig.load(Files.writeString(configFile, CONFIG));

        assertEquals(new Settings(URI.create("https://s.example"), Duration.ofMinutes(10), 5, 50, 8),
                config.settings());
        assertEquals(Duration.ofSeconds(15), config.cleanupInterval());
        assertEquals(configFile.getParent().resolve("data/links.tsv"), config.dataFile());
    }

    @Test
    void rejectsMissingRequiredKey() throws IOException {
        Path configFile = Files.writeString(directory.resolve("app.properties"),
                CONFIG.replace("links.ttl=PT10M", ""));

        assertThrows(IOException.class, () -> AppConfig.load(configFile));
    }

    @Test
    void rejectsInconsistentLimitsAndInvalidDurations() throws IOException {
        Path configFile = directory.resolve("app.properties");
        for (String invalidConfig : new String[]{
                CONFIG.replace("links.max-limit=50", "links.max-limit=4"),
                CONFIG.replace("links.ttl=PT10M", "links.ttl=minutes"),
                CONFIG.replace("links.ttl=PT10M", "links.ttl=PT0S"),
                CONFIG.replace("cleanup.interval=PT15S", "cleanup.interval=PT0S")
        }) {
            Files.writeString(configFile, invalidConfig);
            assertThrows(IOException.class, () -> AppConfig.load(configFile));
        }
    }
}
