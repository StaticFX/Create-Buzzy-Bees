package de.devin.cbbees.content.domain.action

import de.devin.cbbees.content.bee.server.BeeWorker
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack

/**
 * Actions that wear a tool down instead of using items up, like Super Glue on the Schematicannon.
 * The bee picks up any [tools] stack with durability left, worn or fresh, and carries it back to storage afterwards.
 */
interface ToolUsingAction {
    val tools: List<Item>

    fun hasTools(worker: BeeWorker): Boolean =
        tools.all { item -> worker.getInventoryContents().any { it.isUsableTool(item) } }

    /** Takes one use off each tool, starting with the most worn one, and drops tools that break. */
    fun useTools(worker: BeeWorker): Boolean {
        if (!hasTools(worker)) return false
        tools.forEach { item ->
            val tool = worker.getInventoryContents().filter { it.isUsableTool(item) }.minBy { it.usesLeft() }
            if (!tool.isDamageableItem) return@forEach
            tool.damageValue += 1
            if (tool.usesLeft() <= 0) worker.removeFromInventory(tool, 1)
        }
        return true
    }

    companion object {
        /** How often this stack can still be used; tools without durability never wear out. */
        fun ItemStack.usesLeft(): Int = if (isDamageableItem) maxDamage - damageValue else Int.MAX_VALUE

        fun ItemStack.isUsableTool(item: Item): Boolean = `is`(item) && usesLeft() > 0
    }
}
