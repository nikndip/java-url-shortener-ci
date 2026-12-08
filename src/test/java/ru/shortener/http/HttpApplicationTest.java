package ru.shortener.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HttpApplicationTest {
    @Test
    void skipsCodeThatWouldShadowHealthRoute() {
        var codes = new ArrayDeque<>(List.of("health", "Abcd01"));

        assertEquals("Abcd01", HttpApplication.nextHttpCode(codes::removeFirst));
    }

    @Test
    void defaultsToLoopbackAndBuildsPublicUrlFromPort() {
        HttpApplication.Options options = HttpApplication.Options.parse(new String[]{"--port", "18080"});

        assertEquals("127.0.0.1", options.bind());
        assertEquals(18080, options.port());
        assertEquals(URI.create("http://localhost:18080/"), options.baseUrl());
        assertEquals(Path.of("shortener.properties"), options.config());
    }

    @Test
    void acceptsExplicitServerConfiguration() {
        HttpApplication.Options options = HttpApplication.Options.parse(new String[]{
                "--config", "config/server.properties", "--bind", "0.0.0.0", "--port", "8081",
                "--base-url", "https://short.example/"});

        assertEquals(Path.of("config/server.properties"), options.config());
        assertEquals("0.0.0.0", options.bind());
        assertEquals(8081, options.port());
        assertEquals(URI.create("https://short.example/"), options.baseUrl());
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidServerOptions(String[] args) {
        assertThrows(IllegalArgumentException.class, () -> HttpApplication.Options.parse(args));
    }

    private static Stream<Arguments> invalidOptions() {
        return Stream.of(new String[]{"--port"}, new String[]{"--port", "0"}, new String[]{"--port", "65536"},
                new String[]{"--port", "invalid"}, new String[]{"--port", "8080", "--port", "8081"},
                new String[]{"--unknown", "value"}, new String[]{"--bind", " "},
                new String[]{"--base-url", "mailto:test@example.com"},
                new String[]{"--base-url", "https://short.example/prefix"})
                .map(options -> Arguments.of((Object) options));
    }
}
