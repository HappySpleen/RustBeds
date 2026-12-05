package me.happy.rustbeds.utils;

import me.happy.rustbeds.utils.PlayerBedStore.DestroyedPoint;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Keeps confirmed world changes recoverable even when the main database cannot be read or written. */
final class DestroyedPointJournal {
    private static final int FORMAT = 1;
    private final Path path;
    private final Set<DestroyedPoint> pending = new LinkedHashSet<>();
    private boolean dirty;

    DestroyedPointJournal(Path path) {
        this.path = path;
        try (var input = new DataInputStream(Files.newInputStream(path))) {
            if (input.readInt() != FORMAT) {
                throw new IOException("Unsupported destroyed point journal format");
            }
            int count = input.readInt();
            if (count < 0) {
                throw new IOException("Invalid destroyed point journal count");
            }
            for (int i = 0; i < count; i++) {
                var position = new RespawnPointPosition(input.readUTF(), input.readUTF(), input.readInt(),
                        input.readInt(), input.readInt(), input.readBoolean());
                String uuid = input.readBoolean() ? input.readUTF() : null;
                pending.add(new DestroyedPoint(position, uuid));
            }
            if (input.read() != -1) {
                throw new IOException("Unexpected destroyed point journal data");
            }
        } catch (NoSuchFileException ignored) {
            // No prior invalidations.
        } catch (IOException exception) {
            throw new IllegalStateException("Could not load destroyed point journal " + path, exception);
        }
    }

    void addAll(Collection<DestroyedPoint> points) {
        dirty |= pending.addAll(points);
    }

    List<DestroyedPoint> snapshot() {
        return List.copyOf(pending);
    }

    void remove(DestroyedPoint point) {
        dirty |= pending.remove(point);
    }

    boolean blocks(RespawnPointPosition position, String uuid) {
        return pending.stream().anyMatch(point -> point.position().sameRegistryPosition(position)
                && (point.uuid() == null || point.uuid().equalsIgnoreCase(uuid)));
    }

    void resolve(DestroyedPoint unresolved, DestroyedPoint resolved) throws IOException {
        remove(unresolved);
        boolean added = resolved != null && pending.add(resolved);
        try {
            save();
        } catch (IOException | SecurityException exception) {
            if (added) {
                pending.remove(resolved);
            }
            pending.add(unresolved);
            throw exception;
        }
    }

    void save() throws IOException {
        if (!dirty) {
            return;
        }
        if (pending.isEmpty()) {
            Files.deleteIfExists(path);
            dirty = false;
            return;
        }
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(FORMAT);
            output.writeInt(pending.size());
            for (DestroyedPoint point : pending) {
                RespawnPointPosition position = point.position();
                output.writeUTF(position.world());
                output.writeUTF(position.worldName());
                output.writeInt(position.x());
                output.writeInt(position.y());
                output.writeInt(position.z());
                output.writeBoolean(position.anchor());
                output.writeBoolean(point.uuid() != null);
                if (point.uuid() != null) {
                    output.writeUTF(point.uuid());
                }
            }
        }
        AtomicFileWrite.replace(path, staged -> AtomicFileWrite.writeAndSync(staged, bytes.toByteArray()));
        dirty = false;
    }
}
