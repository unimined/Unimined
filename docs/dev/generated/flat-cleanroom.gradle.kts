plugins {
    java
    id("xyz.wagyourtail.unimined") version "2.0.0-SNAPSHOT"
}


repositories {
    mavenCentral()

}

unimined {
    minecraft {
        version.set(providers.gradleProperty("minecraft_version"))

        cleanroom(providers.gradleProperty("cleanroom_version").get())
        mappings {
            searge()
            mcp(providers.gradleProperty("mcp_channel").get(), providers.gradleProperty("mcp_version").get())
        }
    }

}

dependencies {
    // mods on the classpath — remapped onto your mappings
    // modImplementation("maven:coord")
    // modCompileOnly(...) / modLocalRuntime(...)
    // unimined.loaderApi("fabric", "0.92.2+1.20.1") — loader api coords
    // (also records the api modid into mod { depends } automatically)
}
