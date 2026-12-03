# Concepts

Eight words the guides use constantly. Read this once; every other
page links back here instead of re-explaining.

## Environment

An *environment* binds a Minecraft version (plus loaders, mappings,
run configs) to a Gradle source set. Everything in Unimined hangs off
one: compile classpaths, the jars it produces, its mod metadata. A
project can have several — one per loader, one per Minecraft version,
or just the default `main` one.

## Namespaces (dev vs production)

Minecraft ships obfuscated: its real class and method names are
meaningless (`a.b.c`). Modders work against human-readable names —
but several incompatible naming schemes exist (yarn, mojmap, MCP,
each loader's intermediary). A *namespace* is one such naming scheme.

Your code compiles in the **dev namespace** — the readable one you
picked in `mappings { }`. The jar you ship must be in the
**production namespace** — the one the target loader actually uses at
runtime (intermediary for fabric, official/SRG for forge-era
versions). The remap pipeline converts between the two, which is why
`build` produces a production jar from dev-namespace sources without
you thinking about it. On modern unobfuscated Minecraft there is only
one namespace, and the remap step disappears entirely.

## Source set env, unit, member

A *source-set env* is the simplest shape: one environment, one source
set. When a project shares code across loaders or versions, the
shared part is a **unit** root (declared with `common(...)`) and the
loader-specific parts are **member** environments stitched around it.
Members compile against the unit's output; the unit itself has no
loader or version of its own.

## Era

Minecraft's modding history isn't uniform: a 1.12.2 forge mod and a
1.20 fabric mod differ in jar layout, metadata format, launch
mechanics, and runtime shape. An *era* is one such coherent period —
Unimined knows the era rules so your build script doesn't have to.
Most single-version projects never think about eras; they matter when
one mod spans several.

## Compose edge

A *compose edge* (`compose("otherEnv")`) unions one environment's
output into another — the structural primitive behind union mods that
span versions. Edges control compile visibility, runtime inclusion,
and whether composition recurses. Distinct from `combineWith`, which
copies *configuration* between envs; compose is about *content*.

## Chimera

When a project ships one jar containing several eras or loaders, that
assembly is the *chimera*. Eras that provably don't collide merge
flat; the rest ride as nested jars with generated metadata. You don't
configure this — it's how the packaging layer keeps a multi-era jar
correct by construction.

## Dev jar / production jar

The *dev jar* is what runs in development: dev-namespace, deobfuscated
Minecraft, your classes as compiled. The *production jar* is what
`build` emits: remapped to the production namespace, metadata merged,
nested dependencies embedded. `runProdClient` exists to test the
latter — the artifact users will actually run.

## Loader

The mod loader (fabric, forge, neoforge, quilt, liteloader, …) — the
runtime that discovers and launches your mod. In Unimined the loader
is a property of the environment, not of the project, which is what
makes multi-loader shapes natural.
