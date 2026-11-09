package ru.shortener.infra;

import ru.shortener.core.InactiveReason;
import ru.shortener.core.Link;
import ru.shortener.core.LinkRepository;
import ru.shortener.core.LinkState;
import ru.shortener.core.RetiredLink;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

public final class FileLinkRepository implements LinkRepository {
    private static final String HEADER = "URL-SHORTENER\t1";

    private final Path file;

    public FileLinkRepository(Path file) {
        this.file = file.toAbsolutePath().normalize();
        if (this.file.getParent() == null) {
            throw new IllegalArgumentException("Ожидался путь к файлу хранилища: " + file);
        }
    }

    @Override
    public LinkState load() throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return readSnapshot(reader);
        } catch (NoSuchFileException error) {
            if (Files.notExists(file, NOFOLLOW_LINKS)) {
                return LinkState.empty();
            }
            throw readFailure(error);
        } catch (IOException error) {
            throw readFailure(error);
        }
    }

    private IOException readFailure(IOException cause) {
        return new IOException("Не удалось прочитать хранилище " + file + ": " + cause.getMessage(), cause);
    }

    private static LinkState readSnapshot(BufferedReader reader) throws IOException {
        if (!HEADER.equals(reader.readLine())) {
            throw new IOException("Отсутствует заголовок или версия формата не поддерживается");
        }
        Set<UUID> owners = new HashSet<>();
        Map<String, Link> active = new HashMap<>();
        Map<String, RetiredLink> retired = new HashMap<>();
        long lineNumber = 1;
        String line;
        while ((line = reader.readLine()) != null) {
            lineNumber++;
            String[] fields = line.split("\t", -1);
            try {
                switch (fields[0]) {
                    case "OWNER" -> {
                        requireFieldCount(fields, 2);
                        if (!owners.add(parseUuid(fields[1]))) {
                            throw new IllegalArgumentException("UUID пользователя повторяется");
                        }
                    }
                    case "ACTIVE" -> {
                        requireFieldCount(fields, 7);
                        Link link = new Link(fields[1], parseUuid(fields[2]), URI.create(fields[3]),
                                Integer.parseInt(fields[4]), Integer.parseInt(fields[5]), Instant.parse(fields[6]));
                        if (active.putIfAbsent(link.code(), link) != null) {
                            throw new IllegalArgumentException("Код активной ссылки повторяется");
                        }
                    }
                    case "RETIRED" -> {
                        requireFieldCount(fields, 5);
                        RetiredLink link = new RetiredLink(fields[1], parseUuid(fields[2]),
                                InactiveReason.valueOf(fields[3]), Instant.parse(fields[4]));
                        if (retired.putIfAbsent(link.code(), link) != null) {
                            throw new IllegalArgumentException("Код неактивной ссылки повторяется");
                        }
                    }
                    case "END" -> {
                        requireFieldCount(fields, 2);
                        if (!Long.toString(lineNumber - 2).equals(fields[1]) || reader.readLine() != null) {
                            throw new IllegalArgumentException("Некорректное завершение файла");
                        }
                        return new LinkState(owners, active, retired);
                    }
                    default -> throw new IllegalArgumentException("Неизвестный тип записи");
                }
            } catch (IllegalArgumentException | DateTimeParseException error) {
                throw new IOException("Некорректная запись в строке " + lineNumber + ": "
                        + error.getMessage(), error);
            }
        }
        throw new IOException("Файл хранилища оборван: отсутствует завершающая строка");
    }

    private static void requireFieldCount(String[] fields, int expected) {
        if (fields.length != expected) {
            throw new IllegalArgumentException("Неверное число полей");
        }
    }

    private static UUID parseUuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) {
            throw new IllegalArgumentException("Некорректный формат UUID");
        }
        return id;
    }

    @Override
    public void save(LinkState state) throws IOException {
        Path directory = file.getParent();
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "shortener-", ".tmp");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                writeSnapshot(writer, state);
            }
            Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING);
        } catch (IOException | RuntimeException error) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException | RuntimeException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    private static void writeSnapshot(BufferedWriter writer, LinkState state) throws IOException {
        writeRow(writer, HEADER);
        for (UUID owner : state.owners().stream().sorted().toList()) {
            writeRow(writer, "OWNER", owner.toString());
        }
        for (Link link : new TreeMap<>(state.active()).values()) {
            writeRow(writer, "ACTIVE", link.code(), link.owner().toString(), link.target().toString(),
                    Integer.toString(link.limit()), Integer.toString(link.visits()), link.expiresAt().toString());
        }
        for (RetiredLink link : new TreeMap<>(state.retired()).values()) {
            writeRow(writer, "RETIRED", link.code(), link.owner().toString(), link.reason().name(),
                    link.at().toString());
        }
        long recordCount = (long) state.owners().size() + state.active().size() + state.retired().size();
        writeRow(writer, "END", Long.toString(recordCount));
    }

    private static void writeRow(BufferedWriter writer, String... fields) throws IOException {
        writer.write(String.join("\t", fields));
        writer.write('\n');
    }
}
