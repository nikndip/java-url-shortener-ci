package ru.shortener.core;

import java.time.Instant;
import java.util.UUID;

public record RetiredLink(String code, UUID owner, InactiveReason reason, Instant at) {
    public RetiredLink {
        if (!LinkFormat.isCode(code) || owner == null || reason == null || at == null) {
            throw new IllegalArgumentException("Некорректные данные неактивной ссылки.");
        }
    }
}
