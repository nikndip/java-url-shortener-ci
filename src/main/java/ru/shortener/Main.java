package ru.shortener;

import ru.shortener.cli.ShortenerCli;
import ru.shortener.core.ShortenerService;
import ru.shortener.http.HttpApplication;
import ru.shortener.infra.AppConfig;
import ru.shortener.infra.AppLock;
import ru.shortener.infra.DesktopBrowser;
import ru.shortener.infra.FileLinkRepository;
import ru.shortener.infra.SecureCodes;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        Console console = System.console();
        var encoding = console == null ? StandardCharsets.UTF_8 : console.charset();
        var errors = new PrintWriter(System.err, true, encoding);
        try {
            if (args.length > 0 && args[0].equals("--http")) {
                HttpApplication.run(Arrays.copyOfRange(args, 1, args.length),
                        new PrintWriter(System.out, true, StandardCharsets.UTF_8), errors);
                return;
            }
            if (args.length > 0 && args[0].equals("--cli")) {
                args = Arrays.copyOfRange(args, 1, args.length);
            }
            AppConfig config = AppConfig.load(configPath(args));
            BufferedReader input = console == null
                    ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
                    : new BufferedReader(console.reader());
            PrintWriter output = console == null
                    ? new PrintWriter(System.out, true, StandardCharsets.UTF_8)
                    : console.writer();
            run(config, input, output);
        } catch (IOException | IllegalArgumentException failure) {
            errors.println("Ошибка: " + failure.getMessage());
            System.exit(1);
        }
    }

    private static void run(AppConfig config, BufferedReader input, PrintWriter output) throws IOException {
        try (AppLock lock = AppLock.acquire(config.dataFile());
             var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var settings = config.settings();
            var service = new ShortenerService(settings, new FileLinkRepository(config.dataFile()),
                    new DesktopBrowser(), Clock.systemUTC(), new SecureCodes(settings.codeLength()), UUID::randomUUID);
            service.cleanupExpired();

            var cli = new ShortenerCli(service, input, output);
            long interval = config.cleanupInterval().toNanos();
            scheduler.scheduleWithFixedDelay(cli::expireLinks, interval, interval, TimeUnit.NANOSECONDS);
            cli.run();
        }
    }

    private static Path configPath(String[] args) {
        if (args.length == 0) {
            return Path.of("shortener.properties");
        }
        if (args.length == 2 && args[0].equals("--config") && !args[1].isBlank()) {
            return Path.of(args[1]);
        }
        throw new IllegalArgumentException("Запуск: java -jar target/java-url-shortener.jar [--config <путь>]");
    }
}
