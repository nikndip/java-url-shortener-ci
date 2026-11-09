package ru.shortener.core;

import java.net.URI;
import java.time.Duration;

public record Settings(URI baseUrl, Duration ttl, int defaultLimit, int maxLimit, int codeLength) {
    public Settings {
        LinkFormat.requireHttpUrl(baseUrl, "Базовый URL должен быть абсолютным адресом HTTP или HTTPS.");
        if (baseUrl.getRawUserInfo() != null || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null) {
            throw new IllegalArgumentException("Базовый URL не должен содержать данные для входа, запрос или фрагмент.");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Срок жизни ссылки должен быть больше нуля.");
        }
        if (maxLimit < 1) {
            throw new IllegalArgumentException("Максимальный лимит переходов должен быть больше нуля.");
        }
        if (defaultLimit < 1 || defaultLimit > maxLimit) {
            throw new IllegalArgumentException("Лимит переходов по умолчанию должен быть от 1 до " + maxLimit + ".");
        }
        if (codeLength < LinkFormat.MIN_CODE_LENGTH || codeLength > LinkFormat.MAX_CODE_LENGTH) {
            throw new IllegalArgumentException("Длина кода должна быть от 4 до 32 символов.");
        }
    }
}
