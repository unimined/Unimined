# Mod Metadata

`mod { }` inside `unimined { }` is the mod identity + runtime
metadata, emitted into the loader's descriptor (fabric.mod.json,
mods.toml, …) at build time:

=== "Kotlin `build.gradle.kts`"
    ```kotlin
    --8<-- "generated/mod-metadata.gradle.kts"
    ```

=== "Groovy `build.gradle`"
    ```groovy
    --8<-- "generated/mod-metadata.gradle"
    ```
- `id`, `name`, `version`, `description`, `authors`, `license`, `url`, `icon`
- `depend(modId, versionRange)` — metadata deps
- `loader("fabric") { }` / `fabric { }` — loader-specific sections
  (entrypoints, extra keys)
- `mixins { create("name") { } }` — generated `*.mixins.json` configs
- `fmlModType("LANGPROVIDER")` inside a forge-family `loader` section —
  stamps the jar's `FMLModType` manifest attribute (`MOD`/`LIBRARY`/
  `GAMELIBRARY`/`LANGPROVIDER`/`CUSTOM`) for jarjar-layer
  classification; unset leaves FML's own locator discovery in charge

`--metadata dsl` on the CLI emits this block instead of hardcoding
values in the loader descriptor.

### Loader documents

Each loader family gets its own document shape from the same model:

- **fabric-family** → `fabric.mod.json` (fmj): `schemaVersion`,
  top-level `id`, `custom` object, `loom:injected_interfaces`.
- **quilt** → `quilt.mod.json` (real qmj): `schema_version`,
  `quilt_loader { group, id, version, metadata { name, description,
  contributors, contact, license, icon }, entrypoints, depends[] }`,
  `minecraft.environment` (fmj's `server` value translates to
  `dedicated_server`), top-level `mixin` / `access_widener`, section
  `custom` entries emitted as top-level namespaced keys (qmj's
  extension convention), interface injections under top-level
  `quilt_loom.injected_interfaces`. `quilt_loader.group` is required
  by the loader and comes from `project.group` (`unspecified` when
  unset).
- **forge-family** → `mods.toml` / `neoforge.mods.toml` + manifest
  attributes per the table below.

## Merging with hand-written files

If a resource already contains the loader's metadata file
(e.g. `src/fabric/resources/fabric/fabric.mod.json`), the generated
document is **merged** into it rather than colliding: objects merge
recursively, arrays union and deduplicate, and generated scalar
values win. Only the merged copy ships — the source file is excluded
from `processResources`. Non-JSON collisions still fail the build.

Set the environment's `emitLoaderMetadata` flag to `false` to keep
hand-written descriptor documents wholly authoritative: no generated
`fabric.mod.json`/`mods.toml`/`mcmod.info` is emitted or merged, so
the resource ships as written. Generated mixin configs, converted
access files, and manifest attributes (`MixinConfigs`, `FMLAT`, …)
still emit — dev runs and packaged jars need those even when the
loader document itself is maintained by hand.

## Discovery

`gen<Env>ModMetadata` scans the environment's resources and
compiled classes at execution time, gated by three env flags:

- `*.mixins.json` files found in resources are referenced from the
  `mixins` array automatically (generated and hand-written configs
  union, deduplicated) — `discoverMixinConfigs`, default `true`.
- Classes implementing the loader's gametest interface are added to
  the `fabric-gametest` entrypoint; `FabricClientGameTest`
  implementors land under `fabric-client-gametest` —
  `discoverGametestEntrypoints`, default `true`.
- Entrypoint shapes (loader-specific superclass or sided interfaces) scanned
  from compiled classes, surfaced to the emitter as scan-derived entrypoints —
  `discoverEntrypoints`, default `true`. Disable for fully hand-authored
  metadata.
- Mixin classes are scanned for `@Mixin` targets × implemented
  interfaces — `interfaceInjectionScan`, default `false` (opt-in).
  Requires a declared `mod.id`: the scan's output channels (the
  `{modid}` access-doc expansion, the emitted metadata documents)
  all key on it, so with a fully hand-written metadata setup and no
  `mod { }` id the scan is skipped and the task warns — declaring
  just the id is enough, generated documents merge into hand-written
  ones. Each pair becomes an `inject-interface` rule: on loaders whose
  access doc can carry classTweaker directives (fabric ≥ `0.18.0`)
  the rules merge into the canonical `*.accesswidener` file, and on
  every loader they emit the loader's injected-interfaces metadata
  (`custom.loom:injected_interfaces` on fabric, top-level
  `quilt_loom.injected_interfaces` on quilt) for IDE/dependents.
  Rules already present in the project's own
  CT/AW files or `access { }` declarations are not re-emitted.

Interface-injection names are emitted in the dev namespace; the
production repack rebases the metadata keys to the published
namespace. Dependent projects receive the injections through the
dependency-side classTweaker extraction.

Because the scan needs compiled classes, it cannot feed the
project's own compile classpath — casts against injected interfaces
in first-party sources need a declared rule (`access {
injectInterface(...) }`), which applies to the dev artifact *and*
ships for dependents. The scan only adds dependents-facing metadata.

## Using mixins

No MixinGradle-style plugin or annotation-processor wiring is
needed — declare configs and unimined handles the rest:

- **Declare** — `mixins { create("my.mixins") { } }` generates
  `*.mixins.json` files; hand-written configs in resources are
  picked up by `discoverMixinConfigs` (default on) and unioned in.
- **Reference** — the emitted loader document points at every
  config automatically (fmj `mixins` array, `MixinConfigs` manifest
  attribute on forge-family, `mixin` key on quilt).
- **Refmaps** — mod dependencies that carry `*.mixins.json` get
  dev-namespace refmaps during dependency remap, and your own
  production repack emits the production refmap — mixin works in
  dev and prod on every loader family with no extra setup
  ([remap pipeline](remap-pipeline.md)).
- **Interface injection** — opt in with
  `interfaceInjectionScan` to derive `inject-interface` metadata
  from your `@Mixin` classes, or declare rules directly with
  `access { injectInterface(...) }` ([above](#discovery)).

## Access files

No DSL is required — an access file under the environment's
resource roots (`*.accesswidener`, `*.classtweaker`/`.ct`,
`accesstransformer.cfg`/`*_at.cfg`) is picked up automatically.
Roots under the build directory are skipped: they hold task outputs,
this environment's generated metadata included.

**Pass-through**: when the project's *only* access input is a file
already in the loader's own consumed format (a `.classtweaker` on a
CT-capable fabric loader, an `.accesswidener` on fabric-family, an AT
on forge), nothing is merged or rewritten — the file ships untouched
at its own resource path and the metadata declares *that* path. This
matters beyond tidiness: dependent mods read the declared file for
`transitive-*` classtweaker directives, which a regenerated
AW-shape canonical cannot express.

Anything genuinely needing work — multiple input files, inline
`access { }` rules mixed with files, or a foreign-format input —
converts into the loader's consumed format and merges into one
canonical file at the loader's conventional path (`{modid}.accesswidener`,
`META-INF/accesstransformer.cfg`), which the metadata then declares
(`accessWidener` field, `FMLAT` manifest attribute). Consumed source
files are excluded from the jar so only the canonical copy ships.
`classTweaker`
documents merge their AW-compatible directives and keep CT-only
directives (`inject-interface`, `extend-enum`) when the loader
version can parse them — fabric ≥ `0.18.0` reads CT content through
the `accessWidener` file — otherwise those directives drop with a
warning.

The declaration is machinery-owned even for hand-written metadata:
a project carrying its own `fabric.mod.json` never writes an
`accessWidener` field by hand — the task reads the mod id back out
of the hand-written descriptor (which also feeds `{modid}`
expansion) and merges the reference in. The namespace header on a
converted file tracks the env's runtime namespace; on unobfuscated
versions (no separate production mappings exist) the source file's
own namespace label passes through unchanged.

The emitted format is always the env loader's consumed one —
conversion is bidirectional, so a modern AT input on an FG1-era env
re-emits as legacy `*_at.cfg` rows, a legacy file on modern forge
emits modern `at` rows, and either emits AW/CT on fabric-family.

Two naming controls exist where the loader's metadata declares the
path: the merged canonical doc's jar path is overridable via
`access { fileName = "…" }` / `accessFileName` (`{modid}` expands),
and individual files carry their own shipped path via
`accessFile(path) { output = "…" }` or `access { from(path) {
output = "…" } }` — `declare=false` applies a file to the dev
artifact without shipping it, and `format` forces the source
interpretation (`"aw"`/`"at"`/`"legacy_at"`, plus long names;
classTweaker is detected by header only). On loaders with no
access-file convention the canonical-name override is ignored
(warn-only).

## Manifest attributes

Manifest-attribute loaders emit a manifest body merged into the env
jar via `jar.manifest.from(...)`. The same body also lands in
generated resources (`META-INF/MANIFEST.MF`) so **dev runs see it** —
FML (modern `SecureJar` and legacy `CoreModManager` alike) parses
manifests inside classpath *directories*, which is how exploded dev
mods carry `FMLModType`/`MixinConfigs`/`FMLAT`. The file copy is
excluded from the packed jar; the attrs ride the real manifest. The
dev-resource copy is stamped
`Automatic-Module-Name: unimined.dev.<env>` when the manifest does not
already declare one — forge's exploded `MOD_CLASSES` unions otherwise
can derive an empty, invalid JPMS module name depending on member
order.

Environment-fact attributes (`Fabric-Mapping-Namespace`,
`MixinConfigs`, `FMLAT`, loader-version stamps, …) describe the
environment, not your mod's identity, so they emit **even when
`mod { }` is unconfigured** — a hand-written metadata file stays
authoritative for the descriptor documents, but the manifest attrs
still reach the jar and the dev classpath.

Era-correct emission per forge-family loader:

| Loader / MC | Mixin configs | Access transformers |
|---|---|---|
| `forge`/`lexforge` (all) | `MixinConfigs` manifest attr — `mods.toml` has no `[[mixins]]` table | `META-INF/accesstransformer.cfg` auto-detected |
| `neoforge` ≥ 20.3 | `[[mixins]]` in `neoforge.mods.toml` (better errors) | same |
| `neoforge` < 20.3 | `MixinConfigs` manifest attr | same |
| `cleanroom` / legacy ≤1.12.2 | `MixinConfigs` manifest attr | canonical cfg auto-detected; non-canonical outputs additionally listed under `FMLAT` |

On LaunchWrapper-era forge-family loaders (≤1.12.2), `MixinConfigs` is
paired with the `TweakClass` manifest attribute — LaunchWrapper only
registers mixin containers whose manifest names the mixin tweaker.
Tweaker-carrying jars on this era also emit `ForceLoadAsMod`: the
tweaker load pulls the jar onto the launch classpath, where FML's
mods-folder scan would otherwise skip it as a "known library" and the
mod would never construct. The FG2-era jar-level identity attributes
(`ModId`, `ModName`, `ModVersion`, `ModDesc`) emit alongside from the
`mod {}` model — the era's coremod-mod hybrid convention.

FoxLoader is likewise manifest-based, but its attribute family changed
with ReIndev 2.9's loader rewrite. For FoxLoader 1.x (ReIndev < 2.9),
the loader-neutral `main` entrypoint kind emits `CommonMod`, while
`client`/`server` kinds emit `ClientMod`/`ServerMod`; the first mixin
config emits the sided attribute matching the environment side
(`ClientMixin`/`ServerMixin`, `CommonMixin` for merged — the loader
reads all three). For FoxLoader 2.x, `main` emits `ModMain` and the
mixin config emits `ModMixin`. `ModId` and the descriptive attributes
are common to both eras. Entrypoints also derive from the compiled-class
scan when the `mod { }` model declares none: classes extending
FoxLoader's `com.fox2code.foxloader.loader.Mod` base are entrypoints,
and implementing the loader's `ClientMod`/`ServerMod` marker interfaces
assigns the sided attribute — declared entrypoints always win over
scanned ones. Hand-written `*.mixins.json` configs discovered in
resources are referenced alongside generated ones. Dev runs stage the built env jar in
`mods/`, so no `foxloader.inject-mod` argument is needed (passing both
would double-register the same mod); FoxLoader 1.x dev runs do receive
`-Dfoxloader.dev-mode=true` because the conversion pipeline pre-patches
the Minecraft artifact at build time.

Loader-contributed extras merge verbatim: `environment.manifestAttributes`
(env channel — e.g. `manifestAttributes["FMLModType"] = "LANGPROVIDER"`
or ornithe's `Calamus-Generation`) plus emitter attrs
(`Fabric-Loader-Version`, …). A hand-written
`src/.../META-INF/MANIFEST.MF` folds its attributes into the generated
manifest — generated values win on conflict — rather than colliding.

## Datagen and gametest envs

`datagen()` / `gametest()` inside an environment declare auxiliary
source sets (`<env>Data`, `<env>Gametest`). They inherit the parent's
version/mappings and see its classes on their classpath, but emit **no**
metadata of their own — the parent's descriptor references their
classes (entrypoints, generated data). A second same-id metadata file
would collide on the classpath, so `gen<Env>ModMetadata` no-ops
for aux envs.

Server gametests run through the loader's JUnit artifact
(`fabric-loader-junit`) wired onto `testImplementation` by
`gametest()`. Client gametests additionally arm the env's automatic
`<env>Client` run with the loader's client-gametest JVM args (fabric:
`-Dfabric.client.gametest -Dfabric.client.gametest.modid=<project>`),
so `runFabricGametestClient` boots the client into the test thread
and exits — no manual run-config tweaks needed.
