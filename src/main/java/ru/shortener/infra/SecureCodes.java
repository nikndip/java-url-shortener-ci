package ru.shortener.infra;

import java.security.SecureRandom;
import java.util.function.Supplier;

public final class SecureCodes implements Supplier<String> {
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private final int length;
    private final SecureRandom random = new SecureRandom();

    public SecureCodes(int length) {
        if (length < 1) {
            throw new IllegalArgumentException("Длина кода должна быть положительной");
        }
        this.length = length;
    }

    @Override
    public String get() {
        char[] code = new char[length];
        for (int index = 0; index < length; index++) {
            code[index] = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
        }
        return new String(code);
    }
}
