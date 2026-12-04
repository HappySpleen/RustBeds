package me.happy.rustbeds.utils;

import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import org.bukkit.Material;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.InvalidObjectException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

public final class PluginSerializationUtils {
    // These limits leave room for old servers with quotas far above the default of 15 points.
    private static final int MAX_PAYLOAD_BYTES = 1024 * 1024;
    private static final int MAX_REFERENCES = 32_768;
    private static final int MAX_DEPTH = 8;
    private static final int MAX_MAP_CAPACITY = 8_192;

    private static final Map<String, Class<?>> LEGACY_BED_CLASSES = Map.ofEntries(
            Map.entry(PlayerBedsData.class.getName(), PlayerBedsData.class),
            Map.entry(BedData.class.getName(), BedData.class),
            Map.entry(BedData.RespawnPointType.class.getName(), BedData.RespawnPointType.class),
            Map.entry("me.gabrielfj.multiplebedspawn.models.PlayerBedsData", PlayerBedsData.class),
            Map.entry("me.gabrielfj.multiplebedspawn.models.BedData", BedData.class),
            Map.entry("me.gabij.multiplebedspawn.models.PlayerBedsData", PlayerBedsData.class),
            Map.entry("me.gabij.multiplebedspawn.models.BedData", BedData.class),
            Map.entry("me.gabij.multiplebedspawn.models.BedData$RespawnPointType", BedData.RespawnPointType.class),
            Map.entry(HashMap.class.getName(), HashMap.class),
            Map.entry(Material.class.getName(), Material.class),
            Map.entry(Enum.class.getName(), Enum.class)
    );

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

    public static PlayerBedsData deserializeLegacyBeds(byte[] bytes) {
        // Strings are read directly by ObjectInputStream, so bound the entire input before opening it.
        if (bytes.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Legacy bed payload exceeds " + MAX_PAYLOAD_BYTES + " bytes");
        }
        try (var input = new LegacyBedsInputStream(bytes)) {
            return input.readBeds();
        } catch (IOException | ClassNotFoundException | ClassCastException exception) {
            String detail = exception.getMessage();
            if (detail == null) {
                detail = exception.getClass().getSimpleName();
            }
            // Malformed stream descriptors and enum names can contain arbitrary text.
            detail = detail.substring(0, Math.min(detail.length(), 256)).replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", "?");
            throw new IllegalArgumentException("Could not decode legacy bed payload: " + detail, exception);
        }
    }

    private static final class LegacyBedsInputStream extends ObjectInputStream {
        private String filterRejection;

        private LegacyBedsInputStream(byte[] bytes) throws IOException {
            super(new ByteArrayInputStream(bytes));
            ObjectInputFilter streamFilter = this::checkLegacyGraph;
            ObjectInputFilter serverFilter = getObjectInputFilter();
            setObjectInputFilter(serverFilter == null ? streamFilter : ObjectInputFilter.merge(streamFilter, serverFilter));
        }

        private PlayerBedsData readBeds() throws IOException, ClassNotFoundException {
            try {
                if (readObject() instanceof PlayerBedsData beds) {
                    return beds;
                }
                throw new InvalidObjectException("Expected serialized PlayerBedsData");
            } catch (InvalidClassException exception) {
                if (filterRejection != null) {
                    throw new InvalidClassException(filterRejection, exception);
                }
                throw exception;
            } catch (StackOverflowError error) {
                // HashMap hashes keys as it reads them. A back-reference can make that hash recursive.
                throw new InvalidObjectException("Recursive legacy bed payload", error);
            }
        }

        private ObjectInputFilter.Status checkLegacyGraph(ObjectInputFilter.FilterInfo info) {
            if (info.depth() > MAX_DEPTH) {
                return reject("Legacy bed graph exceeds depth " + MAX_DEPTH);
            }
            if (info.references() > MAX_REFERENCES) {
                return reject("Legacy bed graph exceeds " + MAX_REFERENCES + " references");
            }
            Class<?> type = info.serialClass();
            if (type == null) {
                return ObjectInputFilter.Status.UNDECIDED;
            }
            if (info.depth() == 1 && type != PlayerBedsData.class) {
                return reject("Expected serialized PlayerBedsData");
            }
            if (type == Map.Entry[].class) {
                // HashMap checks this internal allocation. No array class can be resolved from the stream.
                if (info.depth() != 2) {
                    return reject("Unexpected nested map in legacy bed payload");
                }
                if (info.arrayLength() > MAX_MAP_CAPACITY) {
                    return reject("Legacy bed map exceeds capacity " + MAX_MAP_CAPACITY);
                }
            } else if (!LEGACY_BED_CLASSES.containsValue(type)) {
                return reject("Unexpected legacy bed class " + type.getName());
            }
            return ObjectInputFilter.Status.ALLOWED;
        }

        private ObjectInputFilter.Status reject(String reason) {
            filterRejection = reason;
            return ObjectInputFilter.Status.REJECTED;
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass descriptor) throws InvalidClassException {
            Class<?> type = LEGACY_BED_CLASSES.get(descriptor.getName());
            if (type == null) {
                throw new InvalidClassException("Unexpected legacy bed class " + descriptor.getName());
            }
            return type;
        }

        @Override
        protected Class<?> resolveProxyClass(String[] interfaces) throws InvalidClassException {
            throw new InvalidClassException("Unexpected proxy in legacy bed payload");
        }
    }
}
