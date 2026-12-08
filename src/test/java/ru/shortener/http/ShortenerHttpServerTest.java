package ru.shortener.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import ru.shortener.core.Link;
import ru.shortener.core.Settings;
import ru.shortener.core.ShortenerService;
import ru.shortener.infra.FileLinkRepository;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShortenerHttpServerTest {
    private static final Instant NOW = Instant.parse("2026-11-09T10:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final UUID OWNER = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final String TARGET = "https://example.com/path?q=a+b&lang=ru#section";
    private static final String FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=UTF-8";

    @TempDir
    Path directory;

    private HttpClient client;
    private ShortenerHttpServer server;
    private ShortenerService service;

    @BeforeEach
    void startServer() throws IOException {
        client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        restartServer(NOW);
    }

    @AfterEach
    void closeResources() {
        if (server != null) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
    }

    @Test
    void healthReturnsJsonThroughRealHttpConnection() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/health");

        assertEquals(200, response.statusCode());
        assertJson(response);
        assertEquals("ok", stringField(response.body(), "status"));
    }

    @Test
    void createsLinkAndRedirectsExactlyTwiceWithoutLaunchingBrowser() throws IOException, InterruptedException {
        HttpResponse<String> created = create("url=" + encode(TARGET) + "&limit=2");

        assertEquals(201, created.statusCode());
        assertJson(created);
        String code = stringField(created.body(), "code");
        assertTrue(code.matches("[A-Za-z0-9]{8}"));
        assertEquals("http://localhost/" + code, stringField(created.body(), "shortUrl"));
        assertEquals("http://localhost/" + code, created.headers().firstValue("Location").orElseThrow());
        assertEquals(OWNER.toString(), stringField(created.body(), "ownerId"));
        assertEquals(TARGET, stringField(created.body(), "target"));
        assertNumberField(created.body(), "limit", 2);
        assertNumberField(created.body(), "visits", 0);
        assertEquals(NOW.plus(TTL).toString(), stringField(created.body(), "expiresAt"));

        assertRedirect(get("/" + code));
        assertRedirect(get("/" + code));
        assertEquals(410, get("/" + code).statusCode());
        assertEquals(404, get("/Missing1").statusCode());
    }

    @Test
    void persistsVisitsAndExhaustionAcrossServerAndRepositoryRestarts() throws IOException, InterruptedException {
        String code = stringField(create("url=" + encode(TARGET) + "&limit=2").body(), "code");
        assertRedirect(get("/" + code));

        restartServer(NOW);

        Link persisted = service.links(OWNER).getFirst();
        assertEquals(code, persisted.code());
        assertEquals(2, persisted.limit());
        assertEquals(1, persisted.visits());
        assertEquals(1, persisted.remaining());
        assertRedirect(get("/" + code));
        assertEquals(410, get("/" + code).statusCode());

        restartServer(NOW);

        assertEquals(410, get("/" + code).statusCode());
        assertEquals(404, get("/Missing1").statusCode());
    }

    @Test
    void acceptsDefaultLimitAndExistingOwner() throws IOException, InterruptedException {
        HttpResponse<String> first = create("url=" + encode(TARGET));
        assertEquals(201, first.statusCode());
        assertNumberField(first.body(), "limit", 3);

        HttpResponse<String> second = create("url=" + encode(TARGET) + "&owner=" + OWNER);

        assertEquals(201, second.statusCode());
        assertEquals(OWNER.toString(), stringField(second.body(), "ownerId"));
        assertEquals(2, service.links(OWNER).size());
    }

    @Test
    void headDoesNotConsumeVisit() throws IOException, InterruptedException {
        String code = stringField(create("url=" + encode(TARGET) + "&limit=1").body(), "code");

        HttpResponse<String> head = request("HEAD", "/" + code, null, null);

        assertEquals(405, head.statusCode());
        assertEquals("GET", head.headers().firstValue("Allow").orElseThrow());
        assertEquals("", head.body());
        assertEquals(0, service.links(OWNER).getFirst().visits());
        assertRedirect(get("/" + code));
        assertEquals(410, get("/" + code).statusCode());
    }

    @Test
    void expiredAndDeletedLinksReturnGone() throws IOException, InterruptedException {
        String expired = stringField(create("url=" + encode(TARGET)).body(), "code");
        restartServer(NOW.plus(TTL));

        assertEquals(410, get("/" + expired).statusCode());

        String deleted = stringField(create("url=" + encode(TARGET) + "&owner=" + OWNER).body(), "code");
        service.delete(OWNER, deleted);

        assertEquals(410, get("/" + deleted).statusCode());
    }

    @ParameterizedTest
    @MethodSource("unsupportedMethods")
    void rejectsUnsupportedMethodsWithAllow(String method, String path, String allowed)
            throws IOException, InterruptedException {
        HttpResponse<String> response = request(method, path, null, null);

        assertEquals(405, response.statusCode());
        assertEquals(allowed, response.headers().firstValue("Allow").orElseThrow());
    }

    @ParameterizedTest
    @MethodSource("invalidForms")
    void rejectsInvalidFormWithoutCreatingLinks(String form) throws IOException, InterruptedException {
        HttpResponse<String> response = create(form);

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(new FileLinkRepository(directory.resolve("links.tsv")).load().active().isEmpty());
    }

    @Test
    void rejectsUnsupportedContentTypeAndOversizedBody() throws IOException, InterruptedException {
        HttpResponse<String> unsupported = request("POST", "/api/links", "application/json", "{}");
        HttpResponse<String> tooLarge = create("url=" + "a".repeat(8193));

        assertEquals(415, unsupported.statusCode());
        assertEquals(413, tooLarge.statusCode());
        assertTrue(new FileLinkRepository(directory.resolve("links.tsv")).load().active().isEmpty());
    }

    @Test
    void unknownRouteReturnsNotFound() throws IOException, InterruptedException {
        assertEquals(404, get("/unknown/route").statusCode());
    }

    private void restartServer(Instant instant) throws IOException {
        if (server != null) {
            server.close();
        }
        AtomicInteger codes = new AtomicInteger();
        Settings settings = new Settings(URI.create("http://localhost/"), TTL, 3, 10, 8);
        service = new ShortenerService(settings, new FileLinkRepository(directory.resolve("links.tsv")), target -> {
            throw new AssertionError("HTTP redirects must not launch a local browser");
        }, Clock.fixed(instant, ZoneOffset.UTC), () -> "Code" + String.format("%04d", codes.incrementAndGet()),
                () -> OWNER);
        server = new ShortenerHttpServer(service, new InetSocketAddress("127.0.0.1", 0));
        server.start();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return request("GET", path, null, null);
    }

    private HttpResponse<String> create(String form) throws IOException, InterruptedException {
        return request("POST", "/api/links", FORM_CONTENT_TYPE, form);
    }

    private HttpResponse<String> request(String method, String path, String contentType, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(5));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void assertRedirect(HttpResponse<String> response) {
        assertEquals(302, response.statusCode(), response.body());
        assertEquals(TARGET, response.headers().firstValue("Location").orElseThrow());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    }

    private static void assertJson(HttpResponse<String> response) {
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        assertTrue(response.body().strip().startsWith("{"));
        assertTrue(response.body().strip().endsWith("}"));
    }

    private static String stringField(String json, String name) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        assertTrue(matcher.find(), () -> "Missing JSON field " + name + ": " + json);
        return matcher.group(1);
    }

    private static void assertNumberField(String json, String name, int expected) {
        Pattern field = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*" + expected + "\\s*[,}]");
        assertTrue(field.matcher(json).find(), () -> "Incorrect JSON field " + name + ": " + json);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Stream<Arguments> unsupportedMethods() {
        return Stream.of(
                Arguments.of("POST", "/health", "GET"),
                Arguments.of("HEAD", "/health", "GET"),
                Arguments.of("GET", "/api/links", "POST"),
                Arguments.of("PUT", "/api/links", "POST"));
    }

    private static Stream<String> invalidForms() {
        String url = "url=" + encode(TARGET);
        return Stream.of("", "limit=2", "url=", "url=%ZZ", "url=%", "url", url + "&extra=value",
                url + "&url=" + encode(TARGET), url + "&limit=1&limit=2", url + "&limit=0", url + "&limit=-1",
                url + "&limit=11", url + "&limit=not-an-integer", url + "&limit=2147483648",
                url + "&owner=invalid", url + "&owner=" + OWNER, "url=" + encode("ftp://example.com/path"));
    }
}
