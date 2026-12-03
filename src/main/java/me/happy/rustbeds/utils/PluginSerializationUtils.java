package me.happy.rustbeds.utils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;

public final class PluginSerializationUtils {
    private static final String CURRENT_PACKAGE_PREFIX = "me.happy.rustbeds.";
    private static final String[] LEGACY_PACKAGE_PREFIXES = {
            "me.gabrielfj.multiplebedspawn.",
            "me.gabij.multiplebedspawn."
    };

    private PluginSerializationUtils() {
    }

    public static <T extends Serializable> byte[] serialize(T value) {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream();
             ObjectOutputStream objectOutput = new ObjectOutputStream(output)) {
            objectOutput.writeObject(value);
            objectOutput.flush();
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize " + value.getClass().getSimpleName(), e);
        }
    }

    public static <T> T deserialize(byte[] bytes, Class<T> type) {
        try (InputStream input = new ByteArrayInputStream(bytes);
             ObjectInputStream objectInput = new LegacyPackageObjectInputStream(input)) {
            Object value = objectInput.readObject();
            if (!type.isInstance(value)) {
                throw new IllegalArgumentException("Expected serialized " + type.getSimpleName());
            }
            return type.cast(value);
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalArgumentException("Could not deserialize " + type.getSimpleName(), e);
        }
    }

    private static class LegacyPackageObjectInputStream extends ObjectInputStream {
        private LegacyPackageObjectInputStream(InputStream in) throws IOException {
            super(in);
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
            String className = desc.getName();
            for (String legacyPackagePrefix : LEGACY_PACKAGE_PREFIXES) {
                if (className.startsWith(legacyPackagePrefix)) {
                    className = CURRENT_PACKAGE_PREFIX + className.substring(legacyPackagePrefix.length());
                    break;
                }
            }
            return super.resolveClass(ObjectStreamClass.lookup(Class.forName(className)));
        }
    }
}
