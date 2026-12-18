package xyz.wagyourtail.unimined.transform.jarmod

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.wagyourtail.unimined.transform.loader.LoaderRegistry
import xyz.wagyourtail.unimined.transform.loader.LoaderRepo

/** Repository-shape regression tests for jarmod-family loader rows. */
class JarModLoaderDescriptorsTest {

    @Test
    fun `artifact-only liteloader feed only serves the liteloader module`() {
        val repos = LoaderRegistry.resolveBuiltin("liteloader")!!.repos
        val versionsFeed = repos.filterIsInstance<LoaderRepo.Maven>()
            .single { it.url == "https://dl.liteloader.com/versions/" }

        assertEquals(LoaderRepo.MetadataMode.ARTIFACT_ONLY, versionsFeed.metadata)
        assertEquals(setOf("com.mumfrey" to "liteloader"), versionsFeed.includeModules)
    }

    @Test
    fun `jarmod-family loader repositories declare content boundaries`() {
        val descriptors = listOf("jarmod", "fg1", "liteloader", "rift", "nil")
            .map { LoaderRegistry.resolveBuiltin(it)!! }
        descriptors.forEach { descriptor ->
            descriptor.repos.forEach { repo ->
                when (repo) {
                    is LoaderRepo.Maven -> assertTrue(
                        repo.includeGroups.isNotEmpty() || repo.includeGroupRegex != null ||
                                repo.includeModules.isNotEmpty(),
                        "${descriptor.id} repo ${repo.url} can answer arbitrary groups"
                    )
                    is LoaderRepo.Ivy -> assertTrue(
                        repo.includeModules.isNotEmpty(),
                        "${descriptor.id} ivy feed ${repo.url} can answer arbitrary modules"
                    )
                }
            }
        }
    }
}
