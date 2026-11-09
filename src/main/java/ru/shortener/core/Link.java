package ru.shortener.core;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

public record Link(String code, UUID owner, URI target, int limit, int visits, Instant expiresAt) {
    public Link {
        if (!LinkFormat.isCode(code) || owner == null || expiresAt == null || limit < 1 || visits < 0 || visits > limit) {
            throw new IllegalArgumentException("Некорректные данные ссылки.");
        }
        LinkFormat.requireHttpUrl(target, "Укажите абсолютный URL HTTP или HTTPS.");
    }

    public int remaining() {
        return limit - visits;
    }
}
