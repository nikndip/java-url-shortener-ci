package ru.shortener.infra;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

public final class AppLock implements AutoCloseable {
    private final FileChannel channel;

    private AppLock(FileChannel channel) {
        this.channel = channel;
    }

    public static AppLock acquire(Path dataFile) throws IOException {
        Path file = dataFile.toAbsolutePath().normalize();
        Path directory = file.getParent();
        if (directory == null) {
            throw new IOException("Ожидался путь к файлу хранилища: " + file);
        }
        Files.createDirectories(directory);
        Path lockFile = directory.resolve(file.getFileName() + ".lock");
        FileChannel channel = FileChannel.open(lockFile, CREATE, WRITE);
        String alreadyLocked = "Хранилище уже используется другим экземпляром программы: " + file;
        try {
            try {
                if (channel.tryLock() != null) {
                    return new AppLock(channel);
                }
            } catch (OverlappingFileLockException error) {
                throw new IOException(alreadyLocked, error);
            }
            throw new IOException(alreadyLocked);
        } catch (IOException | RuntimeException error) {
            try {
                channel.close();
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
