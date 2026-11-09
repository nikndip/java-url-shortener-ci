package ru.shortener.core;

import java.net.URI;
import java.util.regex.Pattern;

final class LinkFormat {
    static final int MIN_CODE_LENGTH = 4;
    static final int MAX_CODE_LENGTH = 32;
    private static final Pattern CODE = Pattern.compile("[a-zA-Z0-9]{" + MIN_CODE_LENGTH + "," + MAX_CODE_LENGTH + "}");

    private LinkFormat() {
    }

    static boolean isCode(String code) {
        return code != null && CODE.matcher(code).matches();
    }

    static URI requireHttpUrl(URI url, String errorMessage) {
        if (url == null || url.getHost() == null
                || !("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                || url.getPort() == 0 || url.getPort() > 65_535 || url.getRawAuthority().endsWith(":")) {
            throw new IllegalArgumentException(errorMessage);
        }
        return url;
    }
}
