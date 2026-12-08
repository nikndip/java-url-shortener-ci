package ru.shortener.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.shortener.core.Link;
import ru.shortener.core.LinkUnavailableException;
import ru.shortener.core.ShortenerService;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ShortenerHttpServer implements AutoCloseable {
    private static final int MAX_BODY_BYTES = 8192;
    private static final Set<String> FORM_FIELDS = Set.of("url", "limit", "owner");

    private final ShortenerService service;
    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ShortenerHttpServer(ShortenerService service, InetSocketAddress address) throws IOException {
        this.service = service;
        server = HttpServer.create(address, 64);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            server.stop(0);
            executor.shutdownNow();
            executor.close();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            try {
                dispatch(exchange);
            } catch (HttpFailure failure) {
                error(exchange, failure.status, failure.getMessage());
            } catch (LinkUnavailableException failure) {
                error(exchange, failure.reason() == null ? 404 : 410, failure.getMessage());
            } catch (IllegalArgumentException failure) {
                error(exchange, 400, failure.getMessage());
            } catch (IOException failure) {
                System.err.println("HTTP: ошибка чтения запроса, записи ответа или хранилища.");
                if (exchange.getResponseCode() == -1) {
                    error(exchange, 503, "Операция временно недоступна.");
                }
            } catch (RuntimeException failure) {
                System.err.println("HTTP: внутренняя ошибка обработки запроса.");
                if (exchange.getResponseCode() == -1) {
                    error(exchange, 500, "Внутренняя ошибка сервера.");
                }
            }
        }
    }

    private void dispatch(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        if ("/health".equals(path)) {
            if (method(exchange, "GET")) {
                json(exchange, 200, "{\"status\":\"ok\"}");
            }
        } else if ("/api/links".equals(path)) {
            if (method(exchange, "POST")) {
                createLink(exchange);
            }
        } else if (path.matches("/[A-Za-z0-9]{4,32}")) {
            if (method(exchange, "GET")) {
                Link opened = service.resolve(path.substring(1));
                exchange.getResponseHeaders().set("Location", opened.target().toASCIIString());
                exchange.sendResponseHeaders(302, -1);
            }
        } else {
            error(exchange, 404, "Маршрут не найден.");
        }
    }

    private void createLink(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT)
                .equals("application/x-www-form-urlencoded")) {
            throw new HttpFailure(415, "Используйте application/x-www-form-urlencoded в кодировке UTF-8.");
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new HttpFailure(413, "Размер запроса не должен превышать 8192 байта.");
        }
        Map<String, String> fields = form(new String(body, StandardCharsets.UTF_8));
        String target = fields.get("url");
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("Укажите поле url с абсолютным URL HTTP или HTTPS.");
        }
        Link link = service.shorten(owner(fields.get("owner")), target, limit(fields.get("limit")));
        String shortUrl = service.shortUrl(link.code()).toASCIIString();
        exchange.getResponseHeaders().set("Location", shortUrl);
        json(exchange, 201, "{\"code\":" + quote(link.code())
                + ",\"shortUrl\":" + quote(shortUrl)
                + ",\"ownerId\":" + quote(link.owner().toString())
                + ",\"target\":" + quote(link.target().toASCIIString())
                + ",\"limit\":" + link.limit()
                + ",\"visits\":" + link.visits()
                + ",\"expiresAt\":" + quote(link.expiresAt().toString()) + "}");
    }

    private static Map<String, String> form(String body) {
        Map<String, String> fields = new HashMap<>();
        if (body.isEmpty()) {
            return fields;
        }
        for (String field : body.split("&", -1)) {
            String[] pair = field.split("=", 2);
            if (pair.length != 2) {
                throw new IllegalArgumentException("Некорректное поле формы.");
            }
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            if (!FORM_FIELDS.contains(name) || fields.putIfAbsent(name, value) != null) {
                throw new IllegalArgumentException("Неизвестное или повторяющееся поле формы.");
            }
        }
        return fields;
    }

    private static Integer limit(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Поле limit должно быть целым числом.", failure);
        }
    }

    private static UUID owner(String value) {
        if (value == null) {
            return null;
        }
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) {
                throw new IllegalArgumentException("Некорректный UUID.");
            }
            return id;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Поле owner должно содержать UUID владельца.", failure);
        }
    }

    private static boolean method(HttpExchange exchange, String allowed) throws IOException {
        if (allowed.equals(exchange.getRequestMethod())) {
            return true;
        }
        exchange.getResponseHeaders().set("Allow", allowed);
        error(exchange, 405, "Метод не поддерживается.");
        return false;
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        json(exchange, status, "{\"error\":" + quote(message) + "}");
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String quote(String text) {
        StringBuilder escaped = new StringBuilder("\"");
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (character == '"' || character == '\\') {
                escaped.append('\\').append(character);
            } else if (character < 0x20) {
                escaped.append(String.format("\\u%04x", (int) character));
            } else {
                escaped.append(character);
            }
        }
        return escaped.append('"').toString();
    }

    private static final class HttpFailure extends RuntimeException {
        private final int status;

        private HttpFailure(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
