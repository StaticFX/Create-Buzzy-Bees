package de.devin.cbbees.content.domain.action.impl

import de.devin.cbbees.content.bee.server.BeeWorker
import de.devin.cbbees.content.domain.action.BeeAction
import de.devin.cbbees.content.domain.action.ItemConsumingAction
import de.devin.cbbees.content.domain.action.ToolUsingAction
import de.devin.cbbees.content.upgrades.BeeContext
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import kotlin.jvm.optionals.getOrNull

/**
 * Spawns an entity saved in a schematic, such as Super Glue, an item frame or an armor stand,
 * the way Create's Schematicannon does once all blocks are placed.
 * [requiredItems] are used up, [tools] like Super Glue only lose one use.
 *
 * Nothing is spawned if the same entity is already there, so rebuilding a schematic doesn't duplicate it.
 */
class PlaceEntityAction(
    override val pos: BlockPos,
    val entityTag: CompoundTag,
    override val requiredItems: List<ItemStack> = emptyList(),
    override val tools: List<Item> = emptyList(),
) : BeeAction, ItemConsumingAction, ToolUsingAction {

    /** Entities don't change any blocks, so there's nothing to record for undo or built schematics. */
    override val changedPositions: List<BlockPos> get() = emptyList()

    override fun execute(level: Level, worker: BeeWorker, context: BeeContext): Boolean {
        val entity = EntityType.create(entityTag, level).getOrNull() ?: return true
        if (level.hasMatching(entity)) return true
        if (!hasTools(worker) || !consumeItems(worker)) return false
        useTools(worker)

        level.addFreshEntity(entity)
        if (level is ServerLevel) {
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, entity.x, entity.y + 0.5, entity.z, 4, 0.3, 0.3, 0.3, 0.0)
        }
        return true
    }

    fun save(registries: HolderLookup.Provider) = CompoundTag().apply {
        put("Pos", NbtUtils.writeBlockPos(pos))
        put("Entity", entityTag.copy())
        put("RequiredItems", ListTag().apply { requiredItems.forEach { add(it.save(registries)) } })
        put("Tools", ListTag().apply { tools.forEach { add(StringTag.valueOf(BuiltInRegistries.ITEM.getKey(it).toString())) } })
    }

    companion object {
        private const val SAME_SPOT = 1.0E-4

        /** Saves [entity] without its UUID, so every spawn gets a fresh one. */
        fun of(entity: Entity, requiredItems: List<ItemStack>, tools: List<Item> = emptyList()): PlaceEntityAction? {
            val tag = CompoundTag()
            if (!entity.save(tag)) return null
            tag.remove("UUID")
            return PlaceEntityAction(entity.blockPosition(), tag, requiredItems, tools)
        }

        /** Whether an entity of the same type already covers the same area as [entity]. */
        fun Level.hasMatching(entity: Entity): Boolean {
            val box = entity.boundingBox
            return getEntities(entity.type, box.inflate(SAME_SPOT)) { existing ->
                existing.isAlive
                    && existing.position().distanceToSqr(entity.position()) < SAME_SPOT
                    && existing.boundingBox.minPosition.distanceToSqr(box.minPosition) < SAME_SPOT
                    && existing.boundingBox.maxPosition.distanceToSqr(box.maxPosition) < SAME_SPOT
            }.isNotEmpty()
        }

        fun load(tag: CompoundTag, registries: HolderLookup.Provider): PlaceEntityAction? {
            val pos = NbtUtils.readBlockPos(tag, "Pos").getOrNull() ?: return null
            val items = tag.getList("RequiredItems", Tag.TAG_COMPOUND.toInt()).mapNotNull { element ->
                ItemStack.parse(registries, element).getOrNull()
            }
            val tools = tag.getList("Tools", Tag.TAG_STRING.toInt()).mapNotNull { element ->
                ResourceLocation.tryParse(element.asString)?.let(BuiltInRegistries.ITEM::getOptional)?.getOrNull()
            }
            return PlaceEntityAction(pos, tag.getCompound("Entity"), items, tools)
        }
    }
}
