package ru.shortener.infra;

import ru.shortener.core.Browser;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;

public final class DesktopBrowser implements Browser {
    @Override
    public void open(URI target) throws IOException {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.BROWSE)) {
                    desktop.browse(target);
                    return;
                }
            }
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            throw new IOException("Не удалось открыть ссылку в системном браузере", error);
        }
        throw new IOException("Открытие ссылок в системном браузере недоступно в этом окружении");
    }
}
