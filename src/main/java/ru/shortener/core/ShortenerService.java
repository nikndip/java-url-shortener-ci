package ru.shortener.core;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

public final class ShortenerService {
    private static final int GENERATION_ATTEMPTS = 100;
    private static final String INVALID_TARGET = "Укажите абсолютный URL HTTP или HTTPS.";

    private final Settings settings;
    private final String shortUrlPrefix;
    private final LinkRepository repository;
    private final Browser browser;
    private final Clock clock;
    private final Supplier<String> codeGenerator;
    private final Supplier<UUID> ownerIdGenerator;
    private LinkState state;

    public ShortenerService(Settings settings, LinkRepository repo, Browser browser, Clock clock,
                            Supplier<String> codeGenerator, Supplier<UUID> ownerIdGenerator) throws IOException {
        this.settings = Objects.requireNonNull(settings);
        this.repository = Objects.requireNonNull(repo);
        this.browser = Objects.requireNonNull(browser);
        this.clock = Objects.requireNonNull(clock);
        this.codeGenerator = Objects.requireNonNull(codeGenerator);
        this.ownerIdGenerator = Objects.requireNonNull(ownerIdGenerator);
        String baseUrl = settings.baseUrl().toString();
        shortUrlPrefix = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        state = Objects.requireNonNull(repository.load());
    }

    public synchronized Link shorten(UUID ownerOrNull, String target, Integer limitOrNull) throws IOException {
        URI url = parseTarget(target);
        int limit = limitOrNull == null ? settings.defaultLimit() : checkedLimit(limitOrNull);
        Instant now = clock.instant();
        Instant expiresAt = expirationTime(now);
        cleanupExpired(now);

        if (ownerOrNull != null) {
            requireOwner(ownerOrNull);
        }
        String code = nextCode();
        Set<UUID> owners = state.owners();
        UUID owner = ownerOrNull;
        if (owner == null) {
            owner = nextOwnerId();
            owners = new HashSet<>(owners);
            owners.add(owner);
        }

        Link link = new Link(code, owner, url, limit, 0, expiresAt);
        saveWithActiveLink(link, owners);
        return link;
    }

    public URI shortUrl(String code) {
        if (!LinkFormat.isCode(code)) {
            throw new IllegalArgumentException("Некорректный код короткой ссылки.");
        }
        return URI.create(shortUrlPrefix + code);
    }

    public synchronized Link open(String reference) throws IOException {
        Instant now = clock.instant();
        cleanupExpired(now);
        LinkState previous = state;
        Link opened = recordVisit(reference, now);

        try {
            browser.open(opened.target());
        } catch (IOException browserFailure) {
            try {
                save(previous);
            } catch (IOException rollbackFailure) {
                if (browserFailure != rollbackFailure) {
                    browserFailure.addSuppressed(rollbackFailure);
                }
            }
            throw browserFailure;
        }
        return opened;
    }

    public synchronized Link resolve(String reference) throws IOException {
        Instant now = clock.instant();
        cleanupExpired(now);
        return recordVisit(reference, now);
    }

    public synchronized Link update(UUID owner, String reference, String targetOrNull, Integer limitOrNull)
            throws IOException {
        requireOwner(owner);
        cleanupExpired(clock.instant());
        Link current = ownedLink(owner, reference);
        if (targetOrNull == null && limitOrNull == null) {
            throw new IllegalArgumentException("Укажите новый URL или лимит переходов.");
        }
        URI target = targetOrNull == null ? current.target() : parseTarget(targetOrNull);
        int limit = limitOrNull == null ? current.limit() : checkedLimit(limitOrNull);
        if (limit <= current.visits()) {
            throw new IllegalArgumentException("Лимит должен быть больше числа уже выполненных переходов: "
                    + current.visits() + ".");
        }

        Link updated = new Link(current.code(), owner, target, limit, current.visits(), current.expiresAt());
        saveWithActiveLink(updated, state.owners());
        return updated;
    }

    public synchronized void delete(UUID owner, String reference) throws IOException {
        requireOwner(owner);
        Instant now = clock.instant();
        cleanupExpired(now);
        retireLink(ownedLink(owner, reference), InactiveReason.DELETED, now);
    }

    public synchronized List<Link> links(UUID owner) throws IOException {
        requireOwner(owner);
        cleanupExpired(clock.instant());
        return state.active().values().stream()
                .filter(link -> owner.equals(link.owner()))
                .sorted(Comparator.comparing(Link::code))
                .toList();
    }

    public synchronized boolean hasOwner(UUID owner) {
        return owner != null && state.owners().contains(owner);
    }

    public synchronized List<RetiredLink> notifications(UUID owner) throws IOException {
        requireOwner(owner);
        cleanupExpired(clock.instant());
        return state.retired().values().stream()
                .filter(link -> owner.equals(link.owner()) && link.reason() != InactiveReason.DELETED)
                .sorted(Comparator.comparing(RetiredLink::at).thenComparing(RetiredLink::code))
                .toList();
    }

    public synchronized int cleanupExpired() throws IOException {
        return cleanupExpired(clock.instant());
    }

    private Link recordVisit(String reference, Instant now) throws IOException {
        Link current = activeLink(reference);
        Link visited = new Link(current.code(), current.owner(), current.target(), current.limit(),
                current.visits() + 1, current.expiresAt());
        if (visited.remaining() == 0) {
            retireLink(visited, InactiveReason.LIMIT_REACHED, now);
        } else {
            saveWithActiveLink(visited, state.owners());
        }
        return visited;
    }

    private int cleanupExpired(Instant now) throws IOException {
        List<Link> expired = state.active().values().stream()
                .filter(link -> !now.isBefore(link.expiresAt()))
                .toList();
        if (expired.isEmpty()) {
            return 0;
        }

        Map<String, Link> active = new HashMap<>(state.active());
        Map<String, RetiredLink> retired = new HashMap<>(state.retired());
        for (Link link : expired) {
            active.remove(link.code());
            retired.put(link.code(), new RetiredLink(link.code(), link.owner(), InactiveReason.EXPIRED, link.expiresAt()));
        }
        save(new LinkState(state.owners(), active, retired));
        return expired.size();
    }

    private void saveWithActiveLink(Link link, Set<UUID> owners) throws IOException {
        Map<String, Link> active = new HashMap<>(state.active());
        active.put(link.code(), link);
        save(new LinkState(owners, active, state.retired()));
    }

    private void retireLink(Link link, InactiveReason reason, Instant at) throws IOException {
        Map<String, Link> active = new HashMap<>(state.active());
        Map<String, RetiredLink> retired = new HashMap<>(state.retired());
        active.remove(link.code());
        retired.put(link.code(), new RetiredLink(link.code(), link.owner(), reason, at));
        save(new LinkState(state.owners(), active, retired));
    }

    private void save(LinkState next) throws IOException {
        repository.save(next);
        state = next;
    }

    private Link activeLink(String reference) {
        String code = reference;
        if (reference != null && reference.startsWith(shortUrlPrefix)) {
            code = reference.substring(shortUrlPrefix.length());
        }
        if (!LinkFormat.isCode(code)) {
            throw new IllegalArgumentException("Укажите короткий URL сервиса или код ссылки.");
        }

        Link link = state.active().get(code);
        if (link != null) {
            return link;
        }
        RetiredLink retired = state.retired().get(code);
        if (retired == null) {
            throw new LinkUnavailableException("Короткая ссылка не найдена.", null);
        }
        String reason = switch (retired.reason()) {
            case LIMIT_REACHED -> "Лимит переходов по ссылке исчерпан.";
            case EXPIRED -> "Срок действия ссылки истёк.";
            case DELETED -> "Короткая ссылка удалена.";
        };
        throw new LinkUnavailableException(reason + " Создайте новую короткую ссылку.", retired.reason());
    }

    private Link ownedLink(UUID owner, String reference) {
        Link link = activeLink(reference);
        if (!owner.equals(link.owner())) {
            throw new IllegalArgumentException("Эта ссылка принадлежит другому пользователю.");
        }
        return link;
    }

    private void requireOwner(UUID owner) {
        if (!hasOwner(owner)) {
            throw new IllegalArgumentException("Неизвестный UUID пользователя.");
        }
    }

    private String nextCode() {
        for (int attempt = 0; attempt < GENERATION_ATTEMPTS; attempt++) {
            String code = codeGenerator.get();
            if (!LinkFormat.isCode(code) || code.length() != settings.codeLength()) {
                throw new IllegalArgumentException("Генератор выдал код неверного формата или длины.");
            }
            if (!state.active().containsKey(code) && !state.retired().containsKey(code)) {
                return code;
            }
        }
        throw new IllegalArgumentException("Не удалось создать уникальный код. Попробуйте снова.");
    }

    private UUID nextOwnerId() {
        for (int attempt = 0; attempt < GENERATION_ATTEMPTS; attempt++) {
            UUID owner = ownerIdGenerator.get();
            if (owner == null) {
                throw new IllegalArgumentException("Генератор не вернул UUID пользователя.");
            }
            if (!state.owners().contains(owner)) {
                return owner;
            }
        }
        throw new IllegalArgumentException("Не удалось создать UUID пользователя. Попробуйте снова.");
    }

    private int checkedLimit(int limit) {
        if (limit < 1 || limit > settings.maxLimit()) {
            throw new IllegalArgumentException("Лимит переходов должен быть от 1 до " + settings.maxLimit() + ".");
        }
        return limit;
    }

    private Instant expirationTime(Instant now) {
        try {
            return now.plus(settings.ttl());
        } catch (DateTimeException | ArithmeticException exception) {
            throw new IllegalArgumentException("Срок жизни ссылки слишком велик.", exception);
        }
    }

    private static URI parseTarget(String target) {
        if (target == null) {
            throw new IllegalArgumentException(INVALID_TARGET);
        }
        try {
            return LinkFormat.requireHttpUrl(new URI(target), INVALID_TARGET);
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException(INVALID_TARGET, exception);
        }
    }
}
