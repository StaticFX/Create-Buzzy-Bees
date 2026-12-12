package de.devin.cbbees.content.bee.debug

import de.devin.cbbees.CreateBuzzyBeez
import de.devin.cbbees.compat.sable.worldDistanceSqr
import de.devin.cbbees.content.bee.flight.Checkpoint
import de.devin.cbbees.content.bee.flight.CheckpointAction
import de.devin.cbbees.content.bee.flight.checkpoint.CheckForNextWork
import de.devin.cbbees.content.bee.flight.checkpoint.EnterHive
import de.devin.cbbees.content.bee.flight.checkpoint.ExecuteBeeAction
import de.devin.cbbees.content.bee.flight.checkpoint.FlyThrough
import de.devin.cbbees.content.bee.flight.checkpoint.GatherFluidFromDock
import de.devin.cbbees.content.bee.flight.checkpoint.GatherFromPort
import de.devin.cbbees.content.bee.server.ServerBeeData
import de.devin.cbbees.content.domain.TripEstimator
import de.devin.cbbees.content.domain.logistics.LogisticsPort
import de.devin.cbbees.content.domain.network.BeeNetwork
import de.devin.cbbees.content.domain.task.TaskBatch
import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Logs each planned bee trip on one entry when `debugLogging` is on: every stop with the length of the leg to it,
 * how far the bee flies per task, how much of that is commuting to and from the work, and how much longer
 * gather stops make the trip. Long gather detours are flagged, along with the closest port that had the items.
 */
object TripLog {

    /** Trips this much longer than the straight way through their tasks get flagged. */
    private const val DETOUR_WARNING = 2.0

    fun planned(bee: ServerBeeData, batch: TaskBatch, checkpoints: List<Checkpoint>, network: BeeNetwork) = CreateBuzzyBeez.debug {
        val level = batch.job.level
        val flown = length(level, checkpoints.map { it.pos })
        // The same trip without gather stops: what the tasks alone would cost
        val direct = length(level, checkpoints.filterNot { it.action is GatherFromPort || it.action is GatherFluidFromDock }.map { it.pos })
        val ratio = if (direct > 0.0) flown / direct else 1.0
        val tasks = batch.getRemainingTasks().size
        // From the start to the first stop that does something, and from the last task back home
        val firstWork = checkpoints.indexOfFirst { it.action.isWork() }
        val lastWork = checkpoints.indexOfLast { it.action is ExecuteBeeAction }
        val commute = if (firstWork < 0 || lastWork < 0) flown
        else length(level, checkpoints.take(firstWork + 1).map { it.pos }) + length(level, checkpoints.drop(lastWork).map { it.pos })

        buildString {
            append("[Trip] bee ${bee.id.toString().take(6)}, job ${batch.job.jobId.toString().take(6).uppercase()}, ")
            append("phase ${batch.phase}, $tasks task(s)")
            if (ratio >= DETOUR_WARNING) append(" — DETOUR")
            append("\n  ")
            checkpoints.forEachIndexed { i, checkpoint ->
                if (i > 0) append(" → ")
                append(checkpoint.pos.short()).append(' ').append(label(checkpoint, i))
                if (i > 0) append(" [${meters(distance(level, checkpoints[i - 1].pos, checkpoint.pos))}]")
            }
            append("\n  flown ${meters(flown)}, ${meters(flown / tasks.coerceAtLeast(1))} per task, ")
            append("${meters(commute)} (${percent(commute, flown)}) commuting to and from the work")
            append("\n  without gather stops ${meters(direct)} (%.1fx)".format(Locale.ROOT, ratio))
            if (network.hives.distinctBy { it.id }.size > 1) append("\n  ").append(hiveChoice(bee, batch, network, level))
            checkpoints.firstNotNullOfOrNull { it.action as? GatherFromPort }?.let { gather ->
                append("\n  ").append(providerChoice(level, gather, checkpoints, network))
            }
        }
    }

    /** What a trip for this batch is estimated to cost from each hive of the network, shortest first. */
    private fun hiveChoice(bee: ServerBeeData, batch: TaskBatch, network: BeeNetwork, level: Level): String {
        val trips = TripEstimator(network, level)
        // A multi-block hive shows up once per block; keep its shortest trip
        return "hives: " + network.hives
            .map { it to trips.distance(it, batch) }
            .groupBy { it.first.id }
            .map { (_, entries) -> entries.minBy { it.second } }
            .sortedBy { it.second }
            .joinToString { (hive, distance) ->
                val own = if (hive.id == bee.hiveId) " (this bee's)" else ""
                "${hive.pos.short()} ${meters(distance)}$own"
            }
    }

    /** The port the trip gathers from next to the one with the shortest detour that also had the first item. */
    private fun providerChoice(level: Level, gather: GatherFromPort, checkpoints: List<Checkpoint>, network: BeeNetwork): String {
        val item = gather.items.firstOrNull() ?: return "gather: nothing listed"
        val start = checkpoints.first().pos
        val firstTask = checkpoints.firstOrNull { it.action is ExecuteBeeAction }?.pos ?: start
        fun LogisticsPort.detour() = distance(level, start, gatherPos()) + distance(level, gatherPos(), firstTask)

        val chosen = network.ports.firstOrNull { it.id == gather.providerId }
        val best = network.findAvailableProviders(item.copyWithCount(1)).minByOrNull { it.detour() }
        return buildString {
            append("gather ${item.hoverName.string}: ")
            append(chosen?.let { "${it.pos.short()} priority ${it.priority()}, detour ${meters(it.detour())}" } ?: "port gone")
            if (best != null && best != chosen) {
                append("; closest with stock ${best.pos.short()} priority ${best.priority()}, detour ${meters(best.detour())}")
            }
        }
    }

    private fun CheckpointAction.isWork() = this is GatherFromPort || this is GatherFluidFromDock || this is ExecuteBeeAction

    private fun percent(part: Double, whole: Double) = if (whole > 0.0) "${(100 * part / whole).roundToInt()}%" else "0%"

    private fun label(checkpoint: Checkpoint, index: Int): String = when (val action = checkpoint.action) {
        is GatherFromPort -> "gather " + action.items.joinToString { "${it.count}x ${it.hoverName.string}" }
        is GatherFluidFromDock -> "gather ${action.fluid.amount}mB ${action.fluid.hoverName.string}"
        is ExecuteBeeAction -> action.beeAction::class.simpleName?.removeSuffix("Action") ?: "action"
        is CheckForNextWork -> "next work?"
        is EnterHive -> "hive"
        FlyThrough -> if (index == 0) "start" else "via"
        else -> action::class.simpleName ?: "?"
    }

    private fun length(level: Level, positions: List<BlockPos>): Double =
        positions.zipWithNext().sumOf { (a, b) -> distance(level, a, b) }

    private fun distance(level: Level, a: BlockPos, b: BlockPos): Double = sqrt(level.worldDistanceSqr(a, b))

    private fun meters(distance: Double) = "${distance.roundToInt()}m"

    private fun BlockPos.short() = "($x,$y,$z)"
}
