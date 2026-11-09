package ru.shortener.core;

import java.io.IOException;

public interface LinkRepository {
    LinkState load() throws IOException;

    // A failed save must leave the previously persisted snapshot intact.
    void save(LinkState state) throws IOException;
}
