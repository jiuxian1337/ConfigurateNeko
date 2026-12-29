package cc.configurateneko.serializer;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;
import org.spongepowered.configurate.serialize.TypeSerializer;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Locale;

/**
 * Serializes {@link Duration} as {@code 500ms}, {@code 20t} (ticks), {@code 30s}, {@code 5m}, {@code 1h} or {@code 2d};
 * a bare number means seconds.
 */
public class DurationSerializer implements TypeSerializer<Duration> {

    @Override
    public Duration deserialize(Type type, ConfigurationNode node) throws SerializationException {
        if (node.raw() == null) {
            return null;
        }
        try {
            return parse(node.getString());
        } catch (IllegalArgumentException e) {
            throw new SerializationException(node, Duration.class, e.getMessage(), e);
        }
    }

    @Override
    public void serialize(Type type, @Nullable Duration obj, ConfigurationNode node) throws SerializationException {
        node.set(obj == null ? null : format(obj));
    }

    public static Duration parse(String raw) {
        String s = raw.strip().toLowerCase(Locale.ROOT);
        try {
            Duration duration = s.endsWith("ms") ? Duration.ofMillis(number(s, 2)) : switch (s.isEmpty() ? ' ' : s.charAt(s.length() - 1)) {
                case 't' -> Duration.ofMillis(Math.multiplyExact(number(s, 1), 50L));
                case 's' -> Duration.ofSeconds(number(s, 1));
                case 'm' -> Duration.ofMinutes(number(s, 1));
                case 'h' -> Duration.ofHours(number(s, 1));
                case 'd' -> Duration.ofDays(number(s, 1));
                default -> Duration.ofSeconds(number(s, 0));
            };
            if (duration.isNegative()) {
                throw new IllegalArgumentException("Duration cannot be negative: " + raw);
            }
            return duration;
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Invalid duration: " + raw, e);
        }
    }

    public static String format(Duration duration) {
        long millis = duration.toMillis();
        if (millis >= 3_600_000L && millis % 3_600_000L == 0) {
            return millis / 3_600_000L + "h";
        }
        if (millis >= 60_000L && millis % 60_000L == 0) {
            return millis / 60_000L + "m";
        }
        return millis % 1000L == 0 ? millis / 1000L + "s" : millis + "ms";
    }

    private static long number(String s, int suffixLength) {
        return Long.parseLong(s.substring(0, s.length() - suffixLength).strip());
    }
}
