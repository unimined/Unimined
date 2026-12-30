# Loaders

Each environment declares its loaders inside the env block — a named
verb like `fabric("0.16.0")`, or the generic
`loader("<name>", "<version>")` for ids without a verb (products,
custom descriptors). Multi-loader projects either use one env per
loader or repeat declarations on a single merged env where the extra
loaders are compile-only secondaries
([merged multi-loader](multi-project.md#merged-several-loaders-on-one-environment)):

=== "Kotlin `build.gradle.kts`"
    ```kotlin
    unimined {
        minecraft {
            version = "1.20.1"
            fabric("0.16.0")

            sourceSet("forge") {
                version = "1.20.1"
                forge("47.2.0")
            }
        }
    }
    ```

=== "Groovy `build.gradle`"
    ```groovy
    unimined {
        minecraft {
            version.set("1.20.1")
            fabric("0.16.0")

            sourceSet("forge") {
                version.set("1.20.1")
                forge("47.2.0")
            }
        }
    }
    ```

Loader names resolve through the loader registry:

--8<-- "generated/tables/loaders.md"

Each verb below is exactly `loader("<id>", "<version>")` — aliases are
accepted spellings that map to the same descriptor:

| Verb | Loader id | Aliases |
|---|---|---|
| `fabric(v)` | `fabric` | |
| `quilt(v)` | `quilt` | |
| `forge(v)` | `forge` | `minecraftForge` |
| `lexforge(v)` | `lexforge` | |
| `neoforge(v)` | `neoforge` | `neoForge`, `neoForged` |
| `cleanroom(v)` | `cleanroom` | |
| `legacyfabric(v)` | `legacyfabric` | `legacyFabric` |
| `babric(v)` | `babric` | |
| `ornithe(v)` | `ornithe` | `ornitheFabric` |
| `jarmod(v)` | `jarmod` | `jarMod` |
| `fg1(v)` | `fg1` | |
| `foxloader(v)`, `foxloader()` | `foxloader` | `foxLoader` |
| `liteloader(v)` | `liteloader` | |
| `rift(v)` | `rift` | |
| `nil(v)` | `nil` | |
| `spigot(v)` | `spigot` | |
| `paper(v)` | `paper` | |
| `craftbukkit(v)` | `craftbukkit` | `craftBukkit`, `bukkit` |

- **Spec-config form** — `fabric("0.16.0") { spec -> nestedJars { } }`
  declares the loader and configures the env's transform spec in one
  place (the Kotlin `Action` overload lives in
  `xyz.wagyourtail.unimined.transform`; Groovy's closure twin is a
  member — see [Remap pipeline](remap-pipeline.md)).
- **Version-omitting** — `foxloader()` resolves the newest release
  pairing with the dist; every other verb requires a version
  (`loader("id")` likewise).
- **Forge is era-aware** — `forge(…)` emits FG1-era wiring
  on ≤1.7.10, FML-style on 1.8–1.12, and modern Forge ≥1.13
  (scripts: [1.7.10](../generated/flat-forge-170.gradle.kts),
  [1.12.2](../generated/flat-forge-112.gradle.kts),
  [1.20.1](../generated/flat-forge-modern.gradle.kts) — the `.gradle`
  siblings are the Groovy twins).
- **Cleanroom** — the 1.12.2 Forge fork
  ([script](../generated/flat-cleanroom.gradle.kts)); current
  artifacts carry a Java 25 floor. Only the userdev-era line
  (≤`0.6.13-alpha`) is supported — `0.7.x` repackaged its binpatches
  (`binpatches.zip` instead of the forge userdev shape) and fails
  installer probing.
- **Pseudo-loaders** — `jarmod` injects into the MC jar itself
  ([script](../generated/jarmod.gradle.kts)); `--jars split|merged`
  shapes the jar set ([split](../generated/jars-split.gradle.kts) /
  [merged](../generated/jars-merged.gradle.kts));
  `accessTransformer`/`accessWidener` are transform-only.
- **Products nest loaders** — `bta { loader("bta-babric", …) }`.
- **Single-arg form** — inside a *named* env, `loader("0.16.0")`
  reads the lone arg as the *version* and the env id as the loader
  name (`sourceSet("fabric") { loader("0.16.0") }`).
- **Bukkit-family dev plugins** — `craftbukkit`, `spigot`, and
  `paper` stage the dev jar into `run/<env>-<run>/plugins/` by
  default (`modDiscovery("plugins")`), so the server's own plugin
  loader discovers it exactly as production does — including
  `plugin.yml`/`paper-plugin.yml` validation and the real plugin
  classloader (required by `JavaPlugin`'s loader check on Paper).
  `modImplementation` plugin deps stage alongside and load for
  free. Opt back into classpath loading with
  `features { modDiscovery("classpath") }` — the
  ClasspathPluginLoader javaagent then scans source-set output
  dirs for `plugin.yml` instead (note: CPL cannot read
  `paper-plugin.yml`, so classpath mode only suits
  plugin.yml-era products).

Loader "api" artifacts resolve via `loaderApi` —
see [Dependencies](dependencies.md).

## Adding a loader to an existing project

The manual equivalent of `unimined-cli new --loader <name>=<ver>`:

1. **Declare the env** (a `sourceSet` env so it doesn't fight the
   existing `main` env — or on `main` for a single-loader project):

   === "Kotlin `build.gradle.kts`"
       ```kotlin
       unimined {
           minecraft {
               sourceSet("quilt") {
                   version = "1.20.1"
                   quilt("0.26.0")
               }
           }
       }
       ```

   === "Groovy `build.gradle`"
       ```groovy
       unimined {
           minecraft {
               sourceSet("quilt") {
                   version.set("1.20.1")
                   quilt("0.26.0")
               }
           }
       }
       ```

2. **Mappings** — the env's `mappings { }` chain (quilt:
   `quilt(build)` named layer — `intermediary` is contributed
   automatically; forge: `official()`/`mcp(...)`/`searge()`; see
   [Mappings](mappings.md)). Envs nested *inside* another env's
   block (and the `datagen()`/`gametest()` aux verbs) inherit the
   parent's declarations automatically — sibling envs do not;
   `combineWith("main")` is the explicit opt-in there. See
   [Multiple Source Sets & Projects](multi-project.md).

3. **Metadata** — the env's `mod { }` block emits the loader's
   descriptor (`fabric.mod.json`, `META-INF/mods.toml`,
   `mcmod.info`, …): `id`, `name`, `version`, `depends` — see
   [Mod Metadata](metadata.md).

4. **Sources** — env code lives in `src/<env>/` (created with the
   source set); shared code stays in `main` — a sibling env sees it
   only through an explicit `combineWith("main")` (or, for
   lexically-nested/aux envs, implicit parent inheritance).

5. **Runs** — `<env>Client`/`<env>Server` register automatically;
   aux flows use `datagen()`/`gametest()` (see
   [Datagen](datagen.md)/[Gametests](gametest.md)).

Generating fresh instead? `unimined-cli new mymod --loader quilt=0.26.0`
emits the same shape — `--modules` for the per-loader subproject
layout.

## Rift mixins (ModernMixins)

`rift(v)` environments ship with **ModernMixins** on the runtime
classpath by default — RiftEnthusiasts' rift mod bundling mixin
**0.8.6** + **MixinExtras 0.3.6** (`maven.modrinth:modernmixins`,
resolved from the modrinth maven, which the rift loader descriptor
ensures). At launch it strips dimdev's mixin-0.7.11/asm-6.2 jars off
the classpath and parent-loads its shaded mixin 0.8.6, so rift mods
can use modern mixin features; the stock trio stays declared because
its conflict detection keys off those jars.

Mixin config registration on rift is unimined-wired (RiftLoader
itself has no `mixins` key):

- **dev runs** — `--mixin <config>` program args register every env
  mixin config (read off `sun.java.command` by both mixin 0.7.x and
  0.8.x), and the generated `META-INF/MANIFEST.MF` in the exploded
  resources dir carries `MixinConfigs`/`TweakClass` attrs that mixin
  0.8's classpath scan picks up.
- **production jars** — the same `MixinConfigs`/`TweakClass`
  manifest attrs merge into the jar manifest, which sponge's
  container scan reads off mod jars in `mods/`.

Opt out of ModernMixins (stock mixin 0.7.11 runtime — dev configs
then register only through the `--mixin` args):

=== "Kotlin `build.gradle.kts`"

    ```kotlin
    minecraft {
        sourceSet("main") {
            rift("1.13.2")
            modernMixins(false)
        }
    }
    ```

=== "Groovy `build.gradle`"

    ```groovy
    minecraft {
        sourceSet("main") {
            rift("1.13.2")
            modernMixins(false)
        }
    }
    ```

## NilLoader mappings

`nil(v)` environments generate `META-INF/nil/mappings.json`
automatically — NilLoader's per-mod runtime remapping table. The
`scanNilMappings` task (`scan<Env>NilMappings` for named envs) runs a
tracked scan over the compiled mod classes and emits the dev→`official`
reference usage NilLoader resolves at runtime:

- **Bytecode references** — method/field/type refs, covering
  ship-named mode where the agent performs the real remap at runtime
  (inheritance-completed, so exact-owner lookups resolve through
  subclass references the way NilGradle's scan did).
- **`@Patch.Class`/`@Patch.Method` annotation strings** — mini
  transformer targets.
- **String literals** — `remapType`/`remapField`/`remapMethod` args
  and `InsnBuilder`-style owner/name/desc ldc triples (literal strings
  only — computed strings are statically unresolvable, same limitation
  as NilGradle).
- **`widen`** — members/classes needing runtime access widening.

The generated file is injected into the jar copy spec, so it rides
both the plain jar (identity/ship-named mode) and the `remapJar`
output (ship-official mode — the default, since nilmods re-obfuscate
to `official` like jarmods). Because every runtime lookup keys on
dev-namespace owners, nil envs also opt out of class-name `ldc` string
rewriting in the mod-artifacts step automatically — owner/desc
literals must stay in the compile namespace for the json lookups to
hit.

If a hand-maintained `src/main/resources/META-INF/nil/mappings.json`
exists, remove it — the generated file replaces it. Knobs on
`scanNilMappings`: `keepAllMappings` emits the full namespace-pair
tree instead of the tracked minimum (NilGradle parity), and
`extraTarget(id, bundle, targetNamespace)` adds mapping sets beyond
`"default"` while keeping the bundle/file/namespace inputs in sync.
The env wiring points `accessTruthJars` at the pristine
source-namespace Minecraft artifact automatically, so access widening
is measured before any dev-side access transform can hide required
widens.

NilLoader discovers only jar files in `nilmods/` (and `mods/`), not
exploded classpath entries. Nil environments therefore stage dev and
production mod jars into `nilmods/` rather than treating the runtime
classpath as a discovery mechanism. When a `mods { }` group names the
same logical mod (`mod.id`, or the only group when `mod.id` is unset),
that group's leaf source-set outputs are scanned and embedded into the
env jar. This is what lets shared resources such as a root-level
`*.nilmod.css` live in a common `main` source set while NilLoader still
discovers one mod jar.

Recursive shadow-mode `combineWith` output is **not** auto-scanned in
v1. Expanding those packaging providers back into scan inputs creates a
task/provider dependency cycle (`jar` depends on the scan while the scan
would depend on jar composition). Rewire `classDirs` manually when such
a layout needs mappings.

Raw source output in a `mods { }` group is assumed to be valid in the
nil environment's dev namespace — `mods { }` has no namespace-hop or
remap channel, and scanning cross-namespace output as the env
namespace would emit incorrect rows. Cross-era binary slices must be
pre-remapped by the build (for example as `modFiles`) and are not
auto-scanned in v1; rewire the scan task manually if such a slice
needs mappings. Rewire `classDirs` for other exotic layouts.
