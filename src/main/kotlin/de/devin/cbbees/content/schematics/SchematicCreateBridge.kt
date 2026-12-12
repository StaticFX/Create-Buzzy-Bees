package de.devin.cbbees.content.schematics

import com.simibubi.create.AllDataComponents
import com.simibubi.create.AllBlocks
import com.simibubi.create.AllItems
import com.simibubi.create.content.schematics.SchematicPrinter
import com.simibubi.create.content.schematics.requirement.ItemRequirement
import com.simibubi.create.content.schematics.requirement.ItemRequirement.ItemUseType
import com.simibubi.create.foundation.utility.BlockHelper
import com.simibubi.create.content.kinetics.belt.BeltBlock
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity
import com.simibubi.create.content.kinetics.belt.BeltPart
import de.devin.cbbees.CreateBuzzyBeez
import de.devin.cbbees.config.CBBeesConfig
import de.devin.cbbees.content.bee.server.BeeType
import de.devin.cbbees.content.bee.server.ServerBeeData
import de.devin.cbbees.content.domain.action.impl.PlaceEntityAction
import de.devin.cbbees.content.domain.action.impl.PlaceEntityAction.Companion.hasMatching
import de.devin.cbbees.content.domain.job.BeeJob
import de.devin.cbbees.content.domain.task.BeeTask
import de.devin.cbbees.content.domain.task.TaskBatch
import de.devin.cbbees.util.ServerTickScheduler
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.RotatedPillarBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.neoforged.neoforge.fluids.FluidStack
import de.devin.cbbees.util.ServerSide

/**
 * Handler that bridges Create's schematic system with our bee task system.
 *
 * This utility class is responsible for:
 * - Loading Create's `.nbt` schematic files into a [SchematicPrinter].
 * - Iterating through the schematic's volume and identifying blocks that need to be placed.
 * - Generating [BeeTask] objects that represent construction actions.
 * - Identifying item requirements for each block using Create's [ItemRequirement] API.
 * - Providing utilities for area deconstruction task generation.
 */
@ServerSide
class SchematicCreateBridge(
    private val level: Level,
    private val buildMode: BuildMode = BuildModes.REPLACE,
) {
    private val printer = SchematicPrinter()
    private var isLoaded = false
    private var schematicStack: ItemStack = ItemStack.EMPTY
    private val handledPositions = mutableSetOf<BlockPos>()
    /** Entities that wear a tool down, by tools, waiting to be grouped into runs; see [addToolRuns]. */
    private val toolEntities = mutableMapOf<List<Item>, MutableList<PlaceEntityAction>>()

    /**
     * Load a schematic from an ItemStack (Create's SchematicItem)
     * @param blueprint The schematic item stack
     * @return true if loaded successfully
     */
    fun loadSchematic(blueprint: ItemStack): Boolean {
        if (blueprint.isEmpty) {
            CreateBuzzyBeez.LOGGER.warn("Cannot load empty schematic")
            return false
        }

        // Check if this is a valid schematic item
        if (!blueprint.has(AllDataComponents.SCHEMATIC_FILE)) {
            CreateBuzzyBeez.LOGGER.warn("ItemStack is not a valid schematic")
            return false
        }

        // Check if schematic is deployed (has anchor position)
        if (blueprint.getOrDefault(AllDataComponents.SCHEMATIC_DEPLOYED, false) == false) {
            CreateBuzzyBeez.LOGGER.warn("Schematic is not deployed - place it in the world first")
            return false
        }

        try {
            printer.loadSchematic(blueprint, level, true)

            if (printer.isErrored) {
                CreateBuzzyBeez.LOGGER.error("Failed to load schematic - printer reported error")
                return false
            }

            if (printer.isWorldEmpty) {
                CreateBuzzyBeez.LOGGER.warn("Schematic is empty")
                return false
            }

            schematicStack = blueprint.copy()
            isLoaded = true
            CreateBuzzyBeez.debug { "Schematic loaded successfully" }
            return true

        } catch (e: Exception) {
            CreateBuzzyBeez.LOGGER.error("Exception loading schematic: ${e.message}")
            return false
        }
    }

    /**
     * Generate all placement tasks from the loaded schematic.
     *
     * Uses a two-pass priority system mirroring Create's SchematiCannon:
     * 1. **Normal blocks** (high priority): Solid support blocks placed bottom-up.
     * 2. **Deferred blocks** (low priority): Brittle/dependent blocks placed after supports.
     *
     * Special handling:
     * - Multi-block duplicates (upper door halves, bed heads) are skipped.
     * - Belt placement mirrors SchematiCannon: middle segments are ignored, and the controller
     *   segment triggers a single belt-placement action that uses [BeltConnectorItem.createBelts]
     *   and reapplies casing/cover data from the schematic.
     *
     * @param job The job to assign the tasks to
     * @return List of TaskBatches for building the schematic
     */
    /**
     * Generates build tasks synchronously (blocking). Used for small schematics.
     */
    fun generateBuildTasks(job: BeeJob): List<TaskBatch> {
        if (!isLoaded) {
            CreateBuzzyBeez.LOGGER.warn("No schematic loaded")
            return emptyList()
        }

        handledPositions.clear()
        toolEntities.clear()
        val batches = mutableListOf<TaskBatch>()
        var processed = 0

        while (printer.isLoaded && !printer.isErrored && printer.advanceCurrentPos()) {
            processed++
            processCurrentBlock(job, batches)
        }

        addToolRuns(job, batches)
        return batches
    }

    /**
     * Generates build tasks spread across multiple server ticks.
     *
     * Processes blocks until [budgetMs] is spent each tick
     * and invokes [onComplete] with the final batch list when done. This prevents
     * the server from freezing on large schematics.
     *
     * @param job the parent job
     * @param budgetMs milliseconds of server time to spend per tick
     * @param onComplete called when all blocks are processed
     */
    fun generateBuildTasksAsync(
        job: BeeJob,
        budgetMs: Double,
        onComplete: (List<TaskBatch>) -> Unit,
    ) {
        if (!isLoaded) {
            CreateBuzzyBeez.LOGGER.warn("No schematic loaded")
            onComplete(emptyList())
            return
        }

        handledPositions.clear()
        toolEntities.clear()
        val batches = mutableListOf<TaskBatch>()

        fun processChunk() {
            val deadline = deadlineAfter(budgetMs)
            var blocksThisChunk = 0
            var hasMore = true
            while (System.nanoTime() < deadline) {
                if (!printer.isLoaded || printer.isErrored || !printer.advanceCurrentPos()) {
                    hasMore = false
                    break
                }
                blocksThisChunk++
                processCurrentBlock(job, batches)
            }

            if (hasMore) {
                ServerTickScheduler.nextTick { processChunk() }
            } else {
                addToolRuns(job, batches)
                onComplete(batches)
            }
        }

        ServerTickScheduler.nextTick { processChunk() }
    }

    /** Processes the printer's current block position into a task batch. */
    private fun processCurrentBlock(job: BeeJob, batches: MutableList<TaskBatch>) {
        if (!printer.shouldPlaceCurrent(level)) return

        val requirement = printer.currentRequirement
        val items = getItemsFromRequirement(requirement)

        printer.handleCurrentTarget({ pos, schematicState, schematicBlockEntity ->
            val existing = level.getBlockState(pos)
            if (schematicState == null || schematicState.isAir) {
                if (buildMode.clearsEmptySpots) clearSpot(pos, existing, job, batches)
                return@handleCurrentTarget
            }
            if (handledPositions.contains(pos)) return@handleCurrentTarget

            val substitute = SchematicSubstitutes.of(pos, schematicState, schematicBlockEntity)
            if (substitute != null && existing == schematicState) return@handleCurrentTarget
            substitute?.finish?.let { finish ->
                batches.add(TaskBatch(listOf(BeeTask(finish, job)), job, finish.pos, BlockPlacementClassifier.FINISHING_PHASE))
            }
            val state = substitute?.state ?: schematicState
            val blockEntity = schematicBlockEntity.takeIf { substitute == null }

            if (state.fluidState.isSource) handleFluid(pos, state, job, batches)
            if (BlockPlacementClassifier.shouldSkipBlock(state)) return@handleCurrentTarget
            if (existing == BlockPlacementClassifier.withoutFluid(state)) return@handleCurrentTarget
            if (requirement.isInvalid) return@handleCurrentTarget
            if (BuildModes.isOccupied(existing) && !buildMode.replacesBlocks) return@handleCurrentTarget
            clearSpot(pos, existing, job, batches)

            if (AllBlocks.BELT.has(state)) {
                handleBeltPlacement(pos, state, blockEntity as? BeltBlockEntity, job, batches)
            } else {
                handleRegularBlock(pos, state, blockEntity, items, job, batches)
            }
        }, { _, entity -> handleEntity(entity, requirement, job, batches) })
    }

    private fun handleEntity(entity: Entity, requirement: ItemRequirement, job: BeeJob, batches: MutableList<TaskBatch>) {
        if (requirement.isInvalid || level.hasMatching(entity)) return
        val (toolRequirements, itemRequirements) = requirement.requiredItems.partition { it.usage == ItemUseType.DAMAGE }
        val tools = toolRequirements.map { it.stack.item }.distinct()
        val action = PlaceEntityAction.of(entity, itemRequirements.map(::stackFor), tools) ?: return

        if (tools.isEmpty()) {
            batches.add(TaskBatch(listOf(BeeTask(action, job)), job, action.pos, BlockPlacementClassifier.ENTITY_PLACEMENT_PHASE))
        } else {
            toolEntities.getOrPut(tools, ::mutableListOf) += action
        }
    }

    /**
     * Tools like Super Glue lose one use per entity, like on the Schematicannon, instead of being used up.
     * A bee takes one tool along for up to [TOOL_USES_PER_RUN] entities, then brings it back to storage.
     */
    private fun addToolRuns(job: BeeJob, batches: MutableList<TaskBatch>) {
        toolEntities.values.forEach { actions ->
            actions.sortedWith(compareBy({ it.pos.y }, { it.pos.x }, { it.pos.z }))
                .chunked(TOOL_USES_PER_RUN)
                .forEach { run ->
                    val tasks = run.map { BeeTask(it, job) } + BeeTask.dropOff(fallbackPos = run.last().pos, job = job)
                    batches.add(TaskBatch(tasks, job, run.first().pos, BlockPlacementClassifier.ENTITY_PLACEMENT_PHASE))
                }
        }
        toolEntities.clear()
    }

    private fun clearSpot(pos: BlockPos, existing: BlockState, job: BeeJob, batches: MutableList<TaskBatch>) {
        if (!BuildModes.isOccupied(existing) || existing.getDestroySpeed(level, pos) < 0) return
        batches.add(removalBatch(pos, existing, level.maxBuildHeight, job))
    }

    /**
     * Prepares block entity data for placement using Create's safe NBT processing.
     */
    private fun prepareBlockEntityData(state: BlockState, blockEntity: BlockEntity?): net.minecraft.nbt.CompoundTag? {
        if (blockEntity == null) return null
        return BlockHelper.prepareBlockEntityData(blockEntity.level ?: level, state, blockEntity)
    }

    /**
     * Generate removal tasks for an area
     * @param corner1 First corner of the area
     * @param corner2 Second corner of the area
     * @param job The job to assign the tasks to
     * @return List of TaskBatches for removing blocks in the area
     */
    fun generateRemovalTasks(
        corner1: BlockPos,
        corner2: BlockPos,
        job: BeeJob,
    ): List<TaskBatch> {
        val batches = mutableListOf<TaskBatch>()
        val positions = buildRemovalPositions(corner1, corner2)

        positions.forEach { pos ->
            processRemovalBlock(pos, maxOf(corner1.y, corner2.y), job, batches)
        }

        return batches
    }

    /**
     * Generates removal tasks spread across multiple server ticks.
     *
     */
    fun generateRemovalTasksAsync(
        corner1: BlockPos,
        corner2: BlockPos,
        job: BeeJob,
        budgetMs: Double,
        onComplete: (List<TaskBatch>) -> Unit,
    ) = generateRemovalTasksAsync(buildRemovalPositions(corner1, corner2), job, budgetMs, onComplete)

    fun generateRemovalTasksAsync(
        positions: List<BlockPos>,
        job: BeeJob,
        budgetMs: Double,
        onComplete: (List<TaskBatch>) -> Unit,
    ) {
        val batches = mutableListOf<TaskBatch>()
        val ordered = positions.sortedByDescending { it.y }
        val maxY = ordered.firstOrNull()?.y ?: 0
        val total = ordered.size
        var index = 0

        fun processChunk() {
            val deadline = deadlineAfter(budgetMs)
            while (index < total && System.nanoTime() < deadline) {
                processRemovalBlock(ordered[index], maxY, job, batches)
                index++
            }
            if (index < total) {
                ServerTickScheduler.nextTick { processChunk() }
            } else {
                onComplete(batches)
            }
        }

        ServerTickScheduler.nextTick { processChunk() }
    }

    // ── Pickup (item collection) ──

    /**
     * Scans the area between [corner1] and [corner2] for loose [ItemEntity] objects
     * and creates pickup + drop-off task batches grouped by position.
     */
    data class PickupResult(val batches: List<TaskBatch>, val totalItems: Int)

    fun generatePickupBatches(corner1: BlockPos, corner2: BlockPos, job: BeeJob): PickupResult {
        val minPos = BlockPos(minOf(corner1.x, corner2.x), minOf(corner1.y, corner2.y), minOf(corner1.z, corner2.z))
        val maxPos = BlockPos(maxOf(corner1.x, corner2.x), maxOf(corner1.y, corner2.y), maxOf(corner1.z, corner2.z))
        val bounds = net.minecraft.world.phys.AABB(
            minPos.x.toDouble(), minPos.y.toDouble(), minPos.z.toDouble(),
            maxPos.x + 1.0, maxPos.y + 1.0, maxPos.z + 1.0,
        )
        val items = level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity::class.java, bounds) { it.isAlive }
        if (items.isEmpty()) return PickupResult(emptyList(), 0)

        val totalItems = items.sumOf { it.item.count }
        val piles = items.groupBy { BlockPos.containing(it.position()) }
        val batches = piles.map { (pos, _) ->
            val pickupTask = BeeTask.pickup(pos = pos, job = job)
            val dropOffTask = BeeTask.dropOff(fallbackPos = pos, job = job)
            TaskBatch(listOf(pickupTask, dropOffTask), job, pos, beeType = BeeType.TRANSPORT)
        }
        return PickupResult(batches, totalItems)
    }

    private fun buildRemovalPositions(corner1: BlockPos, corner2: BlockPos): List<BlockPos> {
        val minX = minOf(corner1.x, corner2.x); val maxX = maxOf(corner1.x, corner2.x)
        val minY = minOf(corner1.y, corner2.y); val maxY = maxOf(corner1.y, corner2.y)
        val minZ = minOf(corner1.z, corner2.z); val maxZ = maxOf(corner1.z, corner2.z)

        return buildList {
            for (y in maxY downTo minY)
                for (x in minX..maxX)
                    for (z in minZ..maxZ)
                        add(BlockPos(x, y, z))
        }
    }

    private fun processRemovalBlock(pos: BlockPos, maxY: Int, job: BeeJob, batches: MutableList<TaskBatch>) {
        val state = level.getBlockState(pos)
        if (state.block is LiquidBlock && !state.fluidState.isSource) return
        if (!state.isAir && state.getDestroySpeed(level, pos) >= 0) {
            batches.add(removalBatch(pos, state, maxY, job))
        }
    }

    /**
     * Get the anchor position of the loaded schematic
     */
    fun getAnchor(): BlockPos? {
        return if (isLoaded) printer.anchor else null
    }

    /**
     * Convert Create's ItemRequirement to a list of ItemStacks
     */
    private fun getItemsFromRequirement(requirement: ItemRequirement): List<ItemStack> {
        if (requirement.isInvalid) return emptyList()

        return requirement.requiredItems.map(::stackFor)
    }

    /**
     * Mirrors Create's matching: only StrictNbtStackRequirement compares components.
     * Plain StackRequirements (e.g. a configured list filter) accept any stack of the item,
     * the configuration itself is restored from the block entity tag on placement.
     */
    private fun stackFor(requirement: ItemRequirement.StackRequirement): ItemStack {
        val stack = requirement.stack
        return if (requirement is ItemRequirement.StrictNbtStackRequirement) stack.copy() else ItemStack(stack.item, stack.count)
    }


    private fun handleRegularBlock(
        pos: BlockPos,
        state: BlockState,
        blockEntity: BlockEntity?,
        items: List<ItemStack>,
        job: BeeJob,
        batches: MutableList<TaskBatch>
    ) {
        val priority = BlockPlacementClassifier.calculatePriority(pos, state)
        val tag = prepareBlockEntityData(state, blockEntity)
        val buildTask = BeeTask.place(
            pos = pos,
            state = state,
            items = items,
            priority = priority,
            tag = tag,
            job = job
        )

        batches.add(TaskBatch(listOf(buildTask), job, buildTask.targetPos, BlockPlacementClassifier.PLACEMENT_PHASE))
    }

    private fun handleFluid(pos: BlockPos, state: BlockState, job: BeeJob, batches: MutableList<TaskBatch>) {
        val fluid = FluidStack(state.fluidState.type, ServerBeeData.FLUID_CAPACITY)
        val task = BeeTask.placeFluid(pos, fluid, BlockPlacementClassifier.calculatePriority(pos, state), job)
        batches.add(TaskBatch(listOf(task), job, pos, BlockPlacementClassifier.FLUID_PLACEMENT_PHASE))
    }

    private fun handleBeltPlacement(
        pos: BlockPos,
        state: BlockState,
        beltBE: BeltBlockEntity?,
        job: BeeJob,
        batches: MutableList<TaskBatch>
    ) {
        if (beltBE == null || !beltBE.isController) return

        val beltWorld = beltBE.level ?: level
        val controllerPos = beltBE.controller ?: pos
        val chain = BeltBlock.getBeltChain(beltWorld, controllerPos)
        if (chain.isEmpty()) return

        val beltAxis = state.getValue(BeltBlock.HORIZONTAL_FACING).axis

        val startDir = chain.getOrNull(1)?.let { it.subtract(chain.first()) }
        val endDir = chain.getOrNull(chain.size - 1)?.let { last ->
            chain.getOrNull(chain.size - 2)?.let { prev -> last.subtract(prev) }
        }

        val startShaftPos = startDir?.let { chain.first() }
        val endShaftPos = endDir?.let { chain.last() }

        val chainStates = chain.map { beltWorld.getBlockState(it) }
        val casings = mutableListOf<BeltBlockEntity.CasingType>()
        val covers = mutableListOf<Boolean>()
        chain.forEach { chainPos ->
            val segment = beltWorld.getBlockEntity(chainPos) as? BeltBlockEntity
            casings.add(segment?.casing ?: BeltBlockEntity.CasingType.NONE)
            covers.add(segment?.covered ?: false)
        }

        val priority = BlockPlacementClassifier.calculatePriority(pos, state)
        val startItems = mutableListOf<ItemStack>()
        val endItems = mutableListOf<ItemStack>()

        val startShaftTask = startShaftPos?.let { shaftPos ->
            createShaftTaskIfPresent(beltWorld, shaftPos, beltAxis, priority, job, startItems)
        }

        val endShaftTask = endShaftPos?.let { shaftPos ->
            createShaftTaskIfPresent(beltWorld, shaftPos, beltAxis, priority, job, endItems)
        }

        // Create shaft tasks for middle pulley positions (shafts inside belts)
        // BeltConnectorItem.createBelts checks for existing shafts at middle positions
        // and converts them to PULLEY parts — we need to place those shafts first
        val middleShaftTasks = mutableListOf<BeeTask>()
        for (i in 1 until chain.size - 1) {
            val chainPos = chain[i]
            val chainState = chainStates[i]
            if (AllBlocks.BELT.has(chainState)
                && chainState.hasProperty(BeltBlock.PART)
                && chainState.getValue(BeltBlock.PART) == BeltPart.PULLEY
            ) {
                val pulleyItems = mutableListOf<ItemStack>()
                val shaftTask = createShaftTaskIfPresent(beltWorld, chainPos, beltAxis, priority, job, pulleyItems)
                if (shaftTask != null) {
                    middleShaftTasks.add(shaftTask)
                }
            }
        }

        val beltItem = ItemStack(AllItems.BELT_CONNECTOR.get(), 1)

        val buildTask = BeeTask.belt(
            controllerPos = chain.first(),
            endPos = chain.last(),
            chain = chain,
            chainStates = chainStates,
            casings = casings,
            covers = covers,
            items = listOf(beltItem),
            priority = priority,
            job = job
        )

        val tasksInBatch = listOfNotNull(startShaftTask, endShaftTask) + middleShaftTasks + buildTask

        handledPositions.addAll(chain)
        if (startShaftTask != null) startShaftPos.let(handledPositions::add)
        if (endShaftTask != null) endShaftPos.let(handledPositions::add)

        batches.add(TaskBatch(tasksInBatch, job, buildTask.targetPos, BlockPlacementClassifier.PLACEMENT_PHASE))
    }

    private fun createShaftTaskIfPresent(
        beltWorld: Level,
        shaftPos: BlockPos,
        beltAxis: Direction.Axis,
        priority: Int,
        job: BeeJob,
        itemCollector: MutableList<ItemStack>
    ): BeeTask? {
        val existingState = beltWorld.getBlockState(shaftPos)
        val baseShaftState = if (AllBlocks.SHAFT.has(existingState)) existingState else AllBlocks.SHAFT.defaultState

        val shaftAxis = when (beltAxis) {
            Direction.Axis.X -> Direction.Axis.Z
            Direction.Axis.Z -> Direction.Axis.X
            else -> beltAxis
        }

        val shaftState = baseShaftState.setValue(RotatedPillarBlock.AXIS, shaftAxis)
        if (!AllBlocks.SHAFT.has(shaftState)) return null

        val shaftItem = ItemStack(shaftState.block)
        if (!shaftItem.isEmpty) itemCollector.add(shaftItem)

        val shaftTag = prepareBlockEntityData(shaftState, beltWorld.getBlockEntity(shaftPos))
        return BeeTask.place(
            pos = shaftPos,
            state = shaftState,
            items = itemCollector,
            priority = priority,
            tag = shaftTag,
            job = job
        )
    }

    companion object {
        /** Entities one bee works through with a single tool before bringing it back. */
        private const val TOOL_USES_PER_RUN = 16

        private fun deadlineAfter(budgetMs: Double) = System.nanoTime() + (budgetMs * 1_000_000).toLong()

        fun removalBatch(pos: BlockPos, state: BlockState, maxY: Int, job: BeeJob): TaskBatch {
            val priority = BlockPlacementClassifier.calculateRemovalPriority(pos, state, maxY)
            val removeTask = BeeTask.remove(pos = pos, priority = priority, job = job)
            val tasks = if (CBBeesConfig.beePickupItems.get()) {
                listOf(removeTask, BeeTask.dropOff(fallbackPos = pos, priority = priority, job = job))
            } else {
                listOf(removeTask)
            }
            return TaskBatch(tasks, job, pos, BlockPlacementClassifier.removalPhase(state))
        }

    }
}
