# ConfigurateNeko

Platform-agnostic, strongly-typed YAML configuration manager built on [Sponge Configurate](https://github.com/SpongePowered/Configurate).

## Features

- **Type-Safe Object Mapping**: `@ConfigSerializable` POJOs with lock-free `volatile` snapshot reads (`getConfig()`).
- **Annotation & Cross-Field Validation**: Built-in `@Range`, `@DurationRange`, `@NotBlank`, `@NotNull`, `@Pattern`, plus `Validatable` / custom validators.
- **Safe Startup & Atomic Reload**: Auto-repairs invalid annotated fields to defaults at startup, auto-backfills missing schema keys, and atomically rolls back failed reloads.
- **Chained Schema Migrations**: Versioned `MigrationStep` pipeline with automatic `.v<old>.bak` backups.
- **Localized Comments**: `comments_<lang>.properties` bundles with automatic dot-path fallback (`@CommentKey` optional) and block-scalar-safe YAML comment rendering.
- **Hash-Deduplicated Hot Reload**: `WatchService` with configurable debounce, SHA-256 content-hash deduplication, and custom main-thread `Executor` dispatching.
- **Transactional Mutations**: `mutate(...)` validates a copy before persisting atomically (`ATOMIC_MOVE`).

## Installation

### Gradle (Maven Local / JitPack)

```groovy
repositories {
    mavenCentral()
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation 'com.github.jiuxian1337:ConfigurateNeko:1.0.0'
    // or from mavenLocal():
    // implementation 'cc.configurateneko:configurate-neko:1.0.0'
}
```

## Quick Start

```java
@ConfigSerializable
public class PluginConfig implements Validatable {
    @Setting("config-version")
    @Range(min = 1, max = 100)
    private int version = 1;

    @Setting("language")
    @NotBlank
    private String language = "zh_CN";

    @Setting("auto-reload")
    private boolean autoReload = true;

    @Setting("cleanup-interval")
    @DurationRange(min = "15s")
    private Duration cleanupInterval = Duration.ofMinutes(5);

    @Override
    public void validate(List<String> errors) {
        // Cross-field checks
    }
}
```

```java
ConfigManager<PluginConfig> configManager = ConfigManager.builder(PluginConfig.class, dataDir.resolve("config.yml"))
        .currentVersion(1)
        .languageExtractor(PluginConfig::getLanguage)
        .autoReloadExtractor(PluginConfig::isAutoReload)
        .commentResource("comments", getClass().getClassLoader())
        .dispatcher(task -> Bukkit.getScheduler().runTask(plugin, task))
        .logger(plugin.getLogger())
        .build();

configManager.init();
```
