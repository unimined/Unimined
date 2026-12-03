import xyz.wagyourtail.unimined.api.spec.Side

plugins {
    java
    id("xyz.wagyourtail.unimined")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
}

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/")
}

// the optional module: a compile-independent binary slice — compiled
// against java only, unioned into both eras at runtime through explicit
// compose edges. Distilled stand-in for real-world optional modules
// (Omnilook's era-shared integrations) — proves compose-edge wiring,
// compile-time visibility and runtime content unioning.
sourceSets {
    create("optional")
}

unimined {
    minecraft {
        // main is the union mod's shared, loader-agnostic code — no
        // net.minecraft references (those live in era slices). The pin
        // exists so environment resolution has a concrete game to wire;
        // it never launches alone. Mirrors the Omnilook2-validated shape.
        version.set("1.20.1")
        side.set(Side.CLIENT)

        // one mod unit: era members stitch around main through
        // membership; the unit owns the mod identity once
        val unit = common("main") {
            mods {
                maybeCreate("unionmod").sourceSet("main")
            }
        }

        unit.minecraft("fabric1201") {
            version.set("1.20.1")
            fabric("0.16.0")
            mappings { mojmap() }
            mods {
                maybeCreate("unionmod").sourceSet("fabric1201")
            }
            compose(project.sourceSets.named("optional").get()) {
                compile = true
            }
        }

        unit.minecraft("fabric1211") {
            version.set("1.21.1")
            fabric("0.16.0")
            mappings { mojmap() }
            mods {
                maybeCreate("unionmod").sourceSet("fabric1211")
            }
            compose(project.sourceSets.named("optional").get()) {
                compile = true
            }
        }
    }
}

// the CI gate (and the strict config-cache smoke) invokes `classes` —
// fold the era + optional compiles into that lifecycle so the one
// command verifies the whole union shape
tasks.named("classes") {
    dependsOn("compileOptionalJava", "compileFabric1201Java", "compileFabric1211Java")
}
