package me.snowmii.lumina.vk

import me.snowmii.lumina.vk.VulkanAlignments
import kotlin.test.Test
import kotlin.test.assertFailsWith

class VulkanAlignmentsTest {
    @Test
    fun rejectsMisalignedRanges() {
        VulkanAlignments.requireAligned(512, 256, "AS storage")
        assertFailsWith<IllegalArgumentException> {
            VulkanAlignments.requireAligned(128, 256, "AS storage")
        }
        assertFailsWith<IllegalArgumentException> {
            VulkanAlignments.requireAligned(0, 3, "bad alignment")
        }
    }

    @Test
    fun queriedRecordEnforcesAsStorageOffset() {
        val alignments = VulkanAlignments(512, 256, 16, 8, 8)
        alignments.requireAccelerationStructureStorageOffset(512)
        assertFailsWith<IllegalArgumentException> {
            alignments.requireAccelerationStructureStorageOffset(256)
        }
    }
}
