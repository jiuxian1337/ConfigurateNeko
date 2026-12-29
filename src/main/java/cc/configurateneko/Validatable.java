package cc.configurateneko;

import java.util.List;

/**
 * Optional interface implemented by configuration POJOs that require cross-field validation.
 */
@FunctionalInterface
public interface Validatable {
    /**
     * Validates this configuration instance and appends any human-readable errors to {@code errors}.
     */
    void validate(List<String> errors);
}
