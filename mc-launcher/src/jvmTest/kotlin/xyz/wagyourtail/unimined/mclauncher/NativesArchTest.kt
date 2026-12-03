package xyz.wagyourtail.unimined.mclauncher

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Arch-aware natives classifier selection — lwjgl3's `<base>-arm64`/
 *  `-arm32`/`-x86` variants win when the host arch matches AND the doc
 *  declares them in `downloads.classifiers`; x64 and undeclared hosts
 *  fall back to the natives-map base classifier. */
class NativesArchTest {

    private fun lib(classifiers: Set<String>): VersionData.Library =
        VersionData.Library(
            name = "org.lwjgl:lwjgl:3.3.3",
            natives = mapOf(
                "linux" to "natives-linux",
                "osx" to "natives-macos",
                "windows" to "natives-windows",
            ),
            downloads = VersionData.Library.Downloads(
                classifiers = classifiers.associateWith {
                    VersionData.AssetRef()
                }
            )
        )

    private val fullMatrix = setOf(
        "natives-linux", "natives-macos", "natives-windows",
        "natives-linux-arm64", "natives-linux-arm32",
        "natives-windows-x86", "natives-windows-arm64",
        "natives-macos-arm64",
    )

    @Test
    fun `x64 host takes the base classifier`() {
        val l = lib(fullMatrix)
        assertEquals("natives-linux",
            l.nativeClassifier(OperatingSystem.LINUX, "amd64"))
        assertEquals("natives-linux",
            l.nativeClassifier(OperatingSystem.LINUX, "x86_64"))
    }

    @Test
    fun `arm64 host prefers the declared arm64 variant`() {
        val l = lib(fullMatrix)
        assertEquals("natives-linux-arm64",
            l.nativeClassifier(OperatingSystem.LINUX, "aarch64"))
        assertEquals("natives-macos-arm64",
            l.nativeClassifier(OperatingSystem.OSX, "aarch64"))
        assertEquals("natives-windows-arm64",
            l.nativeClassifier(OperatingSystem.WINDOWS, "aarch64"))
    }

    @Test
    fun `windows x86 32-bit prefers the x86 variant`() {
        val l = lib(fullMatrix)
        assertEquals("natives-windows-x86",
            l.nativeClassifier(OperatingSystem.WINDOWS, "x86"))
    }

    @Test
    fun `linux x86 32-bit has no variant — base classifier`() {
        // lwjgl3 publishes no natives-linux-x86 — 32-bit linux hosts
        // must not invent one
        val l = lib(fullMatrix)
        assertEquals("natives-linux",
            l.nativeClassifier(OperatingSystem.LINUX, "i686"))
    }

    @Test
    fun `undeclared variant falls back to base`() {
        // doc declares only the x64 set — arm host gets the base
        // (wrong natives but nothing better exists; matches pre-arch
        // behavior exactly)
        val l = lib(setOf("natives-linux", "natives-macos", "natives-windows"))
        assertEquals("natives-linux",
            l.nativeClassifier(OperatingSystem.LINUX, "aarch64"))
    }

    @Test
    fun `no natives entry yields null regardless of arch`() {
        val l = VersionData.Library(name = "com.example:x:1")
        assertEquals(null, l.nativeClassifier(OperatingSystem.LINUX, "aarch64"))
    }
}
