package ru.shortener.infra;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.shortener.core.InactiveReason;
import ru.shortener.core.Link;
import ru.shortener.core.LinkState;
import ru.shortener.core.RetiredLink;
import ru.shortener.core.Settings;
import ru.shortener.core.ShortenerService;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileLinkRepositoryTest {
    private static final UUID OWNER = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final Instant NOW = Instant.parse("2026-11-09T10:00:00Z");

    @TempDir
    Path directory;

    @Test
    void missingFileLoadsAsEmptySnapshot() throws IOException {
        Path file = directory.resolve("data/links.tsv");

        assertEquals(LinkState.empty(), new FileLinkRepository(file).load());
        assertFalse(Files.exists(file));
    }

    @Test
    void savesAndReloadsEveryPartOfSnapshot() throws IOException {
        Path file = directory.resolve("data/links.tsv");
        Link active = new Link("ABC001", OWNER, URI.create("https://example.com/path?q=a%20b#part"), 10, 3,
                NOW.plusSeconds(600));
        RetiredLink retired = new RetiredLink("ABC002", OWNER, InactiveReason.EXPIRED, NOW);
        LinkState state = new LinkState(Set.of(OWNER), Map.of(active.code(), active), Map.of(retired.code(), retired));

        new FileLinkRepository(file).save(state);

        assertEquals(state, new FileLinkRepository(file).load());
    }

    @Test
    void persistsOwnerQuotaAndRetirementAcrossServiceRestarts() throws IOException {
        Path file = directory.resolve("links.tsv");
        URI target = URI.create("https://example.com/persisted?q=1");
        Settings settings = new Settings(URI.create("https://s.example"), Duration.ofMinutes(10), 2, 10, 6);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        List<URI> opened = new ArrayList<>();
        ShortenerService original = new ShortenerService(settings, new FileLinkRepository(file), opened::add,
                clock, () -> "ABC001", () -> OWNER);
        Link link = original.shorten(null, target.toString(), null);
        original.open(link.code());

        ShortenerService restarted = new ShortenerService(settings, new FileLinkRepository(file), opened::add,
                clock, () -> "ABC002", () -> OWNER);

        assertTrue(restarted.hasOwner(OWNER));
        assertEquals(1, restarted.links(OWNER).getFirst().remaining());
        restarted.open(link.code());
        assertEquals(List.of(target, target), opened);
        assertTrue(restarted.links(OWNER).isEmpty());
        assertFalse(Files.readString(file).contains(target.toString()));

        ShortenerService afterRetirement = new ShortenerService(settings, new FileLinkRepository(file), opened::add,
                clock, () -> "ABC003", () -> OWNER);

        assertTrue(afterRetirement.hasOwner(OWNER));
        assertEquals(List.of(new RetiredLink(link.code(), OWNER, InactiveReason.LIMIT_REACHED, NOW)),
                afterRetirement.notifications(OWNER));
        assertThrows(IllegalArgumentException.class, () -> afterRetirement.open(link.code()));
        assertEquals(2, opened.size());
    }

    @Test
    void rejectsTruncatedSnapshot() throws IOException {
        Path file = directory.resolve("links.tsv");
        String truncated = "URL-SHORTENER\t1\nOWNER\t" + OWNER + "\n";
        Files.writeString(file, truncated);

        assertThrows(IOException.class, () -> new FileLinkRepository(file).load());
        assertEquals(truncated, Files.readString(file));
    }
}
