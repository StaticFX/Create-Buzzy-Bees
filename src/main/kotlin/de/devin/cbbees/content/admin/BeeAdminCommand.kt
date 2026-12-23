package de.devin.cbbees.content.admin

import com.mojang.authlib.GameProfile
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType
import de.devin.cbbees.config.CBBeesConfig
import de.devin.cbbees.content.bee.flight.checkpoint.abandonTask
import de.devin.cbbees.content.bee.server.ServerBeeData
import de.devin.cbbees.content.bee.server.ServerBeeManager
import de.devin.cbbees.content.domain.GlobalJobPool
import de.devin.cbbees.content.domain.job.BeeJob
import de.devin.cbbees.content.domain.job.JobStatus
import de.devin.cbbees.content.domain.job.toClientInfo
import de.devin.cbbees.network.HiveJobsSyncPacket
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.GameProfileArgument
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.server.level.ServerLevel
import java.util.UUID

/**
 * Server admin tools for bee jobs, all at permission level 2:
 *
 * - `/cbbees jobs list [player]`
 * - `/cbbees jobs info <job>`
 * - `/cbbees jobs cancel <job | all | player <player>>`
 * - `/cbbees bees recall [player]`
 *
 * Jobs are named by the short id the job screens show. Cancelling also sends the job's
 * bees home, since a bee already out keeps working its batch otherwise.
 */
object BeeAdminCommand {

    private const val MATERIALS_SHOWN = 8

    private val UNKNOWN_JOB = SimpleCommandExceptionType(Component.literal("No active job with that id"))
    private val AMBIGUOUS_JOB = SimpleCommandExceptionType(Component.literal("Several jobs match that id, use the full id"))

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("cbbees")
                .then(Commands.literal("jobs").requires { it.hasPermission(2) }
                    .then(Commands.literal("list")
                        .executes { list(it.source, activeJobs()) }
                        .then(forPlayers { ctx, owners -> list(ctx.source, activeJobs().filter { it.ownerId in owners }) }))
                    .then(Commands.literal("info")
                        .then(jobArgument { ctx, job -> info(ctx.source, job) }))
                    .then(Commands.literal("cancel")
                        .then(Commands.literal("all").executes { cancel(it.source, activeJobs()) })
                        .then(Commands.literal("player")
                            .then(forPlayers { ctx, owners -> cancel(ctx.source, activeJobs().filter { it.ownerId in owners }) }))
                        .then(jobArgument { ctx, job -> cancel(ctx.source, listOf(job)) })))
                .then(Commands.literal("bees").requires { it.hasPermission(2) }
                    .then(Commands.literal("recall")
                        .executes { recall(it.source, ServerBeeManager.allBees()) }
                        .then(forPlayers { ctx, owners -> recall(ctx.source, ServerBeeManager.allBees().filter { it.belongsTo(owners) }) })))
        )
    }

    private fun forPlayers(run: (CommandContext<CommandSourceStack>, Set<UUID>) -> Int): ArgumentBuilder<CommandSourceStack, *> =
        Commands.argument("player", GameProfileArgument.gameProfile()).executes { ctx ->
            run(ctx, GameProfileArgument.getGameProfiles(ctx, "player").mapTo(mutableSetOf(), GameProfile::getId))
        }

    private fun jobArgument(run: (CommandContext<CommandSourceStack>, BeeJob) -> Int): ArgumentBuilder<CommandSourceStack, *> =
        Commands.argument("job", StringArgumentType.word())
            .suggests { _, builder ->
                activeJobs().forEach { builder.suggest(it.shortId) }
                builder.buildFuture()
            }
            .executes { ctx -> run(ctx, findJob(StringArgumentType.getString(ctx, "job"))) }

    private fun activeJobs(): List<BeeJob> = GlobalJobPool.getAllJobs().filter { it.status == JobStatus.IN_PROGRESS }

    private fun findJob(id: String): BeeJob {
        val matches = activeJobs().filter { it.shortId.equals(id, ignoreCase = true) || it.jobId.toString().equals(id, ignoreCase = true) }
        return when (matches.size) {
            0 -> throw UNKNOWN_JOB.create()
            1 -> matches.single()
            else -> throw AMBIGUOUS_JOB.create()
        }
    }

    private fun ServerBeeData.belongsTo(owners: Set<UUID>) = ownerId in owners || currentTask?.job?.ownerId in owners

    private fun list(source: CommandSourceStack, jobs: List<BeeJob>): Int {
        source.sendSuccess({ Component.literal("${jobs.size} active bee job(s)").withStyle(ChatFormatting.GOLD) }, false)
        if (CBBeesConfig.beesPaused) {
            source.sendSuccess({ Component.literal("Bees are paused (debug.pauseBees in the server config)").withStyle(ChatFormatting.RED) }, false)
        }
        jobs.forEach { job ->
            val info = job.toClientInfo(source.server, job.visibleStall())
            val line = jobLink(job).append(" ").append(job.displayName())
                .append(Component.literal(" · ${info.ownerName ?: "no owner"} · ${info.completed}/${info.total}").withStyle(ChatFormatting.GRAY))
            info.stall?.let { line.append(Component.literal(" · ").withStyle(ChatFormatting.GRAY)).append(it.describe().copy().withStyle(ChatFormatting.RED)) }
            source.sendSuccess({ line }, false)
        }
        return jobs.size
    }

    private fun info(source: CommandSourceStack, job: BeeJob): Int {
        val stall = job.visibleStall()
        val info = job.toClientInfo(source.server, stall)
        val pos = job.centerPos
        val dimension = job.dimensionKey.location()
        val lines = listOf(
            jobLink(job).append(" ").append(job.displayName())
                .append(Component.literal(" (").append(Component.translatable(job.jobType.translationKey)).append(")").withStyle(ChatFormatting.GRAY)),
            field("Owner", Component.literal(info.ownerName ?: "none")),
            field("Progress", Component.literal("${info.completed}/${info.total} tasks, phase ${job.lowestOpenPhase()}")),
            field("Batches", Component.literal("${job.pendingBatches.size} waiting, ${job.workingBatches.size} in flight, ${job.parkedBatches.size} parked")),
            field("Bees working", Component.literal(info.beeIds.size.toString())),
            field("Stuck", stall?.describe() ?: Component.literal("no")),
            field("Still needs", materialList(info.materials.map { Component.literal("${it.count}x ").append(it.hoverName) })),
            field("Position", Component.literal("$dimension ${pos.toShortString()}").withStyle {
                it.withUnderlined(true)
                    .withClickEvent(ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/execute in $dimension run tp @s ${pos.x} ${pos.y} ${pos.z}"))
                    .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Teleport there")))
            }),
        )
        lines.forEach { line -> source.sendSuccess({ line }, false) }
        return 1
    }

    private fun cancel(source: CommandSourceStack, jobs: List<BeeJob>): Int {
        // Recall first: releasing a bee's batch reopens its tasks, which cancelling then closes for good
        val recalled = recallBees(source, ServerBeeManager.allBees().filter { it.currentTask?.job in jobs })
        jobs.forEach(BeeJob::cancel)
        HiveJobsSyncPacket.sendPlayerSnapshots(source.server)
        source.sendSuccess({
            Component.literal("Cancelled ${jobs.size} job(s), sent $recalled bee(s) home").withStyle(ChatFormatting.YELLOW)
        }, true)
        return jobs.size
    }

    private fun recall(source: CommandSourceStack, bees: List<ServerBeeData>): Int {
        val recalled = recallBees(source, bees)
        source.sendSuccess({
            Component.literal("Sent $recalled bee(s) home, their work goes back to the queue").withStyle(ChatFormatting.YELLOW)
        }, true)
        return recalled
    }

    /** Sends every bee that is out on a batch home and puts its unfinished tasks back up for grabs. */
    private fun recallBees(source: CommandSourceStack, bees: List<ServerBeeData>): Int {
        val working = bees.filter { it.currentTask != null }
        working.forEach { bee ->
            val level = bee.level() as? ServerLevel ?: source.level
            bee.abandonTask(level, level.gameTime)
        }
        return working.size
    }

    private fun jobLink(job: BeeJob): MutableComponent =
        Component.literal("[${job.shortId}]").withStyle {
            it.withColor(ChatFormatting.AQUA)
                .withClickEvent(ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/cbbees jobs info ${job.shortId}"))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Show details")))
        }

    private fun field(label: String, value: Component): MutableComponent =
        Component.literal("  $label: ").withStyle(ChatFormatting.GRAY).append(value.copy().withStyle(ChatFormatting.WHITE))

    private fun materialList(materials: List<Component>): Component {
        if (materials.isEmpty()) return Component.literal("nothing")
        val shown = Component.empty()
        materials.take(MATERIALS_SHOWN).forEachIndexed { i, entry ->
            if (i > 0) shown.append(", ")
            shown.append(entry)
        }
        if (materials.size > MATERIALS_SHOWN) shown.append(" and ${materials.size - MATERIALS_SHOWN} more")
        return shown
    }
}
