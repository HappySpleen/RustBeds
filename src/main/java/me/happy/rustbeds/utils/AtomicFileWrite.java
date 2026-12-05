package me.happy.rustbeds.utils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

public final class AtomicFileWrite {
    private AtomicFileWrite() {
    }

    public static void replace(Path target, Prepare prepare) throws IOException {
        replace(target, "." + target.toAbsolutePath().getFileName() + "-", prepare);
    }

    static void replace(Path target, String stagePrefix, Prepare prepare) throws IOException {
        Path destination = target.toAbsolutePath();
        Path staged = Files.createTempFile(destination.getParent(), stagePrefix, ".tmp");
        try {
            prepare.write(staged);
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException | SecurityException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    public static void writeAndSync(Path staged, byte[] content) throws IOException {
        try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    @FunctionalInterface
    public interface Prepare {
        void write(Path staged) throws IOException;
    }
}
