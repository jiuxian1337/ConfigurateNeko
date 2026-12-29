# ConfigurateNeko

Strongly-typed YAML configuration manager built on [Sponge Configurate](https://github.com/SpongePowered/Configurate). Platform-agnostic, Java 17+.

## Features

- **Typed snapshots**: `@ConfigSerializable` POJOs, read lock-free via `getConfig()`.
- **Validation**: `@Range`, `@DurationRange`, `@NotBlank`, null sections, plus cross-field checks through `Validatable`.
- **Self-healing startup**: fields with a wrong type or failing validation are restored to their defaults individually; missing keys are written back to the file.
- **Safe reload**: `reload()` validates a candidate first and keeps the current config on any error, returning a per-field change list.
- **Migrations**: `MigrationStep`s run in version order on `config-version`, with a `config.yml.v<old>.bak` backup.
- **Localized comments**: `<prefix>_<language>.properties`, keyed by dotted path (`clear-block.interval`), plus `header`.
- **Hot reload**: file watcher with 300 ms debounce that ignores writes whose content is unchanged, dispatched on your executor.
- **Atomic writes**: temp file + `ATOMIC_MOVE`.

## Installation

```groovy
repositories {
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation 'com.github.jiuxian1337:ConfigurateNeko:1.1.0'
}
```

Relocate `cc.configurateneko`, `org.spongepowered.configurate`, `io.leangen.geantyref` and `org.yaml.snakeyaml` when shading.

## Usage

Every field must carry `@Setting("key")`, and the root class must declare `config-version`.

```java
@ConfigSerializable
public class PluginConfig {
    @Setting("config-version")
    private int version = 1;

    @Setting("language")
    @NotBlank
    private String language = "zh_CN";

    @Setting("auto-reload")
    private boolean autoReload = true;

    @Setting("cleanup-interval")
    @DurationRange(min = "15s")
    private Duration cleanupInterval = Duration.ofMinutes(5);
}
```

```java
ConfigManager<PluginConfig> manager = ConfigManager.builder(PluginConfig.class, dataFolder.resolve("config.yml"))
        .currentVersion(1)
        .language(PluginConfig::getLanguage)
        .autoReload(PluginConfig::isAutoReload)
        .comments("comments") // comments_zh_CN.properties, comments_en_US.properties
        .dispatcher(task -> Bukkit.getScheduler().runTask(plugin, task))
        .logger(plugin.getLogger())
        .build();

manager.init();
PluginConfig config = manager.getConfig();
ConfigManager.ReloadResult result = manager.reload();
manager.close();
```

`comments_zh_CN.properties`:

```properties
header=Plugin configuration
language=Comment language: zh_CN / en_US
cleanup-interval=Cleanup interval, supports ms / t / s / m / h / d
```
