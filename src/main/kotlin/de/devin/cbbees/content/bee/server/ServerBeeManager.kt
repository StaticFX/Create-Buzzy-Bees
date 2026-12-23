package de.devin.cbbees.content.bee.server

import de.devin.cbbees.CreateBuzzyBeez
import de.devin.cbbees.compat.sable.worldDistanceSqr
import de.devin.cbbees.config.CBBeesConfig
import de.devin.cbbees.content.bee.flight.ClientCheckpoint
import de.devin.cbbees.content.bee.flight.FlightPlan
import de.devin.cbbees.content.bee.flight.FlightPlanComputer
import de.devin.cbbees.content.bee.flight.checkpoint.ActionThrottle
import de.devin.cbbees.content.bee.flight.checkpoint.ExecuteBeeAction
import de.devin.cbbees.content.bee.flight.checkpoint.ReservesStock
import de.devin.cbbees.content.domain.beehive.BeeHive
import de.devin.cbbees.content.domain.network.BeeNetwork
import de.devin.cbbees.content.domain.network.ServerBeeNetworkManager
import de.devin.cbbees.content.domain.task.TaskBatch
import de.devin.cbbees.content.domain.task.TransportTask
import de.devin.cbbees.content.upgrades.BeeContext
import de.devin.cbbees.items.AllItems
import de.devin.cbbees.network.BeeCarriedItemPacket
import de.devin.cbbees.network.BeeCheckpointConfirmPacket
import de.devin.cbbees.network.BeeFlightPlanPacket
import de.devin.cbbees.network.BeeRemovePacket
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.saveddata.SavedData
import net.minecraft.world.phys.Vec3
import net.neoforged.neoforge.network.PacketDistributor
import java.util.*

/**
 * Server-side singleton managing all mechanical bees as lightweight data objects.
 *
 * Replaces the vanilla Entity tick chain with direct iteration over [ServerBeeData].
 * No PathfinderMob, no Brain, no SynchedEntityData — just state machines and Vec3 math.
 *
 * Registered as [SavedData] for world persistence.
 */
object ServerBeeManager {

    private val bees = mutableMapOf<UUID, ServerBeeData>()
    private var level: ServerLevel? = null

    fun init(serverLevel: ServerLevel) {
        level = serverLevel
    }

    fun clear() {
        val currentLevel = level
        for (bee in bees.values) {
            returnBeeToHive(bee, currentLevel)
        }
        bees.clear()
        level = null
    }

    /**
     * Returns a bee to its hive on shutdown/disconnect. The bee item goes back
     * into the hive inventory, carried items are dropped at the hive, and the
     * task batch is released so it can be re-dispatched on next load.
     */
    private fun returnBeeToHive(bee: ServerBeeData, currentLevel: ServerLevel?) {
        if (currentLevel != null) bee.returnCarriedFluid()
        val beeItem = ItemStack(
            if (bee.type == BeeType.CONSTRUCTION) AllItems.MECHANICAL_BEE.get()
            else AllItems.MECHANICAL_BUMBLE_BEE.get()
        )

        // Try cached hive first, then look up fresh from world by hiveId
        var hive = bee.hiveInstance
        if (hive == null && currentLevel != null && bee.hiveId != null) {
            hive = ServerBeeNetworkManager.findHive(bee.hiveId!!)
        }
        // Also try looking up the block entity directly from hivePos
        if (hive == null && currentLevel != null && bee.hivePos != null) {
            hive = currentLevel.getBlockEntity(bee.hivePos!!) as? BeeHive
        }

        if (hive != null && hive.returnBee(beeItem)) {
            if (currentLevel != null) {
                bee.getInventoryContents().forEach { item ->
                    bee.removeFromInventory(item, item.count)
                    currentLevel.addFreshEntity(
                        ItemEntity(currentLevel, hive.pos.x + 0.5, hive.pos.y + 1.0, hive.pos.z + 0.5, item.copy())
                    )
                }
            }
            hive.onBeeRemovedById(bee.id)
        } else if (currentLevel != null) {
            currentLevel.addFreshEntity(
                ItemEntity(currentLevel, bee.pos.x, bee.pos.y, bee.pos.z, beeItem)
            )
            try { bee.dropInventory() } catch (_: UninitializedPropertyAccessException) {}
        }

        bee.currentTask?.release()
    }

    private val pendingRemovals = mutableSetOf<UUID>()
    private val pendingReturns = mutableSetOf<UUID>()
    private var isTicking = false

    private const val VIEWER_SYNC_INTERVAL = 10L
    private const val VIEWER_MARGIN = 32.0

    private val checkpointBudgetNanos: Long get() = (CBBeesConfig.checkpointBudgetMs.get() * 1_000_000).toLong()

    /** Where in the bee list the checkpoint budget last ran out; the bees left waiting go first on the next tick. */
    private var checkpointCursor = 0
    private val reservedActions = HashMap<Long, Int>()

    private fun reserveAction(earliest: Long): Long {
        val limit = ActionThrottle.capacityPerTick
        val tick = generateSequence(earliest) { it + 1 }.first { (reservedActions[it] ?: 0) < limit }
        reservedActions.merge(tick, 1, Int::plus)
        return tick
    }

    fun tickAll(serverLevel: ServerLevel, gameTime: Long) {
        isTicking = true
        reservedActions.keys.removeIf { it < gameTime }
        pendingRemovals.clear()
        pendingReturns.clear()
        val profiler = serverLevel.profiler

        val snapshot = bees.values.toTypedArray()
        val start = if (snapshot.isEmpty()) 0 else checkpointCursor % snapshot.size
        var checkpointNanos = 0L
        var firstDeferred = -1
        val confirmBatch = mutableListOf<Pair<ServerBeeData, BeeCheckpointConfirmPacket.Entry>>()
        val carriedItemBatch = mutableListOf<Pair<ServerBeeData, BeeCarriedItemPacket.Entry>>()

        profiler.push("checkpoints")
        for (i in snapshot.indices) {
            val index = (start + i) % snapshot.size
            val bee = snapshot[index]
            if (bee.id in pendingRemovals) continue

            val plan = bee.flightPlan
            if (plan == null || bee.currentCheckpointIndex >= plan.checkpoints.size) continue

            if (gameTime < bee.nextCheckpointArrivalTick) continue
            val checkpoint = plan.checkpoints[bee.currentCheckpointIndex]
            // Block actions have their own budget; fly-throughs and stops still waiting cost next to nothing here
            val budgeted = checkpoint.action !is ExecuteBeeAction
            if (budgeted && checkpointNanos >= checkpointBudgetNanos) {
                if (firstDeferred < 0) firstDeferred = index
                continue
            }

            profiler.push("arrival")
            bee.pos = Vec3.atCenterOf(checkpoint.pos)

            val beeLevel = bee._level as? ServerLevel ?: serverLevel
            val arrivalStart = System.nanoTime()
            val completed = checkpoint.action.onArrival(bee, beeLevel, gameTime)
            if (budgeted) checkpointNanos += System.nanoTime() - arrivalStart
            val carried = bee.carriedItem()
            if (!ItemStack.isSameItemSameComponents(carried, bee.syncedCarriedItem)) {
                bee.syncedCarriedItem = carried.copyWithCount(1)
                carriedItemBatch.add(bee to BeeCarriedItemPacket.Entry(bee.id, bee.syncedCarriedItem))
            }
            if (completed) {
                if (checkpoint.action is ExecuteBeeAction) {
                    confirmBatch.add(bee to BeeCheckpointConfirmPacket.Entry(bee.id, bee.currentCheckpointIndex))
                }
                advanceCheckpoint(bee, gameTime)
            }
            profiler.pop()

            if (bee.springTension < -999f) {
                pendingRemovals.add(bee.id)
                pendingReturns.add(bee.id)
            }
        }
        profiler.pop()
        if (firstDeferred >= 0) checkpointCursor = firstDeferred

        profiler.push("broadcast")
        sendPerViewer(confirmBatch, ::BeeCheckpointConfirmPacket)
        sendPerViewer(carriedItemBatch, ::BeeCarriedItemPacket)
        if (gameTime % VIEWER_SYNC_INTERVAL == 0L) syncViewers()
        profiler.pop()

        isTicking = false
        pendingRemovals.forEach { id ->
            val bee = bees.remove(id)
            bee?.let(::sendRemoval)
            // Only return bees that exited abnormally (spring signal), not those
            // already returned by their checkpoint action (e.g., EnterHive).
            if (bee != null && id in pendingReturns) {
                returnBeeToHive(bee, bee._level as? ServerLevel ?: level)
            }
        }
        pendingReturns.clear()
    }

    fun startPlan(bee: ServerBeeData, computed: FlightPlan, gameTime: Long, network: BeeNetwork? = null) {
        val plan = computed.scheduled(gameTime, ::reserveAction)
        if (network != null) reserveStock(bee, plan, network, gameTime)
        bee.flightPlan = plan
        bee.currentCheckpointIndex = 0
        if (plan.checkpoints.size > 1) {
            bee.currentCheckpointIndex = 1
            bee.nextCheckpointArrivalTick = gameTime + plan.ticksToReach(1)
        }
        broadcastFlightPlan(bee, plan, clientStartIndex = 0)
    }

    fun reserveStock(bee: ServerBeeData, plan: FlightPlan, network: BeeNetwork, gameTime: Long) {
        plan.checkpoints.map { it.action }.filterIsInstance<ReservesStock>().forEach { it.reserve(bee.id, network, gameTime) }
    }

    fun redirect(bee: ServerBeeData, computed: FlightPlan, gameTime: Long) {
        val plan = computed.scheduled(gameTime, ::reserveAction)
        bee.flightPlan = plan
        bee.currentCheckpointIndex = 0
        broadcastFlightPlan(bee, plan, clientStartIndex = 0)
    }

    private fun advanceCheckpoint(bee: ServerBeeData, gameTime: Long) {
        val plan = bee.flightPlan ?: return
        bee.currentCheckpointIndex++

        if (bee.currentCheckpointIndex >= plan.checkpoints.size) return

        bee.nextCheckpointArrivalTick = gameTime + plan.ticksToReach(bee.currentCheckpointIndex)
    }

    /**
     * Spawns a construction bee from a hive with the given task batch.
     */
    fun spawnConstructionBee(
        hive: BeeHive,
        batch: TaskBatch,
        networkId: UUID,
        spawnPos: Vec3,
        context: BeeContext,
        ownerId: UUID? = null,
        beeType: BeeType = BeeType.CONSTRUCTION,
    ): ServerBeeData {
        val bee = ServerBeeData(
            id = UUID.randomUUID(),
            type = beeType,
            networkId = networkId,
            hiveId = hive.id,
            ownerId = ownerId,
        ).apply {
            pos = spawnPos
            springTension = 1.0f
            hiveInstance = hive
            hivePos = hive.pos
            currentTask = batch
            cachedBeeContext = context
            _level = hive.world
        }

        batch.assignToBee(bee.id, (level?.gameTime ?: 0L))
        bees[bee.id] = bee

        val beeWorld = bee._level as? ServerLevel ?: level!!
        val network = ServerBeeNetworkManager.getNetwork(networkId, beeWorld)
        if (network != null) {
            FlightPlanComputer.computeAsync(bee, batch, network, beeWorld) { plan ->
                if (plan == null) {
                    CreateBuzzyBeez.debug { "[SpawnBee] Flight plan FAILED for bee ${bee.id.toString().substring(0, 6)}, returning to hive" }
                    batch.releaseWithoutRetry()
                    removeBee(bee.id)
                    returnBeeToHive(bee, beeWorld)
                    return@computeAsync
                }
                startPlan(bee, plan, beeWorld.gameTime, network)
            }
        } else {
            CreateBuzzyBeez.LOGGER.warn("[SpawnBee] No network found for bee ${bee.id.toString().substring(0, 6)} (networkId=$networkId, level=${beeWorld.dimension().location()})")
            batch.releaseWithoutRetry()
            removeBee(bee.id)
            returnBeeToHive(bee, beeWorld)
        }

        return bee
    }

    /**
     * Spawns a transport (bumble) bee with a transport task.
     *
     * @return the spawned bee, or null if the hive is not in a server level
     */
    fun spawnTransportBee(
        hive: BeeHive,
        task: TransportTask,
        networkId: UUID,
        spawnPos: Vec3,
    ): ServerBeeData? {
        val beeWorld = hive.world as? ServerLevel ?: return null

        val bee = ServerBeeData(
            id = UUID.randomUUID(),
            type = BeeType.TRANSPORT,
            networkId = networkId,
            hiveId = hive.id,
        ).apply {
            pos = spawnPos
            springTension = 1.0f
            hiveInstance = hive
            hivePos = hive.pos
            transportTask = task
            _level = beeWorld
        }

        FlightPlanComputer.computeTransportAsync(bee, task, beeWorld) { plan ->
            bee.flightPlan = plan
            bee.currentCheckpointIndex = 0
            if (plan.checkpoints.size > 1) {
                bee.currentCheckpointIndex = 1
                bee.nextCheckpointArrivalTick = beeWorld.gameTime + plan.ticksToReach(1)
            }
            broadcastFlightPlan(bee, plan, clientStartIndex = 0)
        }

        bees[bee.id] = bee
        return bee
    }

    /**
     * Sends a flight plan to the players that can see the bee, and a removal to players
     * that saw its previous plan but are now out of range.
     *
     * @param clientStartIndex override the checkpoint the client begins at.
     *   Defaults to `bee.currentCheckpointIndex` (correct for late-joiner resync).
     *   For initial spawn broadcasts, pass `0` so the client renders the full
     *   hive-to-target flight instead of appearing at the first work checkpoint.
     */
    fun broadcastFlightPlan(bee: ServerBeeData, plan: FlightPlan, clientStartIndex: Int? = null) {
        bee.syncedCarriedItem = bee.carriedItem().copyWithCount(1)
        val packet = flightPlanPacket(bee, plan, clientStartIndex ?: bee.currentCheckpointIndex)
        updateViewers(bee).forEach {
            PacketDistributor.sendToPlayer(it, packet)
            bee.viewers += it.uuid
        }
    }

    private fun flightPlanPacket(bee: ServerBeeData, plan: FlightPlan, startIndex: Int) = BeeFlightPlanPacket(
        beeId = plan.beeId,
        type = plan.type,
        speed = plan.speed,
        checkpoints = plan.checkpoints.mapIndexed { i, checkpoint ->
            ClientCheckpoint(
                checkpoint.pos,
                checkpoint.clientPauseTicks,
                awaitConfirm = checkpoint.action is ExecuteBeeAction,
                travelTicks = plan.segmentTicks[i],
                workTicks = checkpoint.workTicks,
            )
        },
        startIndex = startIndex,
        carriedItem = bee.syncedCarriedItem,
    )

    /**
     * Players in the bee's dimension within view distance. Current viewers keep seeing
     * the bee a little further out so it doesn't flicker at the edge.
     */
    private fun watchersOf(bee: ServerBeeData): List<ServerPlayer> {
        val beeLevel = bee._level as? ServerLevel ?: return emptyList()
        val range = beeLevel.server.playerList.viewDistance * 16.0
        return beeLevel.players().filter { player ->
            val reach = if (player.uuid in bee.viewers) range + VIEWER_MARGIN else range
            beeLevel.worldDistanceSqr(player.position(), bee.pos) <= reach * reach
        }
    }

    /**
     * Drops viewers that lost sight of the bee, sending them a removal.
     * @return everyone who can see the bee now, including players not yet in [ServerBeeData.viewers]
     */
    private fun updateViewers(bee: ServerBeeData): List<ServerPlayer> {
        val watchers = watchersOf(bee)
        val ids = watchers.mapTo(HashSet()) { it.uuid }
        (bee.viewers - ids).forEach { sendTo(it, BeeRemovePacket(bee.id)) }
        bee.viewers.retainAll(ids)
        return watchers
    }

    /**
     * Keeps every bee's [ServerBeeData.viewers] current as players move, join or change
     * dimension: newcomers get the bee's plan from where it is now, leavers a removal.
     */
    private fun syncViewers() {
        for (bee in bees.values) {
            val plan = bee.flightPlan ?: continue
            val newcomers = updateViewers(bee).filter { it.uuid !in bee.viewers }
            if (newcomers.isEmpty()) continue
            val packet = flightPlanPacket(bee, plan, bee.currentCheckpointIndex)
            newcomers.forEach {
                PacketDistributor.sendToPlayer(it, packet)
                bee.viewers += it.uuid
            }
        }
    }

    /** Sends each viewer one packet with the entries of the bees it can see. */
    private fun <E> sendPerViewer(entries: List<Pair<ServerBeeData, E>>, packet: (List<E>) -> CustomPacketPayload) {
        if (entries.isEmpty()) return
        entries.flatMap { (bee, entry) -> bee.viewers.map { it to entry } }
            .groupBy({ it.first }, { it.second })
            .forEach { (playerId, playerEntries) -> sendTo(playerId, packet(playerEntries)) }
    }

    private fun sendTo(playerId: UUID, packet: CustomPacketPayload) {
        level?.server?.playerList?.getPlayer(playerId)?.let { PacketDistributor.sendToPlayer(it, packet) }
    }

    private fun sendRemoval(bee: ServerBeeData) {
        bee.viewers.forEach { sendTo(it, BeeRemovePacket(bee.id)) }
        bee.viewers.clear()
    }

    /**
     * Removes a bee from the manager (bee entered hive, dropped as item, etc.).
     * If called during [tickAll], defers removal until iteration completes.
     */
    fun removeBee(id: UUID) {
        val bee = bees[id]
        // Release any item reservations the bee held at network ports
        if (bee != null) {
            val networkId = bee.currentTask?.assignedNetworkId
            if (networkId != null) {
                ServerBeeNetworkManager.getNetwork(networkId)?.releaseReservations(id)
            }
        }
        if (isTicking) {
            pendingRemovals.add(id)
        } else {
            bees.remove(id)
        }
        bee?.let(::sendRemoval)
    }

    fun getBee(id: UUID): ServerBeeData? = bees[id]

    fun allBees(): List<ServerBeeData> = bees.values.toList()

    // Bees are ephemeral — not persisted to NBT. On shutdown, items are
    // dropped and tasks released. Hives respawn bees when they find pending work.
}
