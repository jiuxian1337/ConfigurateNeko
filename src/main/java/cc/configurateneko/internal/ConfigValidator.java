package cc.configurateneko.internal;

import cc.configurateneko.annotation.DurationRange;
import cc.configurateneko.annotation.NotBlank;
import cc.configurateneko.annotation.NotNull;
import cc.configurateneko.annotation.Pattern;
import cc.configurateneko.annotation.Range;
import cc.configurateneko.serializer.DurationSerializer;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Setting;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Recursive annotation-based configuration validator and schema completeness checker.
 */
public final class ConfigValidator {

    private ConfigValidator() {}

    public static void validate(Object instance, String prefix, Object defaults, List<String> errors) {
        if (instance == null) {
            return;
        }
        for (Field field : allFields(instance.getClass())) {
            Setting setting = field.getAnnotation(Setting.class);
            if (setting == null) {
                continue;
            }
            field.setAccessible(true);
            String key = setting.value().isEmpty() ? field.getName() : setting.value();
            String path = prefix.isEmpty() ? key : prefix + "." + key;

            try {
                Object value = field.get(instance);
                Object defaultVal = defaults == null ? null : field.get(defaults);

                if (field.isAnnotationPresent(NotNull.class) && value == null) {
                    errors.add(path + " cannot be null");
                    restoreDefault(field, instance, defaultVal);
                    continue;
                }

                if (field.isAnnotationPresent(NotBlank.class)) {
                    if (!(value instanceof String s) || s.trim().isEmpty()) {
                        errors.add(path + " cannot be blank");
                        restoreDefault(field, instance, defaultVal);
                        continue;
                    }
                }

                Pattern pattern = field.getAnnotation(Pattern.class);
                if (pattern != null) {
                    if (!(value instanceof String s) || !java.util.regex.Pattern.matches(pattern.value(), s)) {
                        String detail = pattern.message().isEmpty() ? "does not match " + pattern.value() : pattern.message();
                        errors.add(path + " " + detail + ": " + value);
                        restoreDefault(field, instance, defaultVal);
                        continue;
                    }
                }

                Range range = field.getAnnotation(Range.class);
                if (range != null) {
                    if (!(value instanceof Number num) || Double.isNaN(num.doubleValue())
                            || num.doubleValue() < range.min() || num.doubleValue() > range.max()) {
                        errors.add(path + " out of range [" + range.min() + ", " + range.max() + "]: " + value);
                        restoreDefault(field, instance, defaultVal);
                        continue;
                    }
                }

                DurationRange durationRange = field.getAnnotation(DurationRange.class);
                if (durationRange != null) {
                    if (!(value instanceof Duration duration) || !isWithinDurationRange(duration, durationRange)) {
                        errors.add(path + " out of duration range [" + boundsText(durationRange) + "]: " + value);
                        restoreDefault(field, instance, defaultVal);
                        continue;
                    }
                }

                if (value == null) {
                    continue;
                }

                if (value.getClass().isAnnotationPresent(ConfigSerializable.class)) {
                    validate(value, path, defaultVal, errors);
                } else if (value instanceof Collection<?> collection) {
                    int index = 0;
                    for (Object element : collection) {
                        if (element != null && element.getClass().isAnnotationPresent(ConfigSerializable.class)) {
                            validate(element, path + "[" + index + "]", null, errors);
                        }
                        index++;
                    }
                } else if (value instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        Object entryVal = entry.getValue();
                        if (entryVal != null && entryVal.getClass().isAnnotationPresent(ConfigSerializable.class)) {
                            validate(entryVal, path + "." + entry.getKey(), null, errors);
                        }
                    }
                }
            } catch (IllegalAccessException e) {
                errors.add(path + " validation failed: " + e.getMessage());
            }
        }
    }

    /**
     * Checks whether {@code actual} is missing any non-virtual keys present in {@code defaults}.
     */
    public static boolean hasMissingNodes(ConfigurationNode actual, ConfigurationNode defaults) {
        if (defaults.isMap()) {
            if (!actual.isMap()) {
                return true;
            }
            for (Map.Entry<Object, ? extends ConfigurationNode> entry : defaults.childrenMap().entrySet()) {
                ConfigurationNode actualChild = actual.node(entry.getKey());
                if (actualChild.virtual() || hasMissingNodes(actualChild, entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isWithinDurationRange(Duration duration, DurationRange range) {
        if (!range.min().isEmpty()) {
            Duration min = DurationSerializer.parse(range.min());
            if (duration.compareTo(min) < 0) {
                return false;
            }
        }
        if (!range.max().isEmpty()) {
            Duration max = DurationSerializer.parse(range.max());
            if (duration.compareTo(max) > 0) {
                return false;
            }
        }
        return true;
    }

    private static String boundsText(DurationRange range) {
        String min = range.min().isEmpty() ? "0ms" : range.min();
        String max = range.max().isEmpty() ? "∞" : range.max();
        return min + ", " + max;
    }

    private static void restoreDefault(Field field, Object instance, Object defaultVal) throws IllegalAccessException {
        if (defaultVal != null) {
            field.set(instance, defaultVal);
        }
    }

    public static List<Field> allFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> cur = type; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                fields.add(field);
            }
        }
        return fields;
    }
}
