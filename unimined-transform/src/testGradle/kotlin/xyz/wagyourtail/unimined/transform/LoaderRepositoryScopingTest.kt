package xyz.wagyourtail.unimined.transform

import org.gradle.api.Project
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptorSource
import xyz.wagyourtail.unimined.transform.loader.LoaderRepo
import java.net.URI
import java.nio.file.Path

/** ServiceLoader fixtures for [LoaderRepositoryScopingTest]. */
class LoaderRepositoryScopingDescriptors : LoaderDescriptorSource {
    override fun descriptors(): List<LoaderDescriptor> = listOf(
        LoaderDescriptor(
            id = "repo-alpha",
            family = "repo-test",
            repos = listOf(LoaderRepo.Maven("https://alpha.example.invalid/")),
            loaderCoords = { _, v -> "example.alpha:loader:$v" },
            prodNamespace = "official"
        ),
        LoaderDescriptor(
            id = "repo-beta",
            family = "repo-test",
            repos = listOf(LoaderRepo.Maven("https://beta.example.invalid/")),
            loaderCoords = { _, v -> "example.beta:loader:$v" },
            prodNamespace = "official"
        ),
        LoaderDescriptor(
            id = "repo-alpha-twin",
            family = "repo-test",
            repos = listOf(LoaderRepo.Maven("https://alpha.example.invalid/")),
            loaderCoords = { _, v -> "example.alpha.twin:loader:$v" },
            prodNamespace = "official"
        )
    )
}

/**
 * Repository registration belongs to the core transform plugin and is
 * scoped to loaders declared after the build script runs. Family plugins
 * must not preload every loader host in their catalog.
 */
class LoaderRepositoryScopingTest {

    @TempDir
    lateinit var dir: Path

    private fun project(): Project {
        val project = ProjectBuilder.builder()
            .withProjectDir(dir.toFile())
            .build()
        project.plugins.apply("java")
        project.plugins.apply("xyz.wagyourtail.unimined.remap")
        project.plugins.apply("xyz.wagyourtail.unimined.minecraft")
        project.plugins.apply("xyz.wagyourtail.unimined.transform")
        return project
    }

    private fun evaluate(project: Project) {
        (project as ProjectInternal).evaluate()
    }

    private fun mavenUrls(project: Project): List<String> = project.repositories
        .filterIsInstance<MavenArtifactRepository>()
        .map { it.url.toString() }

    @Test
    fun `loaderless project gets no loader catalog repositories`() {
        val project = project()
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        minecraft.main.version.set("1.20.1")

        evaluate(project)

        val urls = mavenUrls(project)
        assertFalse(urls.any { it.startsWith("https://alpha.example.invalid") })
        assertFalse(urls.any { it.startsWith("https://beta.example.invalid") })
    }

    @Test
    fun `only selected loader repository registers after user repositories`() {
        val project = project()
        project.repositories.maven { it.url = URI.create("https://user.example.invalid/") }
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        minecraft.main.version.set("1.20.1")
        minecraft.main.loader("repo-alpha", "1.0")

        evaluate(project)

        val urls = mavenUrls(project)
        val userIndex = urls.indexOf("https://user.example.invalid/")
        val alphaIndex = urls.indexOfFirst {
            it.startsWith("https://alpha.example.invalid")
        }
        assertTrue(userIndex >= 0, "user repository missing: $urls")
        assertTrue(alphaIndex >= 0, "selected loader repository missing: $urls")
        assertTrue(
            userIndex < alphaIndex,
            "loader repository must register after build-script repositories: $urls"
        )
        assertFalse(urls.any { it.startsWith("https://beta.example.invalid") })
    }

    @Test
    fun `secondary loaders register and shared repositories deduplicate`() {
        val project = project()
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        minecraft.main.version.set("1.20.1")
        minecraft.main.loader("repo-alpha", "1.0")
        minecraft.main.loader("repo-beta", "1.0")
        minecraft.main.loader("repo-alpha-twin", "1.0")

        evaluate(project)

        val urls = mavenUrls(project)
        assertTrue(urls.any { it.startsWith("https://beta.example.invalid") })
        assertEquals(
            1,
            urls.count { it.startsWith("https://alpha.example.invalid") }
        )
    }
}
