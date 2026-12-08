package ru.shortener.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShortenerServiceTest {
    private static final URI BASE_URL = URI.create("https://short.example");
    private static final String FIRST_TARGET = "https://example.com/first";
    private static final String SECOND_TARGET = "https://example.com/second";
    private static final Instant START = Instant.parse("2026-11-09T10:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final UUID FIRST_OWNER = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID SECOND_OWNER = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");

    private final MemoryRepository repository = new MemoryRepository();
    private final RecordingBrowser browser = new RecordingBrowser();
    private final MutableClock clock = new MutableClock(START);
    private final AtomicInteger generatedOwners = new AtomicInteger();
    private final ArrayDeque<UUID> owners = new ArrayDeque<>(List.of(FIRST_OWNER, SECOND_OWNER));

    @Test
    void shortensWithConfiguredDefaultsAndCreatesOwner() throws IOException {
        ShortenerService service = service("Abcd01");

        Link link = service.shorten(null, FIRST_TARGET, null);

        assertEquals(FIRST_OWNER, link.owner());
        assertEquals(URI.create(FIRST_TARGET), link.target());
        assertEquals(3, link.limit());
        assertEquals(0, link.visits());
        assertEquals(3, link.remaining());
        assertEquals(START.plus(TTL), link.expiresAt());
        assertEquals(URI.create("https://short.example/Abcd01"), service.shortUrl(link.code()));
        assertEquals(List.of(link), service.links(FIRST_OWNER));
        assertTrue(service.hasOwner(FIRST_OWNER));
        assertEquals(1, generatedOwners.get());
    }

    @Test
    void sameTargetGetsUniqueCodesForEachShortening() throws IOException {
        ShortenerService service = service("Abcd01", "Abcd01", "Abcd02", "Abcd03");

        Link first = service.shorten(null, FIRST_TARGET, null);
        Link second = service.shorten(null, FIRST_TARGET, null);
        Link third = service.shorten(FIRST_OWNER, FIRST_TARGET, null);

        assertEquals("Abcd01", first.code());
        assertEquals("Abcd02", second.code());
        assertEquals("Abcd03", third.code());
        assertEquals(SECOND_OWNER, second.owner());
        assertEquals(2, service.links(FIRST_OWNER).size());
        assertEquals(List.of(second), service.links(SECOND_OWNER));
        assertEquals(2, generatedOwners.get());
    }

    @Test
    void rejectsInvalidTargetsAndLimitsBeforeGeneratingOwner() throws IOException {
        ShortenerService service = service("Abcd01");

        for (String invalidTarget : List.of("ftp://example.com/path", "/relative", "https://", "https://bad host")) {
            assertThrows(IllegalArgumentException.class, () -> service.shorten(null, invalidTarget, null));
        }
        for (int invalidLimit : List.of(-1, 0, 11)) {
            assertThrows(IllegalArgumentException.class, () -> service.shorten(null, FIRST_TARGET, invalidLimit));
        }

        assertEquals(0, generatedOwners.get());
        assertEquals(LinkState.empty(), repository.load());
        Link valid = service.shorten(null, "http://example.com/path?q=1#fragment", 10);
        assertEquals(10, valid.remaining());
    }

    @Test
    void unknownOwnerCannotCreateLinksUnderThatIdentity() throws IOException {
        ShortenerService service = service("Abcd01");

        assertThrows(IllegalArgumentException.class, () -> service.shorten(FIRST_OWNER, FIRST_TARGET, null));

        assertEquals(0, generatedOwners.get());
        assertFalse(service.hasOwner(FIRST_OWNER));
        assertEquals(LinkState.empty(), repository.load());
    }

    @Test
    void opensFinalVisitThenRetiresLinkAndRejectsFurtherVisits() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 2);

        service.open(service.shortUrl(link.code()).toString());
        Link afterFirstOpen = service.links(FIRST_OWNER).getFirst();
        assertEquals(1, afterFirstOpen.visits());
        assertEquals(1, afterFirstOpen.remaining());

        Link finalVisit = service.open(link.code());

        assertEquals(2, finalVisit.visits());
        assertEquals(0, finalVisit.remaining());
        assertEquals(List.of(URI.create(FIRST_TARGET), URI.create(FIRST_TARGET)), browser.opened);
        assertTrue(service.links(FIRST_OWNER).isEmpty());
        assertEquals(List.of(new RetiredLink(link.code(), FIRST_OWNER, InactiveReason.LIMIT_REACHED, START)),
                service.notifications(FIRST_OWNER));
        assertThrows(IllegalArgumentException.class, () -> service.open(link.code()));
        assertEquals(2, browser.opened.size());
    }

    @Test
    void resolvesExactQuotaWithoutOpeningBrowser() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 2);

        Link firstVisit = service.resolve(service.shortUrl(link.code()).toString());
        assertEquals(URI.create(FIRST_TARGET), firstVisit.target());
        assertEquals(1, firstVisit.visits());
        assertEquals(1, firstVisit.remaining());
        assertEquals(List.of(firstVisit), service.links(FIRST_OWNER));

        Link finalVisit = service.resolve(link.code());
        assertEquals(2, finalVisit.visits());
        assertEquals(0, finalVisit.remaining());
        assertTrue(service.links(FIRST_OWNER).isEmpty());
        assertEquals(InactiveReason.LIMIT_REACHED, service.notifications(FIRST_OWNER).getFirst().reason());

        LinkUnavailableException failure = assertThrows(LinkUnavailableException.class,
                () -> service.resolve(link.code()));
        assertEquals(InactiveReason.LIMIT_REACHED, failure.reason());
        assertEquals("Лимит переходов по ссылке исчерпан. Создайте новую короткую ссылку.", failure.getMessage());
        assertTrue(browser.opened.isEmpty());
    }

    @Test
    void resolvingUnknownCodeReportsUnavailableWithoutReason() throws IOException {
        ShortenerService service = service("Abcd01");

        LinkUnavailableException failure = assertThrows(LinkUnavailableException.class,
                () -> service.resolve("Missing1"));

        assertNull(failure.reason());
        assertEquals("Короткая ссылка не найдена.", failure.getMessage());
        assertTrue(browser.opened.isEmpty());
    }

    @Test
    void resolvingInvalidReferenceKeepsValidationError() throws IOException {
        ShortenerService service = service("Abcd01");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.resolve("https://other.example/Abcd01"));

        assertEquals(IllegalArgumentException.class, failure.getClass());
        assertEquals("Укажите короткий URL сервиса или код ссылки.", failure.getMessage());
        assertTrue(browser.opened.isEmpty());
    }

    @Test
    void failedResolveSavePreservesFinalVisitForRetry() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 1);
        LinkState before = repository.load();
        repository.failNextSave = true;

        assertThrows(IOException.class, () -> service.resolve(link.code()));

        assertEquals(before, repository.load());
        assertEquals(List.of(link), service.links(FIRST_OWNER));
        assertTrue(service.notifications(FIRST_OWNER).isEmpty());
        assertEquals(1, service.resolve(link.code()).visits());
        assertEquals(InactiveReason.LIMIT_REACHED, service.notifications(FIRST_OWNER).getFirst().reason());
        assertTrue(browser.opened.isEmpty());
    }

    @Test
    void refusesToOpenExactlyAtExpirationAndRecordsReason() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, null);

        clock.advance(TTL.minusNanos(1));
        service.open(link.code());
        clock.advance(Duration.ofNanos(1));

        assertThrows(IllegalArgumentException.class, () -> service.open(link.code()));
        assertEquals(List.of(URI.create(FIRST_TARGET)), browser.opened);
        assertTrue(repository.load().active().isEmpty());
        assertEquals(List.of(new RetiredLink(link.code(), FIRST_OWNER, InactiveReason.EXPIRED, START.plus(TTL))),
                service.notifications(FIRST_OWNER));
    }

    @Test
    void cleanupRetiresOnlyExpiredLinksAndIsIdempotent() throws IOException {
        ShortenerService service = service("Abcd01", "Abcd02");
        Link first = service.shorten(null, FIRST_TARGET, null);
        clock.advance(Duration.ofMinutes(1));
        Link second = service.shorten(FIRST_OWNER, SECOND_TARGET, null);
        clock.advance(Duration.ofMinutes(4));

        assertEquals(1, service.cleanupExpired());
        assertEquals(0, service.cleanupExpired());

        assertEquals(List.of(second), service.links(FIRST_OWNER));
        assertEquals(InactiveReason.EXPIRED, repository.load().retired().get(first.code()).reason());
        assertTrue(browser.opened.isEmpty());
    }

    @Test
    void onlyOwnerCanEditDeleteOrSeeAnotherOwnersNotifications() throws IOException {
        ShortenerService service = service("Abcd01", "Abcd02");
        Link first = service.shorten(null, FIRST_TARGET, null);
        Link second = service.shorten(null, SECOND_TARGET, 1);

        assertEquals(List.of(second), service.links(SECOND_OWNER));
        assertThrows(IllegalArgumentException.class, () -> service.update(SECOND_OWNER, first.code(), SECOND_TARGET, 5));
        assertThrows(IllegalArgumentException.class, () -> service.delete(SECOND_OWNER, first.code()));
        assertEquals(List.of(first), service.links(FIRST_OWNER));

        service.delete(FIRST_OWNER, first.code());
        assertTrue(service.links(FIRST_OWNER).isEmpty());
        assertEquals(InactiveReason.DELETED, repository.load().retired().get(first.code()).reason());
        assertThrows(IllegalArgumentException.class, () -> service.open(first.code()));

        service.open(second.code());
        assertEquals(InactiveReason.LIMIT_REACHED, service.notifications(SECOND_OWNER).getFirst().reason());
        assertTrue(service.notifications(FIRST_OWNER).isEmpty());
    }

    @Test
    void updatesTargetAndLimitWithoutResettingVisitsOrExpiration() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 4);
        service.open(link.code());
        clock.advance(Duration.ofMinutes(1));

        Link changed = service.update(FIRST_OWNER, service.shortUrl(link.code()).toString(), SECOND_TARGET, 2);

        assertEquals(link.code(), changed.code());
        assertEquals(link.owner(), changed.owner());
        assertEquals(link.expiresAt(), changed.expiresAt());
        assertEquals(1, changed.visits());
        assertEquals(1, changed.remaining());
        assertEquals(URI.create(SECOND_TARGET), changed.target());
        service.open(changed.code());
        assertEquals(List.of(URI.create(FIRST_TARGET), URI.create(SECOND_TARGET)), browser.opened);
        assertEquals(InactiveReason.LIMIT_REACHED, service.notifications(FIRST_OWNER).getFirst().reason());
    }

    @Test
    void neverReissuesRetiredCodes() throws IOException {
        ShortenerService service = service("Abcd01", "Abcd01", "Abcd02");
        Link first = service.shorten(null, FIRST_TARGET, 1);
        service.open(first.code());

        Link second = service.shorten(FIRST_OWNER, SECOND_TARGET, null);

        assertEquals("Abcd02", second.code());
        assertTrue(repository.load().retired().containsKey(first.code()));
        assertThrows(IllegalArgumentException.class, () -> service.open(first.code()));
    }

    @Test
    void failedSaveLeavesPreviouslyPublishedStateIntact() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, null);
        LinkState before = repository.load();
        repository.failNextSave = true;

        assertThrows(IOException.class, () -> service.update(FIRST_OWNER, link.code(), SECOND_TARGET, 4));

        assertEquals(before, repository.load());
        assertEquals(List.of(link), service.links(FIRST_OWNER));
    }

    @Test
    void failedSavePreventsBrowserLaunchAndPreservesFinalVisit() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 1);
        repository.failNextSave = true;

        assertThrows(IOException.class, () -> service.open(link.code()));

        assertTrue(browser.opened.isEmpty());
        assertEquals(List.of(link), service.links(FIRST_OWNER));
        assertTrue(service.notifications(FIRST_OWNER).isEmpty());
        service.open(link.code());
        assertEquals(List.of(URI.create(FIRST_TARGET)), browser.opened);
    }

    @Test
    void failedBrowserLaunchRestoresQuotaAndRemovesPrematureRetirement() throws IOException {
        ShortenerService service = service("Abcd01");
        Link link = service.shorten(null, FIRST_TARGET, 1);
        LinkState before = repository.load();
        browser.failNextOpen = true;

        assertThrows(IOException.class, () -> service.open(link.code()));

        assertEquals(before, repository.load());
        assertEquals(List.of(link), service.links(FIRST_OWNER));
        assertTrue(service.notifications(FIRST_OWNER).isEmpty());
        service.open(link.code());
        assertEquals(List.of(URI.create(FIRST_TARGET)), browser.opened);
        assertEquals(InactiveReason.LIMIT_REACHED, service.notifications(FIRST_OWNER).getFirst().reason());
    }

    private ShortenerService service(String... codes) throws IOException {
        ArrayDeque<String> candidates = new ArrayDeque<>(List.of(codes));
        Settings settings = new Settings(BASE_URL, TTL, 3, 10, 6);
        return new ShortenerService(settings, repository, browser, clock, candidates::remove, () -> {
            generatedOwners.incrementAndGet();
            return owners.remove();
        });
    }

    private static final class MemoryRepository implements LinkRepository {
        private LinkState state = LinkState.empty();
        private boolean failNextSave;

        @Override
        public LinkState load() {
            return state;
        }

        @Override
        public void save(LinkState state) throws IOException {
            if (failNextSave) {
                failNextSave = false;
                throw new IOException("repository unavailable");
            }
            this.state = state;
        }
    }

    private static final class RecordingBrowser implements Browser {
        private final List<URI> opened = new ArrayList<>();
        private boolean failNextOpen;

        @Override
        public void open(URI target) throws IOException {
            if (failNextOpen) {
                failNextOpen = false;
                throw new IOException("browser unavailable");
            }
            opened.add(target);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        private final ZoneId zone;

        private MutableClock(Instant now) {
            this(now, ZoneOffset.UTC);
        }

        private MutableClock(Instant now, ZoneId zone) {
            this.now = now;
            this.zone = zone;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
