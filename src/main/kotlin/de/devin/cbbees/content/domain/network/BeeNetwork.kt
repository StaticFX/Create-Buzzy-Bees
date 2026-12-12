package de.devin.cbbees.content.domain.network

import de.devin.cbbees.compat.sable.worldDistanceSqr
import de.devin.cbbees.CreateBuzzyBeez
import de.devin.cbbees.content.domain.action.ToolUsingAction.Companion.isUsableTool
import de.devin.cbbees.content.domain.action.ToolUsingAction.Companion.usesLeft
import de.devin.cbbees.content.domain.beehive.BeeHive
import de.devin.cbbees.content.domain.beehive.PortableBeeHive
import de.devin.cbbees.content.domain.logistics.DockPort
import de.devin.cbbees.content.domain.logistics.LogisticsPort
import de.devin.cbbees.content.domain.logistics.NetworkPort
import de.devin.cbbees.content.domain.logistics.Reservable
import de.devin.cbbees.content.domain.logistics.TransportPort
import de.devin.cbbees.content.domain.network.topology.NetworkTopology
import de.devin.cbbees.content.domain.task.TaskBatch
import net.minecraft.core.BlockPos
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity
import net.neoforged.neoforge.fluids.FluidStack
import java.util.*
import kotlin.math.sqrt

class BeeNetwork(
    val id: UUID = UUID.randomUUID(),
    private val topology: NetworkTopology = ServerBeeNetworkManager.topology
) {
    val name: String = id.toString().substring(0, 4).uppercase()

    var level: net.minecraft.world.level.Level? = null

    val pendingRequests = PendingRequests()

    private val _components = mutableSetOf<INetworkComponent>()
    val components: MutableSet<INetworkComponent> get() = _components

    /**
     * One-directional links to other networks. Used by portable beehive networks to
     * access ports from nearby block-based networks without joining them as a component.
     * The linked network's ports are visible through [ports] filtered by hive work range.
     */
    private val _linkedNetworks = mutableSetOf<BeeNetwork>()

    fun linkNetwork(other: BeeNetwork) {
        _linkedNetworks.add(other)
    }

    fun unlinkNetwork(other: BeeNetwork) {
        _linkedNetworks.remove(other)
    }

    fun clearLinks() {
        _linkedNetworks.clear()
    }

    private var _hives: List<BeeHive>? = null
    private var _ownPorts: List<LogisticsPort>? = null
    private var _ownTransportPorts: List<TransportPort>? = null
    private var _ownReservablePorts: List<NetworkPort>? = null
    private var _ownTransportPortsByPos: Map<BlockPos, TransportPort>? = null
    private var _ownDockPorts: List<DockPort>? = null
    private var _anchors: List<INetworkComponent>? = null

    private fun invalidateComponentCaches() {
        _anchors = null
        _hives = null
        _ownPorts = null
        _ownTransportPorts = null
        _ownReservablePorts = null
        _ownTransportPortsByPos = null
        _ownDockPorts = null
    }

    /**
     * Removes components whose block entity no longer exists at their position in the world.
     * Guards against ghost components that weren't properly unregistered.
     *
     * Protected by a tick-based guard so it runs at most once per tick per network,
     * avoiding hundreds of redundant [net.minecraft.world.level.Level.getBlockEntity] calls.
     */
    private var lastPurgeTick: Long = -1

    fun purgeStaleComponents(currentTick: Long = -1L) {
        if (currentTick >= 0 && currentTick == lastPurgeTick) return
        if (currentTick >= 0) lastPurgeTick = currentTick

        val removed = _components.removeAll { comp ->
            val be = comp as? BlockEntity ?: return@removeAll false
            if (be.isRemoved) return@removeAll true
            val worldBe = be.level?.getBlockEntity(be.blockPos)
            if (worldBe !== be) return@removeAll true
            if (!topology.isAnchor(comp)) {
                val inRange = _components.any { other ->
                    topology.isAnchor(other) && topology.isLogisticsRange(other, comp.pos)
                }
                if (!inRange) {
                    comp.orphan()
                    return@removeAll true
                }
            }
            false
        }
        if (removed) {
            CreateBuzzyBeez.LOGGER.warn("[NET] Purged stale/out-of-range component(s) from network $id")
            invalidateComponentCaches()
        }
    }

    /** Own hives only — dispatch is always from own hives, never from linked networks. */
    val hives: List<BeeHive> get() = _hives ?: components.filterIsInstance<BeeHive>().also { _hives = it }

    /** Own ports (cached). */
    val ownPorts: List<LogisticsPort>
        get() = _ownPorts ?: components.filterIsInstance<LogisticsPort>().also { _ownPorts = it }
    val ownTransportPorts: List<TransportPort>
        get() = _ownTransportPorts ?: components.filterIsInstance<TransportPort>().also { _ownTransportPorts = it }
    val ownReservablePorts: List<NetworkPort>
        get() = _ownReservablePorts ?: components.filterIsInstance<NetworkPort>().filter { it is Reservable<*> }.also { _ownReservablePorts = it }
    val ownDockPorts: List<DockPort>
        get() = _ownDockPorts ?: components.filterIsInstance<DockPort>().also { _ownDockPorts = it }

    /**
     * All visible ports: own ports + reachable ports from linked networks.
     * Linked ports are filtered by hive work range (not cached, since the player moves).
     * For networks without links this returns the cached [ownPorts] directly.
     */
    val ports: List<LogisticsPort>
        get() {
            if (_linkedNetworks.isEmpty()) return ownPorts
            return ownPorts + _linkedNetworks.flatMap { linked ->
                linked.ownPorts.filter { port -> hives.any { it.isInWorkRange(port.pos) } }
            }
        }

    val transportPorts: List<TransportPort>
        get() {
            if (_linkedNetworks.isEmpty()) return ownTransportPorts
            return ownTransportPorts + _linkedNetworks.flatMap { linked ->
                linked.ownTransportPorts.filter { port -> hives.any { it.isInWorkRange(port.pos) } }
            }
        }

    val transportPortsByPos: Map<BlockPos, TransportPort>
        get() {
            if (_linkedNetworks.isEmpty()) return _ownTransportPortsByPos ?: ownTransportPorts.associateBy { it.pos }
                .also { _ownTransportPortsByPos = it }
            return transportPorts.associateBy { it.pos }
        }

    val dockPorts: List<DockPort>
        get() {
            if (_linkedNetworks.isEmpty()) return ownDockPorts
            return ownDockPorts + _linkedNetworks.flatMap { linked ->
                linked.ownDockPorts.filter { port -> hives.any { it.isInWorkRange(port.pos) } }
            }
        }

    val reservablePorts: List<Reservable<*>>
        get() {
            val visible = if (_linkedNetworks.isEmpty()) ownReservablePorts else ownReservablePorts + _linkedNetworks.flatMap { linked ->
                linked.ownReservablePorts.filter { port -> hives.any { it.isInWorkRange(port.pos) } }
            }
            return visible.filterIsInstance<Reservable<*>>()
        }

    /**
     * The aggregate operational range of all anchors in this network.
     */
    fun isInRange(pos: BlockPos): Boolean = anchors.any { topology.isOperationalRange(it, pos) }

    private val anchors: List<INetworkComponent>
        get() = _anchors ?: components.filter { topology.isAnchor(it) }.also { _anchors = it }

    fun canWorkOn(batch: TaskBatch): Boolean = when (batch.assignedNetworkId) {
        id -> true
        null -> batch.job.level == components.firstOrNull()?.world && isInRange(batch.targetPosition)
        else -> false
    }

    /**
     * Checks if any anchor is within range for logistics attachment.
     * Considers both block-based anchors (mechanical beehives) and portable beehives.
     */
    fun isInLogisticsRange(pos: BlockPos): Boolean {
        return components.any { c ->
            (c is BlockEntity || c is PortableBeeHive) && topology.isAnchor(c) && topology.isLogisticsRange(c, pos)
        }
    }

    /** The port to drop [stack] off at: highest priority first, then the one closest to [near]. */
    fun findDropOff(stack: ItemStack, beeHiveId: UUID? = null, near: BlockPos? = null): LogisticsPort? {
        return ports.filter {
            it.isValidForDropOff()
                    && (stack.isEmpty || it.testFilter(stack))
                    && (beeHiveId == null || it !is PortableBeeHive || it.id == beeHiveId)
        }.minWithOrNull(compareByDescending<LogisticsPort> { it.priority() }.thenBy { it.detour(near, null) })
    }

    fun findAvailableProvider(
        stack: ItemStack,
        excludeBeeId: UUID? = null,
        from: BlockPos? = null,
        to: BlockPos? = null,
    ): LogisticsPort? {
        return findAvailableProviders(stack, excludeBeeId, from, to).firstOrNull()
    }

    fun findAvailableProviders(
        stack: ItemStack,
        excludeBeeId: UUID? = null,
        from: BlockPos? = null,
        to: BlockPos? = null,
    ): List<LogisticsPort> {
        return ports.filter {
            it.isValidForPickup() && it.testFilter(stack) && it.hasAvailableItemStack(
                stack,
                excludeBeeId
            )
        }
            .sortedWith(compareByDescending<LogisticsPort> { it.priority() }.thenBy { it.detour(from, to) })
    }

    /**
     * A single [item] tool some port can hand out, worn or fresh: the most worn one that still lasts [uses] uses,
     * so half-used tools get used up first, or else the one that lasts longest.
     */
    fun findTool(item: Item, uses: Int = 1, excludeBeeId: UUID? = null): ItemStack? {
        val tools = ports.filter { it.isValidForPickup() }.distinct().flatMap { port ->
            port.storage()?.stacks().orEmpty()
                .filter { it.isUsableTool(item) }
                .map { it.copyWithCount(1) }
                .filter { port.testFilter(it) && port.hasAvailableItemStack(it, excludeBeeId) }
        }
        return tools.filter { it.usesLeft() >= uses }.minByOrNull { it.usesLeft() } ?: tools.maxByOrNull { it.usesLeft() }
    }

    private fun LogisticsPort.detour(from: BlockPos?, to: BlockPos?): Double =
        listOfNotNull(from, to).sumOf { sqrt(world.worldDistanceSqr(pos, it)) }

    fun findFluidProvider(fluid: FluidStack, excludeBeeId: UUID? = null): DockPort? {
        return dockPorts.filter { it.isValidForPickup() && it.testFilter(fluid) && it.hasAvailableFluid(fluid, excludeBeeId) }
            .maxByOrNull { it.priority() }
    }

    fun findFluidDropOff(fluid: FluidStack): DockPort? {
        return dockPorts.filter { it.isValidForDropOff() && it.testFilter(fluid) && it.canFill(fluid) }
            .maxByOrNull { it.priority() }
    }

    fun releaseReservations(beeId: UUID) {
        reservablePorts.forEach { it.releaseReservation(beeId) }
    }

    fun cleanupReservations(currentTick: Long) {
        reservablePorts.forEach { it.cleanupReservations(currentTick) }
    }

    fun clearReservations() {
        reservablePorts.forEach { it.clearReservations() }
    }

    /** Whether bees from [hive] can work at [pos]. */
    fun canReach(hive: BeeHive, pos: BlockPos): Boolean = topology.isOperationalRange(hive, pos)

    fun canConnect(component: INetworkComponent): Boolean {
        if (components.isEmpty()) {
            CreateBuzzyBeez.debug { "[NET] canConnect: network $id is EMPTY → true" }
            return true
        }
        val firstComp = components.first()
        if (component.world != firstComp.world) return false
        if (!topology.canShareNetwork(component, firstComp)) return false

        val isAnchor = topology.isAnchor(component)
        if (isAnchor) {
            if (components.none { topology.isAnchor(it) }) return true
            return components.any { other -> topology.isAnchor(other) && topology.canConnectAnchors(component, other) }
        }

        val inRange = isInLogisticsRange(component.pos)
        CreateBuzzyBeez.debug { "[NET] canConnect: isInLogisticsRange=$inRange for port at ${component.pos}" }
        return inRange
    }

    private fun anchorsConnected(c1: INetworkComponent, c2: INetworkComponent): Boolean =
        topology.canConnectAnchors(c1, c2)

    fun addComponent(component: INetworkComponent) {
        if (components.add(component)) {
            invalidateComponentCaches()
            if (level == null) level = component.world
            component.networkId = id
            component.sync()
        }
    }

    /**
     * Adds a component without setting its networkId or syncing.
     * Used on the client where the networkId is already set by the server.
     */
    fun addComponentClient(component: INetworkComponent) {
        if (components.add(component)) {
            invalidateComponentCaches()
            if (level == null) level = component.world
        }
    }

    fun removeComponent(component: INetworkComponent) {
        if (components.remove(component)) {
            invalidateComponentCaches()
        }
    }

    fun merge(other: BeeNetwork) {
        other.components.forEach { addComponent(it) }
        other.components.clear()
        other.invalidateComponentCaches()
    }

    /**
     * Performs a graph traversal to detect if the network has split.
     */
    fun split(): List<BeeNetwork> {
        val anchors = components.filter { topology.isAnchor(it) }.toMutableList()
        if (anchors.isEmpty()) return emptyList()

        val newNetworks = mutableListOf<BeeNetwork>()

        while (anchors.isNotEmpty()) {
            val start = anchors.removeAt(0)
            val group = mutableSetOf(start)
            val toProcess = mutableListOf(start)

            while (toProcess.isNotEmpty()) {
                val current = toProcess.removeAt(0)
                val neighbors = anchors.filter { anchorsConnected(current, it) }
                for (neighbor in neighbors) {
                    group.add(neighbor)
                    anchors.remove(neighbor)
                    toProcess.add(neighbor)
                }
            }

            if (newNetworks.isEmpty() && group.size == components.count { topology.isAnchor(it) }) {
                val nonAnchors = components.filter { !topology.isAnchor(it) }
                for (c in nonAnchors) {
                    if (!group.any { topology.isOperationalRange(it, c.pos) }) {
                        components.remove(c)
                        c.orphan()
                    }
                }
                invalidateComponentCaches()
                return listOf(this)
            }

            val newNetwork = if (newNetworks.isEmpty()) this else BeeNetwork()
            newNetwork.components.clear()
            group.forEach { newNetwork.addComponent(it) }

            val remaining = components.filter { !topology.isAnchor(it) && !newNetwork.components.contains(it) }
            for (c in remaining) {
                if (group.any { topology.isOperationalRange(it, c.pos) }) {
                    newNetwork.addComponent(c)
                }
            }

            newNetworks.add(newNetwork)
        }

        return newNetworks
    }
}
