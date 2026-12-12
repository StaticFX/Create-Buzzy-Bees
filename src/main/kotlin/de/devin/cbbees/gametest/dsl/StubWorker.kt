package de.devin.cbbees.gametest.dsl

import de.devin.cbbees.content.bee.server.BeeWorker
import de.devin.cbbees.content.domain.network.BeeNetwork
import de.devin.cbbees.content.upgrades.BeeContext
import net.minecraft.core.BlockPos
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.neoforged.neoforge.fluids.FluidStack
import java.util.UUID

/** A bee that carries [items] and runs actions in place, for testing actions without flight. */
class StubWorker(private val level: Level, items: List<ItemStack>) : BeeWorker {
    private val inventory = items.map { it.copy() }.toMutableList()
    override val uuid: UUID = UUID.randomUUID()
    override val networkId: UUID = UUID.randomUUID()
    override var carriedFluid: FluidStack = FluidStack.EMPTY
    override fun blockPosition(): BlockPos = BlockPos.ZERO
    override fun level() = level
    override fun addToInventory(stack: ItemStack): ItemStack = stack.also { inventory += it.copy() }.let { ItemStack.EMPTY }
    override fun removeFromInventory(stack: ItemStack, count: Int) {
        var left = count
        inventory.filter { ItemStack.isSameItem(it, stack) }.forEach { val taken = minOf(left, it.count); it.shrink(taken); left -= taken }
        inventory.removeIf { it.isEmpty }
    }
    override fun getInventoryContents(): List<ItemStack> = inventory
    override fun isInventoryFull() = false
    override fun isInventoryEmpty() = inventory.isEmpty()
    override fun consumeSpring(baseDrain: Double) = true
    override fun getBeeContext() = BeeContext()
    override fun network(): BeeNetwork? = null
    override fun getWorkerX() = 0.0
    override fun getWorkerY() = 0.0
    override fun getWorkerZ() = 0.0
}
