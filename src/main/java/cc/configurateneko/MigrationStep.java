package cc.configurateneko;

import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Transforms a configuration tree from one schema version to the next.
 */
@FunctionalInterface
public interface MigrationStep {
    void migrate(CommentedConfigurationNode root) throws ConfigurateException;
}
