package cc.configurateneko.internal;

import cc.configurateneko.annotation.DurationRange;
import cc.configurateneko.annotation.NotBlank;
import cc.configurateneko.annotation.Range;
import cc.configurateneko.serializer.DurationSerializer;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Setting;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public final class ConfigValidator {

    private ConfigValidator() {}

    /**
     * Validates annotated {@code @Setting} fields recursively. Invalid fields are reported and,
     * when {@code defaults} is given, restored to their default values.
     */
    public static void validate(Object instance, String prefix, Object defaults, List<String> errors) {
        for (Field field : settings(instance.getClass())) {
            String path = prefix.isEmpty() ? key(field) : prefix + "." + key(field);
            try {
                Object value = field.get(instance);
                Object defaultValue = defaults == null ? null : field.get(defaults);
                String error = check(field, value);
                if (error != null) {
                    errors.add(path + " " + error + ": " + value);
                    if (defaults != null) {
                        field.set(instance, defaultValue);
                    }
                } else if (isSection(field)) {
                    validate(value, path, defaultValue, errors);
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * Whether any {@code @Setting} key of {@code type} (including nested sections) is absent from {@code node}.
     */
    public static boolean hasMissing(ConfigurationNode node, Class<?> type) {
        for (Field field : settings(type)) {
            ConfigurationNode child = node.node(key(field));
            if (child.virtual() || (isSection(field) && hasMissing(child, field.getType()))) {
                return true;
            }
        }
        return false;
    }

    static List<Field> settings(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> cur = type; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (field.isAnnotationPresent(Setting.class)) {
                    field.setAccessible(true);
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    static String key(Field field) {
        String value = field.getAnnotation(Setting.class).value();
        return value.isEmpty() ? field.getName() : value;
    }

    static boolean isSection(Field field) {
        return field.getType().isAnnotationPresent(ConfigSerializable.class);
    }

    private static String check(Field field, Object value) {
        if (value == null && isSection(field)) {
            return "cannot be null";
        }
        if (field.isAnnotationPresent(NotBlank.class) && !(value instanceof String s && !s.isBlank())) {
            return "cannot be blank";
        }
        Range range = field.getAnnotation(Range.class);
        if (range != null && !(value instanceof Number n && n.doubleValue() >= range.min() && n.doubleValue() <= range.max())) {
            return "out of range [" + range.min() + ", " + range.max() + "]";
        }
        DurationRange durationRange = field.getAnnotation(DurationRange.class);
        if (durationRange != null && !(value instanceof Duration d && within(d, durationRange))) {
            return "out of range [" + durationRange.min() + ", " + durationRange.max() + "]";
        }
        return null;
    }

    private static boolean within(Duration duration, DurationRange range) {
        return (range.min().isEmpty() || duration.compareTo(DurationSerializer.parse(range.min())) >= 0)
                && (range.max().isEmpty() || duration.compareTo(DurationSerializer.parse(range.max())) <= 0);
    }
}
