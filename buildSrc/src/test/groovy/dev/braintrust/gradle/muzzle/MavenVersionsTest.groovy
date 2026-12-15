package dev.braintrust.gradle.muzzle

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

class MavenVersionsTest {
    @Test
    void inclusiveLowerBound() {
        assertEquals('2.0', MavenVersions.inclusiveLowerBound('[2.0,)'))
        assertEquals('2.0', MavenVersions.inclusiveLowerBound('[2.0,3.0)'))
        assertEquals('2.0', MavenVersions.inclusiveLowerBound(' [2.0, 3.0] '))
    }

    @Test
    void inclusiveLowerBoundRejectsMissingOrExclusiveBounds() {
        assertThrows(IllegalArgumentException) { MavenVersions.inclusiveLowerBound('[,]') }
        assertThrows(IllegalArgumentException) { MavenVersions.inclusiveLowerBound('[,2.0)') }
        assertThrows(IllegalArgumentException) { MavenVersions.inclusiveLowerBound('(2.0,)') }
    }
}
