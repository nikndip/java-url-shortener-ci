package ru.shortener.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.shortener.core.InactiveReason;
import ru.shortener.core.LinkState;
import ru.shortener.core.Settings;
import ru.shortener.core.ShortenerService;
import ru.shortener.infra.FileLinkRepository;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShortenerCliTest {
    private static final UUID FIRST_OWNER = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID SECOND_OWNER = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final String FIRST_SHORT_URL = "https://s.example/ABC001";
    private static final String SECOND_SHORT_URL = "https://s.example/ABC002";
    private static final URI TARGET = URI.create("https://example.com/original");

    @TempDir
    Path directory;

    private final List<URI> opened = new ArrayList<>();

    @Test
    void createsSeparateIdentitiesAndOpensBareShortUrl() throws IOException {
        FileLinkRepository repository = new FileLinkRepository(directory.resolve("links.tsv"));
        String output = run(repository, """
                whoami
                shorten https://example.com/original 1
                new-user
                shorten https://example.com/original
                use %s
                whoami
                %s
                %s
                notifications
                exit
                """.formatted(FIRST_OWNER, FIRST_SHORT_URL, FIRST_SHORT_URL));

        assertTrue(output.contains("UUID: " + FIRST_OWNER), output);
        assertTrue(output.contains("UUID: " + SECOND_OWNER), output);
        assertTrue(output.contains("Короткая ссылка: " + FIRST_SHORT_URL), output);
        assertTrue(output.contains("Короткая ссылка: " + SECOND_SHORT_URL), output);
        assertTrue(output.contains("лимит переходов исчерпан"), output);
        assertEquals(List.of(TARGET), opened);

        LinkState state = repository.load();
        assertFalse(state.active().containsKey("ABC001"));
        assertEquals(SECOND_OWNER, state.active().get("ABC002").owner());
        assertEquals(FIRST_OWNER, state.retired().get("ABC001").owner());
        assertEquals(InactiveReason.LIMIT_REACHED, state.retired().get("ABC001").reason());
    }

    @Test
    void continuesAfterInvalidInputAndRoutesEditOpenAndDeleteCommands() throws IOException {
        FileLinkRepository repository = new FileLinkRepository(directory.resolve("links.tsv"));
        String output = run(repository, """
                shorten ftp://example.com/invalid
                shorten https://example.com/original
                edit ABC001 https://example.com/edited 2
                open ABC001
                delete ABC001
                open ABC001
                exit
                """);

        assertTrue(output.contains("Ошибка: "), output);
        assertTrue(output.contains("Короткая ссылка: " + FIRST_SHORT_URL), output);
        assertEquals(List.of(URI.create("https://example.com/edited")), opened);

        LinkState state = repository.load();
        assertEquals(1, state.owners().size());
        assertTrue(state.active().isEmpty());
        assertEquals(InactiveReason.DELETED, state.retired().get("ABC001").reason());
    }

    private String run(FileLinkRepository repository, String commands) throws IOException {
        Settings settings = new Settings(URI.create("https://s.example"), Duration.ofMinutes(10), 3, 10, 6);
        Clock clock = Clock.fixed(Instant.parse("2026-11-09T10:00:00Z"), ZoneOffset.UTC);
        ArrayDeque<String> codes = new ArrayDeque<>(List.of("ABC001", "ABC002"));
        ArrayDeque<UUID> owners = new ArrayDeque<>(List.of(FIRST_OWNER, SECOND_OWNER));
        ShortenerService service = new ShortenerService(settings, repository, opened::add,
                clock, codes::remove, owners::remove);
        StringWriter output = new StringWriter();

        try (BufferedReader input = new BufferedReader(new StringReader(commands));
             PrintWriter writer = new PrintWriter(output)) {
            new ShortenerCli(service, input, writer).run();
        }
        return output.toString();
    }
}
