package de.devin.cbbees.gametest.job

import de.devin.cbbees.content.bee.flight.checkpoint.ExecuteBeeAction
import de.devin.cbbees.content.bee.server.BeeType
import de.devin.cbbees.content.bee.server.BeeWorker
import de.devin.cbbees.content.bee.server.ServerBeeData
import de.devin.cbbees.content.domain.action.BeeAction
import de.devin.cbbees.content.domain.job.BeeJob
import de.devin.cbbees.content.domain.job.JobType
import de.devin.cbbees.content.domain.task.BeeTask
import de.devin.cbbees.content.domain.task.TaskBatch
import de.devin.cbbees.content.domain.task.TaskStatus
import de.devin.cbbees.content.upgrades.BeeContext
import de.devin.cbbees.gametest.dsl.unitTest
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.Level
import java.util.UUID

/** An action that throws must not take the server down; the bee drops that task and carries on. */
object ActionFailureTests {

    private const val TEMPLATE = "cbbees:gametest/empty3x3"

    private class ThrowingAction(override val pos: BlockPos) : BeeAction {
        override fun execute(level: Level, worker: BeeWorker, context: BeeContext): Boolean =
            throw IllegalArgumentException("broken action")
    }

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun throwingAction_isSkippedInsteadOfCrashing(helper: GameTestHelper) = helper.unitTest {
        val pos = helper.absolutePos(BlockPos(1, 1, 1))
        val job = BeeJob(UUID.randomUUID(), pos, helper.level, JobType.Construction)
        val broken = BeeTask(ThrowingAction(pos), job)
        val next = BeeTask.remove(pos, job = job)
        val batch = TaskBatch(listOf(broken, next), job, pos)
        val bee = ServerBeeData(UUID.randomUUID(), BeeType.CONSTRUCTION, UUID.randomUUID())
        batch.assignToBee(bee.id, 0L)
        bee.currentTask = batch

        val finished = ExecuteBeeAction(broken.action, broken).onArrival(bee, helper.level, helper.level.gameTime)

        assertTrue(finished, "the bee moves past the broken action")
        assertEquals(TaskStatus.CANCELLED, broken.status, "the broken task is dropped")
        assertEquals(listOf(next), batch.getRemainingTasks(), "the rest of the batch still runs")
    }
}
