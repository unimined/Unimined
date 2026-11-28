package xyz.wagyourtail.unimined.api.environment

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CompositionEdgeTest {

    private val ref = EnvironmentReference(":", "main")

    @Test
    fun `membership edge stitches compile and runtime with inherited sections`() {
        val edge = CompositionEdge.membership(ref)
        assertEquals(CompositionEdgeKind.MEMBERSHIP, edge.kind)
        assertTrue(edge.compile)
        assertTrue(edge.runtime)
        // implicit-parent parity: all copy sections except loader, side, provider
        assertEquals(
            EnvironmentSection.COPY_DEFAULT - EnvironmentSection.LOADER -
                EnvironmentSection.SIDE - EnvironmentSection.PROVIDER,
            edge.sections
        )
    }

    @Test
    fun `compose edge defaults to no compile sharing and no config inheritance`() {
        val edge = CompositionEdge.compose(ref)
        assertEquals(CompositionEdgeKind.COMPOSE, edge.kind)
        assertFalse(edge.compile)
        assertTrue(edge.runtime)
        assertNull(edge.sections)
    }

    @Test
    fun `compose edge carries explicit compile flag and sections`() {
        val edge = CompositionEdge.compose(
            ref, compile = true, sections = setOf(EnvironmentSection.DEPENDENCIES)
        )
        assertTrue(edge.compile)
        assertEquals(setOf(EnvironmentSection.DEPENDENCIES), edge.sections)
    }

    @Test
    fun `packaging shim is absent by default`() {
        assertNull(CompositionEdge.membership(ref).packaging)
        assertNull(CompositionEdge.compose(ref).packaging)
    }

    @Test
    fun `edges with differing kinds are not equal`() {
        val membership = CompositionEdge.membership(ref)
        val compose = CompositionEdge.compose(ref).copy(
            compile = true, sections = membership.sections
        )
        assertNotEquals(membership, compose)
    }
}
