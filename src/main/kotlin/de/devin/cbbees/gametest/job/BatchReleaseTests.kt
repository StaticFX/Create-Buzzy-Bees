package de.devin.cbbees.gametest.job

import de.devin.cbbees.content.domain.job.BeeJob
import de.devin.cbbees.content.domain.job.JobType
import de.devin.cbbees.content.domain.task.BeeTask
import de.devin.cbbees.content.domain.task.TaskBatch
import de.devin.cbbees.content.domain.task.TaskStatus
import de.devin.cbbees.gametest.dsl.unitTest
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import java.util.UUID

/** A batch released halfway, e.g. when the server stops while a bee is out, picks up where it left off. */
object BatchReleaseTests {

    private const val TEMPLATE = "cbbees:gametest/empty3x3"

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun release_keepsFinishedTasksDone(helper: GameTestHelper) = helper.unitTest {
        val pos = helper.absolutePos(BlockPos(1, 1, 1))
        val job = BeeJob(UUID.randomUUID(), pos, helper.level, JobType.Construction)
        val first = BeeTask.remove(pos, job = job)
        val second = BeeTask.dropOff(pos, job = job)
        val batch = TaskBatch(listOf(first, second), job, pos)

        batch.assignToBee(UUID.randomUUID(), 0L)
        first.complete()
        batch.advance()
        batch.release()

        assertEquals(TaskStatus.COMPLETED, first.status, "the finished task stays done")
        assertEquals(listOf(second), batch.getRemainingTasks(), "only the drop-off is left")
        assertEquals(TaskStatus.PENDING, batch.status, "the batch waits for a bee again")
    }
}
