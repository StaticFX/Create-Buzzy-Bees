package de.devin.cbbees.content.domain

import de.devin.cbbees.compat.sable.worldDistanceSqr
import de.devin.cbbees.content.domain.action.ItemConsumingAction
import de.devin.cbbees.content.domain.action.ToolUsingAction
import de.devin.cbbees.content.domain.action.impl.DropOffItemsAction
import de.devin.cbbees.content.domain.action.impl.PlaceFluidAction
import de.devin.cbbees.content.domain.beehive.BeeHive
import de.devin.cbbees.content.domain.network.BeeNetwork
import de.devin.cbbees.content.domain.task.TaskBatch
import net.minecraft.core.BlockPos
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import kotlin.math.sqrt

/**
 * Estimates how far a bee of a given hive flies for a batch, planned the way
 * [de.devin.cbbees.content.bee.flight.FlightPlanComputer] plans it: out of the hive, to the port with the items,
 * through the tasks, to the drop-off if there is one, and home again.
 *
 * The dispatcher uses it to give each batch to the hive with the shortest trip, so a hive next to the build
 * doesn't win when its bees would first fly to a port far away. Everything that doesn't depend on the hive is
 * worked out once per batch, so comparing many hives stays cheap.
 */
class TripEstimator(private val network: BeeNetwork, private val level: Level) {

    /** The parts of a trip that are the same whichever hive flies it. */
    private class Route(
        /** Where the bee may pick up the items: the planner takes the best priority, then the shortest detour. */
        val gathers: List<BlockPos>,
        /** Every stop after gathering, in order. */
        val stops: List<BlockPos>,
        val stopsLength: Double,
    )

    private val routes = HashMap<TaskBatch, Route>()

    /** Estimated flight distance in blocks for a bee of [hive] doing [batch]. */
    fun distance(hive: BeeHive, batch: TaskBatch): Double {
        val route = routes.getOrPut(batch) { route(batch) }
        val home = hive.approachPos()
        val first = route.stops.first()
        val outbound = route.gathers.minOfOrNull { distance(home, it) + distance(it, first) } ?: distance(home, first)
        return outbound + route.stopsLength + distance(route.stops.last(), home)
    }

    private fun route(batch: TaskBatch): Route {
        val tasks = batch.getRemainingTasks().ifEmpty { batch.tasks }
        val fluidDock = tasks.firstNotNullOfOrNull { it.action as? PlaceFluidAction }
            ?.let { network.findFluidProvider(it.fluid)?.gatherPos() }
        // The drop-off closest to where the bee is when it gets there, as the planner picks it
        val stops = mutableListOf<BlockPos>()
        fluidDock?.let(stops::add)
        tasks.forEach { task ->
            stops += if (task.action is DropOffItemsAction) {
                network.findDropOff(ItemStack.EMPTY, near = stops.lastOrNull() ?: task.targetPos)?.pos?.above() ?: task.targetPos
            } else task.targetPos
        }
        return Route(gathers(batch), stops, stops.zipWithNext().sumOf { (a, b) -> distance(a, b) })
    }

    /** Pickup spots of the ports the planner would choose from for the batch's first item. */
    private fun gathers(batch: TaskBatch): List<BlockPos> {
        val actions = batch.getRemainingTasks().map { it.action }
        val item = actions.firstNotNullOfOrNull { (it as? ItemConsumingAction)?.requiredItems?.firstOrNull() }
            ?: actions.firstNotNullOfOrNull { (it as? ToolUsingAction)?.tools?.firstOrNull() }?.let(network::findTool)
            ?: return emptyList()
        val providers = network.findAvailableProviders(item.copyWithCount(1))
        val best = providers.maxOfOrNull { it.priority() } ?: return emptyList()
        return providers.filter { it.priority() == best }.map { it.gatherPos() }
    }

    private fun distance(a: BlockPos, b: BlockPos) = sqrt(level.worldDistanceSqr(a, b))
}
