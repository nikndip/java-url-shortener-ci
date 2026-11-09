package ru.shortener.cli;

import ru.shortener.core.Link;
import ru.shortener.core.RetiredLink;
import ru.shortener.core.ShortenerService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public final class ShortenerCli {
    private static final String PROMPT = "short> ";
    private final ShortenerService service;
    private final BufferedReader input;
    private final PrintWriter output;
    private final Set<String> shownNotices = new HashSet<>();

    private UUID owner;
    private boolean awaitingInput;
    private boolean cleanupErrorShown;

    public ShortenerCli(ShortenerService service, BufferedReader input, PrintWriter output) {
        this.service = service;
        this.input = input;
        this.output = output;
    }

    public void run() throws IOException {
        synchronized (this) {
            output.println("Сервис сокращения ссылок");
            output.println("Введите help, чтобы посмотреть команды и примеры.");
        }

        while (true) {
            synchronized (this) {
                expireLinks();
                prompt();
                awaitingInput = true;
            }
            String line;
            try {
                line = input.readLine();
            } finally {
                synchronized (this) {
                    awaitingInput = false;
                }
            }
            if (line == null) {
                output.println();
                return;
            }
            synchronized (this) {
                try {
                    if (!execute(line.strip())) {
                        output.println("До свидания.");
                        return;
                    }
                } catch (IOException | IllegalArgumentException failure) {
                    output.println("Ошибка: " + failure.getMessage());
                    for (Throwable suppressed : failure.getSuppressed()) {
                        output.println("Ошибка восстановления: " + suppressed.getMessage());
                    }
                }
            }
        }
    }

    public synchronized void expireLinks() {
        try {
            service.cleanupExpired();
            showNewNotices();
            cleanupErrorShown = false;
        } catch (IOException failure) {
            if (!cleanupErrorShown) {
                if (awaitingInput) {
                    output.println();
                }
                output.println("Ошибка фоновой очистки: " + failure.getMessage());
                if (awaitingInput) {
                    prompt();
                }
                cleanupErrorShown = true;
            }
        }
    }

    private boolean execute(String line) throws IOException {
        if (line.isEmpty()) {
            return true;
        }
        String[] parts = line.split("\\s+");
        String command = parts[0].toLowerCase(Locale.ROOT);
        switch (command) {
            case "help" -> {
                requireArgs(parts, 1, "help");
                help();
            }
            case "exit" -> {
                requireArgs(parts, 1, "exit");
                return false;
            }
            case "shorten" -> shorten(parts);
            case "use" -> use(parts);
            case "whoami" -> {
                requireArgs(parts, 1, "whoami");
                output.println("UUID: " + requireOwner());
            }
            case "new-user" -> {
                requireArgs(parts, 1, "new-user");
                owner = null;
                shownNotices.clear();
                output.println("Новый UUID появится при создании первой ссылки.");
            }
            case "list" -> {
                requireArgs(parts, 1, "list");
                list();
            }
            case "edit" -> edit(parts);
            case "delete" -> {
                requireArgs(parts, 2, "delete <ссылка>");
                service.delete(requireOwner(), parts[1]);
                output.println("Ссылка удалена.");
            }
            case "open" -> {
                requireArgs(parts, 2, "open <ссылка>");
                open(parts[1]);
            }
            case "notifications" -> {
                requireArgs(parts, 1, "notifications");
                showHistory();
            }
            default -> {
                if (parts.length == 1 && (command.startsWith("http://") || command.startsWith("https://"))) {
                    open(parts[0]);
                } else {
                    throw new IllegalArgumentException("Неизвестная команда. Введите help.");
                }
            }
        }
        return true;
    }

    private void help() {
        output.println("""
                shorten <URL> [лимит]               создать короткую ссылку
                open <ссылка>                       открыть её в браузере
                <короткая ссылка>                   открыть в браузере без команды open
                list                                показать свои активные ссылки
                edit <ссылка> <URL|-> <лимит|->      изменить URL и/или лимит
                delete <ссылка>                     удалить свою ссылку
                whoami                              показать UUID владельца
                new-user                            начать сеанс нового пользователя
                use <UUID>                          вернуться к сохранённому пользователю
                notifications                       показать уведомления владельца
                help                                показать справку
                exit                                завершить работу

                Вместо полной короткой ссылки в open, edit и delete можно ввести её код.
                Пример создания: shorten https://example.com/catalog 2
                Пример редактирования: edit <код> - 5
                Символ - сохраняет текущее значение параметра.""");
    }

    private void shorten(String[] parts) throws IOException {
        if (parts.length < 2 || parts.length > 3) {
            throw usage("shorten <URL> [лимит]");
        }
        UUID previous = owner;
        Integer limit = parts.length == 3 ? parseLimit(parts[2]) : null;
        Link link = service.shorten(owner, parts[1], limit);
        owner = link.owner();
        if (previous == null) {
            output.println("UUID: " + owner);
            output.println("Сохраните UUID для управления своими ссылками.");
        }
        output.println("Короткая ссылка: " + service.shortUrl(link.code()));
        output.println("Лимит: " + link.limit() + ". Действует до: " + link.expiresAt() + " (UTC).");
    }

    private void use(String[] parts) {
        requireArgs(parts, 2, "use <UUID>");
        UUID selected;
        try {
            selected = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Введите полный UUID пользователя.");
        }
        if (!selected.toString().equalsIgnoreCase(parts[1]) || !service.hasOwner(selected)) {
            throw new IllegalArgumentException("Пользователь с таким UUID не найден.");
        }
        if (!selected.equals(owner)) {
            shownNotices.clear();
        }
        owner = selected;
        output.println("UUID: " + owner);
    }

    private void list() throws IOException {
        List<Link> links = service.links(requireOwner());
        if (links.isEmpty()) {
            output.println("Активных ссылок нет. Для создания введите shorten <URL>.");
            return;
        }
        output.println("Короткая ссылка | Переходы | Действует до (UTC) | Исходный URL");
        for (Link link : links) {
            output.printf("%s | %d/%d | %s | %s%n", service.shortUrl(link.code()), link.visits(),
                    link.limit(), link.expiresAt(), link.target());
        }
    }

    private void edit(String[] parts) throws IOException {
        requireArgs(parts, 4, "edit <ссылка> <URL|-> <лимит|->");
        String target = parts[2].equals("-") ? null : parts[2];
        Integer limit = parts[3].equals("-") ? null : parseLimit(parts[3]);
        Link updated = service.update(requireOwner(), parts[1], target, limit);
        output.println("Ссылка обновлена. Осталось переходов: " + updated.remaining() + ".");
    }

    private void open(String reference) throws IOException {
        Link opened = service.open(reference);
        output.println("Открыта исходная ссылка. Осталось переходов: " + opened.remaining() + ".");
        if (opened.remaining() == 0 && !opened.owner().equals(owner)) {
            output.println("Дальнейшие переходы заблокированы. Попросите владельца создать новую короткую ссылку.");
        }
    }

    private void showHistory() throws IOException {
        List<RetiredLink> notices = service.notifications(requireOwner());
        if (notices.isEmpty()) {
            output.println("Уведомлений нет.");
            return;
        }
        for (RetiredLink notice : notices) {
            printNotice(notice);
            shownNotices.add(notice.code());
        }
    }

    private void showNewNotices() throws IOException {
        if (owner == null) {
            return;
        }
        List<RetiredLink> notices = service.notifications(owner).stream()
                .filter(notice -> !shownNotices.contains(notice.code())).toList();
        if (notices.isEmpty()) {
            return;
        }
        if (awaitingInput) {
            output.println();
        }
        for (RetiredLink notice : notices) {
            printNotice(notice);
            shownNotices.add(notice.code());
        }
        if (awaitingInput) {
            prompt();
        }
    }

    private void printNotice(RetiredLink notice) {
        String reason = switch (notice.reason()) {
            case LIMIT_REACHED -> "лимит переходов исчерпан";
            case EXPIRED -> "срок действия истёк";
            case DELETED -> "ссылка удалена";
        };
        output.printf("Уведомление: %s недоступна, %s. Создайте новую короткую ссылку.%n",
                service.shortUrl(notice.code()), reason);
    }

    private UUID requireOwner() {
        if (owner == null) {
            throw new IllegalArgumentException("Создайте ссылку командой shorten или выберите UUID командой use.");
        }
        return owner;
    }

    private static int parseLimit(String input) {
        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Лимит должен быть целым числом.");
        }
    }

    private static void requireArgs(String[] parts, int count, String usage) {
        if (parts.length != count) {
            throw usage(usage);
        }
    }

    private static IllegalArgumentException usage(String usage) {
        return new IllegalArgumentException("Формат команды: " + usage);
    }

    private void prompt() {
        output.print(PROMPT);
        output.flush();
    }
}
