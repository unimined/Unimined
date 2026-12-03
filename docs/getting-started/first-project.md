# First Project

A flat, single-loader mod environment on native Minecraft — three
files: `settings.gradle.kts` (plugin + dependency repos — see
[Installation](installation.md) for what each block does),
`build.gradle.kts`, and `gradle.properties`.

**`settings.gradle.kts`** — plugin + dependency repos:

=== "Kotlin `settings.gradle.kts`"
    ```kotlin
    --8<-- "generated/settings.gradle.kts"
    ```

=== "Groovy `settings.gradle`"
    ```groovy
    --8<-- "generated/settings.gradle"
    ```

**`build.gradle.kts`** — plugin, env, mappings, deps:

=== "Kotlin `build.gradle.kts`"
    ```kotlin
    --8<-- "generated/flat-fabric.gradle.kts"
    ```

=== "Groovy `build.gradle`"
    ```groovy
    --8<-- "generated/flat-fabric.gradle"
    ```

**`gradle.properties`** — versions pinned per prop key:

=== "`gradle.properties`"
    ```properties
    --8<-- "generated/gradle.properties"
    ```
Key pieces:

- `unimined { minecraft { } }` — an *environment* bound to the `main`
  source set. `version` is the MC version; `fabric("…")` applies a
  loader (named verbs like `forge(…)`/`neoforge(…)` are sugar for the
  generic `loader("<id>", "…")` — see [Loaders](../guide/loaders.md)).
- `mappings { }` — the remap chain (`yarn(...)` here — the version
  lives in `gradle.properties`; see
  [Mappings](../guide/mappings.md)).
- `mod { }` — mod metadata (`id`, `name`, `version`) emitted
  into the loader's descriptor at build time — this is what makes the
  jar a mod fabric will load rather than a plain library.
- `dependencies { }` — env `mod*` configurations take mod artifacts and
  remap them onto your mappings.

## Write the mod

One class is a working mod — `src/main/java/com/example/examplemod/ExampleMod.java`:

```java
package com.example.examplemod;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExampleMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("examplemod");

    @Override
    public void onInitialize() {
        LOGGER.info("Hello from examplemod!");
    }
}
```

No registration step: the build scans for loader entrypoint classes
and writes them into `fabric.mod.json` itself. (Prefer authoring the
descriptor by hand? The scan is per-env disableable — see
[Mod Metadata](../guide/metadata.md).)

## Run it

```bash
./gradlew runClient
```

First launch takes a few minutes — Minecraft, mappings, and the
remap pipeline all materialize into the shared cache. A Minecraft
client window opens; in the mod list (or the log) you'll find
`examplemod`, and the console shows `Hello from examplemod!`.
Subsequent launches reuse the configuration cache and start in
seconds.

## Build the jar

```bash
./gradlew build
```

The distributable lands in `build/libs/` — the remap pipeline has
already reobfuscated it for production, so the jar you ship is the
one that links against real Minecraft. For most loaders that's the
end of the happy path: drop it in a mods folder.

## Where next

- Multiple loaders or MC versions → [Multiple Source Sets & Projects](../guide/multi-project.md)
- Dependencies on other mods → [Dependencies](../guide/dependencies.md)
- Run configurations (memory, args, servers) → [Run Configs](../guide/run-configs.md)
- Everything environments can do → [Environments](../guide/environments.md)
