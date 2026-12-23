package de.devin.cbbees.network

import de.devin.cbbees.config.CBBeesConfig
import de.devin.cbbees.content.bee.debug.BeeDebug
import de.devin.cbbees.content.bee.flight.checkpoint.ActionThrottle
import de.devin.cbbees.content.bee.server.ServerBeeManager
import de.devin.cbbees.content.domain.GlobalJobPool
import de.devin.cbbees.content.domain.TransportDispatcher
import de.devin.cbbees.content.domain.network.ServerBeeNetworkManager
import de.devin.cbbees.content.drone.DroneViewManager
import de.devin.cbbees.content.logistics.MaterialRequests
import de.devin.cbbees.util.ServerTickScheduler
import net.minecraft.server.level.ServerPlayer
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent
import net.neoforged.neoforge.event.entity.player.PlayerEvent
import net.neoforged.neoforge.event.server.ServerStoppingEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import de.devin.cbbees.util.ServerSide

/**
 * Server-side event handler for cbbees.
 */
@ServerSide
object CCRServerEvents {

    private var tickCounter = 0
    private var syncCounter = 0

    @SubscribeEvent
    @JvmStatic
    fun onServerTick(event: ServerTickEvent.Post) {
        val server = net.neoforged.neoforge.server.ServerLifecycleHooks.getCurrentServer() ?: return
        val overworld = server.overworld()
        val gameTime = overworld.gameTime

        val profiler = overworld.profiler

        profiler.push("cbbees")

        profiler.push("tickScheduler")
        ServerTickScheduler.runScheduled()
        profiler.pop()

        ActionThrottle.adjust(server.averageTickTimeNanos)

        val beesPaused = CBBeesConfig.beesPaused

        profiler.push("beeManager")
        ServerBeeManager.init(overworld)
        if (!beesPaused) ServerBeeManager.tickAll(overworld, gameTime)
        profiler.pop()

        profiler.push("jobPoolInit")
        GlobalJobPool.ensureLoaded(server)
        profiler.pop()

        profiler.push("wokenDispatch")
        GlobalJobPool.dispatchIfWoken()
        profiler.pop()

        tickCounter++
        if (tickCounter >= 10) {
            tickCounter = 0

            profiler.push("networkPurge")
            ServerBeeNetworkManager.getNetworks().forEach { it.purgeStaleComponents(gameTime) }
            ServerBeeNetworkManager.rebuildIndexes()
            profiler.pop()

            profiler.push("jobPool")
            GlobalJobPool.tick(gameTime)
            profiler.pop()

            if (!beesPaused) {
                profiler.push("transportDispatcher")
                TransportDispatcher.tick()
                profiler.pop()

                profiler.push("materialRequests")
                MaterialRequests.tick(gameTime)
                profiler.pop()
            }

            profiler.push("reservationCleanup")
            ServerBeeNetworkManager.getNetworks().forEach { it.cleanupReservations(gameTime) }
            profiler.pop()

            profiler.push("droneValidation")
            DroneViewManager.validateDrones()
            profiler.pop()

            syncCounter++
            if (syncCounter >= 4) {
                syncCounter = 0
                profiler.push("sync")
                HiveJobsSyncPacket.sendPlayerSnapshots(server)
                server.playerList.players.forEach { player ->
                    NetworkSyncPacket.sendTo(player)
                    BuiltSchematicsSyncPacket.sendTo(player)
                }
                profiler.pop()
            }
        }

        profiler.pop()
    }

    /**
     * Unregisters players as bee sources when they log out.
     */
    @SubscribeEvent
    @JvmStatic
    fun onPlayerLoggedOut(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer
        if (player != null) {
            DroneViewManager.despawnDrone(player)
        }
        ServerBeeNetworkManager.unregisterWorker(event.entity.uuid)
    }

    @SubscribeEvent
    @JvmStatic
    fun onPlayerDeath(event: LivingDeathEvent) {
        val player = event.entity as? ServerPlayer ?: return
        DroneViewManager.despawnDrone(player)
    }

    /**
     * Prepares for server shutdown.
     *
     * Job pool batches are reset to PENDING (bees are ephemeral) and marked dirty
     * so the subsequent [saveAllChunks] persists them. We do NOT clear the job
     * backlog here — the save cycle runs AFTER this event and needs the data.
     * Stale state is cleaned up by [GlobalJobPool.ensureLoaded] on next server start.
     */
    @SubscribeEvent
    @JvmStatic
    fun onServerStopping(event: ServerStoppingEvent) {
        // Reset in-progress batches and mark dirty BEFORE bees are cleared,
        // so the save cycle captures the reset state.
        GlobalJobPool.prepareForSave()

        ServerBeeManager.clear()
        ServerBeeNetworkManager.getNetworks().forEach { it.clearReservations() }
        ServerBeeNetworkManager.clear()
        TransportDispatcher.clear()
        MaterialRequests.clear()
        BeeDebug.clear()
        PlannerUploadPacket.shutdown()
        DroneViewManager.clear()
        ServerTickScheduler.clear()
    }
}
