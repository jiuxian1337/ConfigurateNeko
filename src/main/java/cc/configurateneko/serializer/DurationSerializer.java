package cc.configurateneko.serializer;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;
import org.spongepowered.configurate.serialize.TypeSerializer;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Locale;

/**
 * Serializes {@link Duration} values using human-readable suffixes ({@code ms}, {@code t}, {@code s}, {@code m}, {@code h}, {@code d}).
 */
public class DurationSerializer implements TypeSerializer<Duration> {

    @Override
    public Duration deserialize(Type type, ConfigurationNode node) throws SerializationException {
        if (node.virtual() || node.raw() == null) {
            return null;
        }
        String raw = node.getString("");
        try {
            return parse(raw);
        } catch (IllegalArgumentException e) {
            throw new SerializationException(node, Duration.class, e.getMessage(), e);
        }
    }

    @Override
    public void serialize(Type type, @Nullable Duration obj, ConfigurationNode node) throws SerializationException {
        if (obj == null) {
            node.raw(null);
            return;
        }
        node.set(format(obj));
    }

    /**
     * Parses a duration string such as {@code 500ms}, {@code 20t}, {@code 30s}, {@code 5m}, {@code 1h}, or {@code 2d}.
     */
    public static Duration parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Duration cannot be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Duration cannot be empty");
        }
        try {
            Duration parsed;
            if (normalized.endsWith("ms")) {
                parsed = Duration.ofMillis(Long.parseLong(normalized.substring(0, normalized.length() - 2).trim()));
            } else if (normalized.endsWith("t")) {
                long ticks = Long.parseLong(normalized.substring(0, normalized.length() - 1).trim());
                parsed = Duration.ofMillis(Math.multiplyExact(ticks, 50L));
            } else if (normalized.endsWith("s")) {
                parsed = Duration.ofSeconds(Long.parseLong(normalized.substring(0, normalized.length() - 1).trim()));
            } else if (normalized.endsWith("m")) {
                parsed = Duration.ofMinutes(Long.parseLong(normalized.substring(0, normalized.length() - 1).trim()));
            } else if (normalized.endsWith("h")) {
                parsed = Duration.ofHours(Long.parseLong(normalized.substring(0, normalized.length() - 1).trim()));
            } else if (normalized.endsWith("d")) {
                parsed = Duration.ofDays(Long.parseLong(normalized.substring(0, normalized.length() - 1).trim()));
            } else {
                parsed = Duration.ofSeconds(Long.parseLong(normalized));
            }
            if (parsed.isNegative()) {
                throw new IllegalArgumentException("Duration cannot be negative: " + raw);
            }
            return parsed;
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Invalid duration: " + raw, e);
        }
    }

    /**
     * Formats a {@link Duration} into its compact unit representation.
     */
    public static String format(Duration duration) {
        long millis = duration.toMillis();
        if (millis >= 3_600_000L && millis % 3_600_000L == 0) {
            return (millis / 3_600_000L) + "h";
        }
        if (millis >= 60_000L && millis % 60_000L == 0) {
            return (millis / 60_000L) + "m";
        }
        if (millis % 1000L == 0) {
            return (millis / 1000L) + "s";
        }
        return millis + "ms";
    }
}
