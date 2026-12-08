package ru.shortener.http;

import ru.shortener.core.Settings;
import ru.shortener.core.ShortenerService;
import ru.shortener.infra.AppConfig;
import ru.shortener.infra.AppLock;
import ru.shortener.infra.FileLinkRepository;
import ru.shortener.infra.SecureCodes;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class HttpApplication {
    private HttpApplication() {
    }

    public static void run(String[] args, PrintWriter output, PrintWriter errors) throws IOException {
        Options options = Options.parse(args);
        AppConfig config = AppConfig.load(options.config());
        Settings original = config.settings();
        Settings settings = new Settings(options.baseUrl(), original.ttl(), original.defaultLimit(),
                original.maxLimit(), original.codeLength());

        try (AppLock lock = AppLock.acquire(config.dataFile());
             var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var codes = new SecureCodes(settings.codeLength());
            var service = new ShortenerService(settings, new FileLinkRepository(config.dataFile()),
                    target -> {
                        throw new IOException("HTTP-режим не запускает системный браузер.");
                    }, Clock.systemUTC(), () -> nextHttpCode(codes), UUID::randomUUID);
            service.cleanupExpired();
            try (var server = new ShortenerHttpServer(service, new InetSocketAddress(options.bind(), options.port()))) {
                long interval = config.cleanupInterval().toNanos();
                scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        service.cleanupExpired();
                    } catch (IOException failure) {
                        errors.println("Ошибка фоновой очистки хранилища.");
                    }
                }, interval, interval, TimeUnit.NANOSECONDS);

                CountDownLatch stopped = new CountDownLatch(1);
                Thread shutdown = new Thread(() -> {
                    server.close();
                    scheduler.shutdownNow();
                    stopped.countDown();
                }, "shortener-shutdown");
                Runtime.getRuntime().addShutdownHook(shutdown);
                try {
                    server.start();
                    output.println("HTTP-сервер запущен: " + options.bind() + ":" + server.port());
                    output.println("Базовый URL: " + options.baseUrl());
                    stopped.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    try {
                        Runtime.getRuntime().removeShutdownHook(shutdown);
                    } catch (IllegalStateException shuttingDown) {
                        // The JVM shutdown hook is already closing the HTTP server.
                    }
                }
            }
        }
    }

    static String nextHttpCode(Supplier<String> source) {
        for (int attempt = 0; attempt < 100; attempt++) {
            String code = source.get();
            if (!"health".equals(code)) {
                return code;
            }
        }
        throw new IllegalArgumentException("Не удалось создать код вне служебных маршрутов.");
    }

    record Options(Path config, String bind, int port, URI baseUrl) {
        private static final Set<String> FLAGS = Set.of("--config", "--bind", "--port", "--base-url");

        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>();
            for (int index = 0; index < args.length; index += 2) {
                String flag = args[index];
                if (!FLAGS.contains(flag) || index + 1 == args.length || args[index + 1].isBlank()
                        || values.putIfAbsent(flag, args[index + 1]) != null) {
                    throw new IllegalArgumentException("Запуск HTTP: --http [--config <путь>] [--bind <адрес>] "
                            + "[--port <порт>] [--base-url <URL>]");
                }
            }
            int port;
            try {
                port = Integer.parseInt(values.getOrDefault("--port", "8080"));
            } catch (NumberFormatException failure) {
                throw new IllegalArgumentException("Порт должен быть целым числом от 1 до 65535.", failure);
            }
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException("Порт должен быть целым числом от 1 до 65535.");
            }
            URI base = URI.create(values.getOrDefault("--base-url", "http://localhost:" + port + "/"));
            if (base.getRawPath() == null || (!base.getRawPath().isEmpty() && !base.getRawPath().equals("/"))) {
                throw new IllegalArgumentException("Базовый URL HTTP-сервера должен указывать на корень сайта.");
            }
            return new Options(Path.of(values.getOrDefault("--config", "shortener.properties")),
                    values.getOrDefault("--bind", "127.0.0.1"), port, base);
        }
    }
}
