# Era Merge Packaging

`mergedEraJar` and `chimeraJar` package several environment production jars
into one distribution artifact. Both use the same merge machinery:

- `mergedEraJar` is for one loader across several Minecraft versions;
- `chimeraJar` is for several loaders/eras in one artifact.

Era selection defaults to bound, versioned, non-auxiliary environments with
`defaultRemapJar` enabled. Inert shared environments such as versionless
`main` are not themselves eras. Calling `eras(...)` replaces the automatic set
exactly and preserves the supplied merge order.

=== "Kotlin"

    ```kotlin title="build.gradle.kts"
    unimined {
        packaging {
            chimeraJar {
                // Optional; omit to use automatic output-environment selection.
                eras("fabric112", "fabric471", "bta", "forge147")

                era("bta") {
                    partition.set("flatten") // override the fabric-family default
                }

                nested {
                    id.set("example-inner")
                    parent.set("example")
                    nestedEntry("META-INF/example-stub.jar")
                    manifest {
                        attribute("Calamus-Generation", "2")
                    }
                }

                manifest {
                    attribute("MixinConfigs", "example.mixins.json")
                    attribute("FMLCorePluginContainsFMLMod", true)
                }
            }
        }
    }
    ```

=== "Groovy"

    ```groovy title="build.gradle"
    unimined {
        packaging {
            chimeraJar {
                eras('fabric112', 'fabric471', 'bta', 'forge147')

                era('bta') {
                    partition.set('flatten')
                }

                nested {
                    id.set('example-inner')
                    parent.set('example')
                    nestedEntry('META-INF/example-stub.jar')
                    manifest {
                        attribute('Calamus-Generation', '2')
                    }
                }

                manifest {
                    attribute('MixinConfigs', 'example.mixins.json')
                    attribute('FMLCorePluginContainsFMLMod', true)
                }
            }
        }
    }
    ```

`mergedEraJar` uses the same settings and produces the `-merged` classifier;
`chimeraJar` produces `-chimera`. Configuring either verb attaches that task
to `assemble`.

Assemblies live in the packaging layer: declaring a verb inside
`packaging { }` registers its task, and production runs read that
declaration — a composed environment runs the chimera only when it was
declared (see [run configs](run-configs.md#production-mod-artifacts)).
The legacy `mod { }` verbs are deprecated delegates to the same model.

## Compression

Packaging compression covers pure size operations — entry storage
methods and JSON whitespace minification. Class-file rewriting
(annotation/metadata stripping) is deliberately out of scope: it is a
semantic bytecode transformation, not compression.

Options cascade from the `packaging { }` level to everything the layer
produces — merge assemblies inherit and refine rather than replace (opt
out with `inheritCompression = false`), and per-environment production
jars (`remap<Env>Jar`) rewrite with the project-wide resolution in a
post-pipeline pass. A single environment refines its own artifacts with
`environment.compression.set(...)`; plain deflate is the default and
skips the rewrite pass entirely. Era-jar rewriting applies the outer
scope to every entry — embedded nested jars are opaque entries, not
recursed into. `nestedEntries` is a recursive
scope applying the same DSL inside nested jars — the size-optimal
arrangement stores nested internals uncompressed so the outer pass
compresses them exactly once:

=== "Kotlin"

    ```kotlin title="build.gradle.kts"
    unimined {
        packaging {
            compression {
                jsonMinify()          // strict-json entries, whitespace-only
                nestedEntries {
                    deflate("store")  // nested internals STORED
                }
            }
        }
    }
    ```

=== "Groovy"

    ```groovy title="build.gradle"
    unimined {
        packaging {
            compression {
                jsonMinify()
                nestedEntries {
                    deflate('store')
                }
            }
        }
    }
    ```

The storage vocabulary is `"deflate"` (default), `"insane"` (maximum
standard deflate, level 9 — pure size, same zip format; zopfli-grade
recompression is deliberately external taste), and `"store"`. JSON
entries that do not parse as strict JSON (json5 dialects, comments)
always copy verbatim. `nestedEntries` is a no-op on artifacts without
nested jars.

## Merge layout

When `mainFirst` is enabled (the default), output inherited through
`combineWith` is written first as raw source-set output. Era production
artifacts then follow in era order. Duplicate jar-relative paths are
first-wins. This deliberately tolerates era jars built while `combineWith`
still uses shadow-style embedding: the embedded shared copy is deduplicated,
while overlap diagnostics point at inputs that have not yet moved to era-only
packaging.

Fabric-family eras are nested by default because their loader metadata
declares FMJ-style nested-jar discovery. Other loaders flatten into the outer
jar. Override a single era explicitly:

=== "Kotlin"

    ```kotlin
    era("quilt112") { partition.set("flatten") }
    era("forge147") { partition.set("nest") }
    ```

=== "Groovy"

    ```groovy
    era('quilt112') { partition.set('flatten') }
    era('forge147') { partition.set('nest') }
    ```

Valid values are `"nest"` and `"flatten"`.

Nested content is merged into one inner jar, written by default at
`META-INF/jars/<project-name>-nested.jar` inside the outer artifact (override
with `nested.path`). The helper emits a minimal shell `fabric.mod.json` in the
inner jar unless `nested.emitDescriptor` is false:

- `schemaVersion = 1`
- `id`, `version`, and ModMenu parent metadata
- `jars[]` object entries for every `nestedEntry(...)`/`nestedJar(...)` path

When no flatten/shared input carries an outer `fabric.mod.json` at all
— the all-nested partition, e.g. a fabric-only chimera — the merge
emits a minimal shell descriptor itself: identity from the nested
parent linkage (or the nested id minus any `-inner` suffix) plus the
`jars[]` reference to the nested jar. Entrypoints deliberately stay in
the nested per-era descriptors — they are era-specific, and a union
would dispatch wrong-era classes.

`nestedEntry(path)` only records a metadata entry. `nestedJar(path, source)`
records the entry and physically embeds `source` at that path. `source` uses
normal Gradle file semantics, so it may be a file, configuration, or task
output provider.

When nested content is present, the outer `fabric.mod.json` is patched in
passing so fabric-loader can discover the inner jar: the merge appends
`{file: <nested path>}` to its `jars[]` unless an entry already references
it, preserving hand-authored entries. The patch requires strictly parseable
JSON — a descriptor carrying comments or json5 syntax copies verbatim and
the linkage is the author's responsibility.

## Overlap validation

`overlapValidation` is stringly typed:

- `"warn"` (default): log the first duplicate owner and the discarded input;
- `"strict"`: fail before writing an output jar;
- `"off"`: first-wins without diagnostics.

Generated shell metadata and explicitly supplied additional nested jars are
authoritative and therefore do not count as accidental overlap. Duplicate
manifest attributes are also first-wins. User-specified manifest attributes
are written last and always override input attributes.

=== "Kotlin"

    ```kotlin
    overlapValidation.set("strict")
    mainFirst.set(false) // opt out of prepending combineWith output
    ```

=== "Groovy"

    ```groovy
    overlapValidation.set('strict')
    mainFirst.set(false) // opt out of prepending combineWith output
    ```

## Manual or unusual era artifacts

The default artifact for an environment is `remap<Env>Jar`, or the plain env
jar for identity-remap environments. A manual artifact can replace that, and
a jar-backed name can even participate without a bound environment:

=== "Kotlin"

    ```kotlin
    eras("special")
    era("special") {
        jar.set(layout.buildDirectory.file("custom/special.jar"))
        loader.set("fabric") // used for the default nest/flatten decision
    }
    ```

=== "Groovy"

    ```groovy
    eras('special')
    era('special') {
        jar.set(layout.buildDirectory.file('custom/special.jar'))
        loader.set('fabric') // used for the default nest/flatten decision
    }
    ```

Keep loader-specific requirements in mind: jarjar metadata generation for
modern Forge, per-era loader descriptor generation, version-range activation
metadata, and automatic divergence/conflict resolution are intentionally not
part of this v1 helper.
