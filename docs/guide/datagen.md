# Datagen

`env.datagen()` declares an auxiliary environment for data
generation — separate sources, its own classpath, but sharing the
parent env's Minecraft/loader/mappings via implicit-parent
inheritance:

=== "Kotlin `build.gradle.kts`"
    ```kotlin
    unimined {
        minecraft {
            version = "1.20.1"
            fabric("0.16.0")

            datagen()                          // env "data" → runData
            // or: datagen(client = true)      // client-side pack
        }
    }
    ```

=== "Groovy `build.gradle`"
    ```groovy
    unimined {
        minecraft {
            version.set("1.20.1")
            fabric("0.16.0")

            datagen()                          // env "data" → runData
            // or: datagen("data", true)       // client-side pack
        }
    }
    ```

## What it wires

- `src/data/` (or `src/<env>Data/`) — your datagen entrypoints live
  here, compiled against the parent's classpath
- `src/<parent>/generated` is added to the parent env's **resources** —
  generated JSON/tags/recipes land in the mod jar automatically
- A `run<Data>` configuration materializes from the loader's
  `datagenMain`/`datagenArgs` capabilities — `{output}` in the arg
  template resolves to `src/<env>/generated`
- `client = true` appends the loader's `datagenClientArg`
  (fabric: `--client`) for client-side packs

The mod still declares its loader's datagen entrypoint itself
(e.g. fabric's `fabric-datagen` key in `fabric.mod.json`) — unimined
only provides the env, classpath, and run.

## Naming

`datagen()` defaults to `data` on `main`, `<env>Data` elsewhere;
`datagen("mygen")` overrides. It's an aux env (`isAuxEnv`) —
excluded from publication and loader-jar merging.

## Loaders without datagen

If the loader descriptor has no `datagenMain` capability, the run
still registers but launches the plain game — a warning is logged.
Forge supplies `datagenArgs` through its userdev capabilities;
older loaders need a manual `runs.named("data") { mainClass = … }`.

## Multi-loader / union projects

Generated data (tags, recipes, blockstates) is vanilla-format and
loader-neutral — generate it **once** on one loader and ship it in
every loader's artifact, rather than running per-loader datagen.

The composition model makes this a three-piece recipe:

1. **Pick the host era** — the loader with the strongest datagen
   support (fabric-api's datagen is the most ergonomic) — and declare
   datagen on that era env as usual. The aux env compiles against the
   era's classpath, and compose-edge transitivity means it sees the
   shared root's content automatically.

2. **Redirect the generated output into the shared root's resources.**
   `datagen()` adds `src/<hostEra>/generated` to the *host era's*
   resources — which would ship the data only in that era's jar. Add
   the same directory to the shared root's resources instead, so
   composition carries it into **every** member's artifact:

=== "Kotlin `build.gradle.kts`"
    ```kotlin
    unimined {
        minecraft {
            sourceSet("main")            // shared root — no loader
            sourceSet("fabric1201") {
                version = "1.20.1"
                fabric("0.16.0")
                compose("main")
                datagen()                // env fabric1201Data, aux of fabric1201
            }
            sourceSet("neoforge1211") {
                version = "1.21.1"
                loader("neoforge", "21.1.0")
                compose("main")
            }
        }
    }

    // generated data ships in every era jar, not just fabric's —
    // composition carries main's resources to all members
    sourceSets["main"].resources.srcDir("src/fabric1201/generated")
    ```

=== "Groovy `build.gradle`"
    ```groovy
    unimined {
        minecraft {
            sourceSet("main")
            sourceSet("fabric1201") {
                version.set("1.20.1")
                fabric("0.16.0")
                compose("main")
                datagen()
            }
            sourceSet("neoforge1211") {
                version.set("1.21.1")
                loader("neoforge", "21.1.0")
                compose("main")
            }
        }
    }

    sourceSets["main"].resources.srcDir("src/fabric1201/generated")
    ```

3. **Regenerate explicitly** — `./gradlew runFabric1201Data` writes
   into `src/fabric1201/generated` (the loom src-tree convention:
   generated output is meant to be committed and iterated, so ordinary
   builds need no task dependency on the datagen run).

### Notes

- **Don't declare datagen on more than one era** — two datagen envs
  writing the same logical data produce diverging or duplicated
  output. One host, one truth.
- The mod's datagen entrypoint lives in the host era's datagen
  sourceSet (`src/fabric1201Data/`) — declare the loader entrypoint
  key (e.g. `fabric-datagen` in the era's `fabric.mod.json`) as usual.
- Loader-specific data is the exception to share-everything: if a
  loader needs its own variant files (e.g. forge-only tag types),
  keep those in that era's own resources, not the shared root.
- There is deliberately no direct compose edge from the datagen env
  into the shared root: generated data is runtime-written files, not
  compiled output — the resources channel, not composition, is what
  distributes it.
