package de.devin.cbbees.gametest.construction

import com.simibubi.create.AllBlocks
import com.simibubi.create.AllItems
import com.simibubi.create.content.kinetics.belt.BeltBlock
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity
import com.simibubi.create.content.kinetics.belt.item.BeltConnectorItem
import de.devin.cbbees.content.domain.action.impl.PlaceBeltAction
import de.devin.cbbees.content.upgrades.BeeContext
import de.devin.cbbees.gametest.dsl.StubWorker
import de.devin.cbbees.gametest.dsl.unitTest
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.RotatedPillarBlock

object BeltPlacementTests {

    private const val TEMPLATE = "cbbees:gametest/empty3x3"

    private fun verticalChain(helper: GameTestHelper) = (0..2).map { helper.absolutePos(BlockPos(1, it, 1)) }

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun verticalBeltWithoutShafts_waitsInsteadOfCrashing(helper: GameTestHelper) = helper.unitTest {
        val level = helper.level
        val chain = verticalChain(helper)
        val beltItem = ItemStack(AllItems.BELT_CONNECTOR.get())
        val placeBelt = PlaceBeltAction(
            chain.first(), chain.last(), chain,
            chain.map { AllBlocks.BELT.defaultState },
            chain.map { BeltBlockEntity.CasingType.NONE },
            chain.map { false },
            listOf(beltItem),
        )
        val worker = StubWorker(level, placeBelt.requiredItems)

        assertFalse(placeBelt.execute(level, worker, BeeContext()), "belt waits for its shafts")
        assertTrue(chain.none { AllBlocks.BELT.has(level.getBlockState(it)) }, "no belt was placed")
        assertTrue(placeBelt.hasItems(worker), "the bee keeps its belt connector")
    }

    @GameTest(template = TEMPLATE, timeoutTicks = 20)
    @JvmStatic
    fun beltFromChain_placesItsOwnShafts(helper: GameTestHelper) = helper.unitTest {
        val level = helper.level
        val chain = verticalChain(helper)
        val shaft = AllBlocks.SHAFT.defaultState.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X)
        listOf(chain.first(), chain.last()).forEach { level.setBlockAndUpdate(it, shaft) }
        BeltConnectorItem.createBelts(level, chain.first(), chain.last())
        assertEquals(chain, BeltBlock.getBeltChain(level, chain.first()), "reference belt was built")
        val builtStates = chain.map(level::getBlockState)

        val placeBelt = PlaceBeltAction.fromChain(level, chain)
        assertEquals(2, placeBelt.requiredItems.count { it.`is`(AllBlocks.SHAFT.asItem()) }, "belt brings both end shafts")

        chain.forEach { level.setBlockAndUpdate(it, Blocks.AIR.defaultBlockState()) }
        assertTrue(placeBelt.execute(level, StubWorker(level, placeBelt.requiredItems), BeeContext()), "belt placement succeeds")

        assertEquals(chain, BeltBlock.getBeltChain(level, chain.first()), "the same chain is back")
        assertEquals(builtStates, chain.map(level::getBlockState), "segments match the original belt")
    }
}
