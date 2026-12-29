package cc.configurateneko.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a {@link java.time.Duration} field falls within {@code [min, max]}.
 * Bounds use the same syntax as {@link cc.configurateneko.serializer.DurationSerializer} (e.g. {@code "15s"}, {@code "24h"}).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface DurationRange {
    String min() default "";

    String max() default "";
}
