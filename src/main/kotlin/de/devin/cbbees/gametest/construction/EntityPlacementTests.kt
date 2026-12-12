package de.devin.cbbees.gametest.construction

import com.simibubi.create.AllItems
import com.simibubi.create.content.contraptions.glue.SuperGlueEntity
import de.devin.cbbees.content.domain.action.BeeActionSerializer
import de.devin.cbbees.content.domain.action.impl.PlaceEntityAction
import de.devin.cbbees.content.upgrades.BeeContext
import de.devin.cbbees.gametest.dsl.StubWorker
import de.devin.cbbees.gametest.dsl.unitTest
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks

/** Schematic entities like Super Glue, placed by bees once the blocks are built (#110). */
object EntityPlacementTests {

    private const val TEMPLATE = "cbbees:gametest/empty3x3"

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun superGlue_isPlacedOnceAndWearsTheGlue(helper: GameTestHelper) = helper.unitTest {
        val level = helper.level
        val from = helper.absolutePos(BlockPos(0, 1, 1))
        val to = helper.absolutePos(BlockPos(1, 1, 1))
        listOf(from, to).forEach { level.setBlockAndUpdate(it, Blocks.STONE.defaultBlockState()) }

        val glue = SuperGlueEntity(level, SuperGlueEntity.span(from, to))
        val placeGlue = PlaceEntityAction.of(glue, emptyList(), listOf(AllItems.SUPER_GLUE.get()))
            ?: throw GameTestAssertException("glue can be saved")
        val action = BeeActionSerializer.load(BeeActionSerializer.save(placeGlue, level.registryAccess()), level.registryAccess())
            as? PlaceEntityAction ?: throw GameTestAssertException("the action survives a save and load")

        val worker = StubWorker(level, listOf(ItemStack(AllItems.SUPER_GLUE.get())))
        assertTrue(action.execute(level, worker, BeeContext()), "glue is placed")
        assertTrue(SuperGlueEntity.isGlued(level, from, Direction.EAST, null), "the blocks are glued")
        val carried = worker.getInventoryContents().singleOrNull()
        assertTrue(carried != null && carried.`is`(AllItems.SUPER_GLUE.get()), "the bee keeps the glue to bring it back")
        assertEquals(1, carried?.damageValue, "the glue lost one use")

        assertTrue(action.execute(level, StubWorker(level, emptyList()), BeeContext()), "a second run is a no-op")
        val glues = level.getEntitiesOfClass(SuperGlueEntity::class.java, SuperGlueEntity.span(from, to).inflate(1.0))
        assertEquals(1, glues.size, "glue isn't duplicated")
    }

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun superGlue_onItsLastUseBreaks(helper: GameTestHelper) = helper.unitTest {
        val level = helper.level
        val from = helper.absolutePos(BlockPos(0, 1, 1))
        val to = helper.absolutePos(BlockPos(1, 1, 1))
        listOf(from, to).forEach { level.setBlockAndUpdate(it, Blocks.STONE.defaultBlockState()) }

        val glue = SuperGlueEntity(level, SuperGlueEntity.span(from, to))
        val action = PlaceEntityAction.of(glue, emptyList(), listOf(AllItems.SUPER_GLUE.get()))
            ?: throw GameTestAssertException("glue can be saved")
        val worn = ItemStack(AllItems.SUPER_GLUE.get()).apply { damageValue = maxDamage - 1 }
        val worker = StubWorker(level, listOf(worn))

        assertTrue(action.execute(level, worker, BeeContext()), "a worn glue still works")
        assertTrue(worker.isInventoryEmpty(), "the glue broke on its last use")
        assertTrue(SuperGlueEntity.isGlued(level, from, Direction.EAST, null), "the blocks are glued")
    }
}
