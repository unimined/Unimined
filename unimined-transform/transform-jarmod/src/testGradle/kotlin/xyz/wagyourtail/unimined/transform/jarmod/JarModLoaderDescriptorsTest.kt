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
    fun `dl dot liteloader dot com entries opt into insecure redirects`() {
        // the host 302s artifact requests through a plaintext-http
        // redirector; Gradle's HttpRedirectVerifier hard-fails the
        // downgrade hop unless the repo opts in — dropping the flag
        // breaks resolution of every release-era artifact (they exist
        // nowhere else)
        val repos = LoaderRegistry.resolveBuiltin("liteloader")!!.repos
        val dlEntries = repos.filter {
            when (it) {
                is LoaderRepo.Maven -> "dl.liteloader.com" in it.url
                is LoaderRepo.Ivy -> "dl.liteloader.com" in it.url
            }
        }
        assertTrue(dlEntries.size == 2, "expected versions + redist entries: $dlEntries")
        dlEntries.forEach { entry ->
            when (entry) {
                is LoaderRepo.Maven -> assertTrue(entry.insecure,
                    "${entry.url} must opt into insecure redirects")
                is LoaderRepo.Ivy -> assertTrue(entry.insecure,
                    "${entry.url} must opt into insecure redirects")
            }
        }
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
