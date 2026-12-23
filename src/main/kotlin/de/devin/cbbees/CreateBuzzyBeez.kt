package de.devin.cbbees

import com.simibubi.create.foundation.data.CreateRegistrate
import com.simibubi.create.foundation.item.ItemDescription
import com.simibubi.create.foundation.item.KineticStats
import com.simibubi.create.foundation.item.TooltipModifier
import de.devin.cbbees.compat.ae2.AE2Compat
import de.devin.cbbees.content.admin.BeeAdminCommand
import de.devin.cbbees.content.bee.debug.BeeDebugCommand
import de.devin.cbbees.compat.immersiveengineering.ImmersiveEngineeringCompat
import de.devin.cbbees.compat.refinedstorage.RefinedStorageCompat
import de.devin.cbbees.compat.sable.SableCompat
import de.devin.cbbees.compat.sable.SubLevelNetworkTracker
import de.devin.cbbees.blocks.AllBlocks
import de.devin.cbbees.config.CBBeesClientConfig
import de.devin.cbbees.config.CBBeesConfig
import de.devin.cbbees.content.logistics.ports.PortPartialModels
import de.devin.cbbees.content.backpack.client.CCRClientEvents
import de.devin.cbbees.content.backpack.client.BeeNetworkClientEvents
import de.devin.cbbees.content.bee.client.BeeClientTracker
import de.devin.cbbees.content.planner.client.MasterPlannerClientEvents
import de.devin.cbbees.content.planner.client.PlannerClientEvents
import de.devin.cbbees.content.planner.client.MasterPlannerDecorator
import de.devin.cbbees.content.beehive.client.BeehiveRangeHandler
import de.devin.cbbees.content.domain.network.client.NetworkHighlightHandler
import de.devin.cbbees.content.logistics.transport.client.CargoPortLinkRenderer
import de.devin.cbbees.content.schematics.client.ConstructPrompt
import de.devin.cbbees.content.schematics.client.ConstructionPlannerClientEvents
import de.devin.cbbees.content.schematics.client.ConstructionPlannerHUD
import de.devin.cbbees.content.schematics.client.ConstructionRenderer
import de.devin.cbbees.content.schematics.client.JobLookOverlay
import de.devin.cbbees.content.schematics.client.SharedSchematicClientCommand
import de.devin.cbbees.content.domain.events.PlayerTickEvent
import de.devin.cbbees.content.domain.history.client.JobHistoryClientEvents
import de.devin.cbbees.content.drone.client.DroneRangeRenderer
import de.devin.cbbees.content.drone.client.DroneViewClientEvents
import de.devin.cbbees.content.drone.client.DroneViewHUD
import de.devin.cbbees.content.zapper.client.ZapperOutlineRenderer
import de.devin.cbbees.content.schematics.external.CreateModSchematicSource
import de.devin.cbbees.content.schematics.external.ExternalSchematicSource
import de.devin.cbbees.datagen.CCRDatagen
import de.devin.cbbees.items.AllItems
import de.devin.cbbees.network.AllPackets
import de.devin.cbbees.network.CCRServerEvents
import de.devin.cbbees.ponder.CBBPonderPlugin
import de.devin.cbbees.registry.AllBlockEntityTypes
import de.devin.cbbees.registry.AllDataComponents
import de.devin.cbbees.registry.AllCBeesFanProcessingTypes
import de.devin.cbbees.registry.AllEffects
import de.devin.cbbees.registry.AllEntityTypes
import de.devin.cbbees.registry.AllKeys
import de.devin.cbbees.registry.AllMenuTypes
import de.devin.cbbees.tabs.AllCreativeModeTabs
import net.neoforged.neoforge.capabilities.Capabilities
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent
import net.createmod.catnip.lang.FontHelper
import net.createmod.ponder.foundation.PonderIndex
import net.minecraft.resources.ResourceLocation
import net.neoforged.fml.ModLoadingContext
import net.neoforged.fml.common.Mod
import net.neoforged.fml.config.ModConfig
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent
import net.neoforged.neoforge.client.event.RegisterItemDecorationsEvent
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent
import net.neoforged.neoforge.client.gui.VanillaGuiLayers
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.data.event.GatherDataEvent
import net.neoforged.neoforge.event.RegisterCommandsEvent
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.Logger
import thedarkcolour.kotlinforforge.neoforge.forge.MOD_BUS

/**
 * Main mod class.
 *
 * An example for blocks is in the `blocks` package of this mod.
 */
@Mod(CreateBuzzyBeez.ID)
object CreateBuzzyBeez {
    const val ID = "cbbees"
    const val MOD_VERSION = "1.1.0"

    val REGISTRATE: CreateRegistrate = CreateRegistrate.create(ID)
        .setTooltipModifierFactory { item ->
            ItemDescription.Modifier(item, FontHelper.Palette.STANDARD_CREATE)
                .andThen(TooltipModifier.mapNull(KineticStats.create(item)))
        }

    // the logger for our mod
    val LOGGER: Logger = LogManager.getLogger(ID)

    /** Logs [message] only when the [CBBeesConfig.debugLogging] server option is on. */
    inline fun debug(message: () -> String) {
        if (CBBeesConfig.SPEC.isLoaded && CBBeesConfig.debugLogging.get()) LOGGER.info(message())
    }

    init {
        ModLoadingContext.get().activeContainer.registerConfig(ModConfig.Type.SERVER, CBBeesConfig.SPEC)
        ModLoadingContext.get().activeContainer.registerConfig(ModConfig.Type.CLIENT, CBBeesClientConfig.SPEC)

        REGISTRATE.registerEventListeners(MOD_BUS)

        AllDataComponents.register(MOD_BUS)
        AllCreativeModeTabs.register()
        REGISTRATE.setCreativeTab(AllCreativeModeTabs.BASE_MOD_TAB)
        AllBlocks.register()
        AllItems.register()
        AllEntityTypes.register()
        AllBlockEntityTypes.register()
        AllMenuTypes.register()
        AllEffects.register()
        de.devin.cbbees.registry.AllCBeesRecipeTypes.register(MOD_BUS)
        AllCBeesFanProcessingTypes.register(MOD_BUS)

        MOD_BUS.addListener<RegisterPayloadHandlersEvent> {
            AllPackets.register(it)
        }

        MOD_BUS.addListener<net.neoforged.neoforge.event.RegisterGameTestsEvent> { event ->
            LOGGER.info("[cbbees] Registering game tests...")
            de.devin.cbbees.gametest.CBBeesGameTests.onRegisterGameTests(event)
        }

        if (net.neoforged.fml.loading.FMLEnvironment.dist.isClient) {
            PortPartialModels.init()
            MOD_BUS.register(CCRClientEvents::class.java)
            NeoForge.EVENT_BUS.register(BeeNetworkClientEvents::class.java)
            NeoForge.EVENT_BUS.register(PlannerClientEvents::class.java)
            NeoForge.EVENT_BUS.register(ConstructionPlannerClientEvents::class.java)
            NeoForge.EVENT_BUS.addListener<RegisterClientCommandsEvent> { SharedSchematicClientCommand.register(it.dispatcher) }
            NeoForge.EVENT_BUS.register(BeeClientTracker::class.java)
            NeoForge.EVENT_BUS.register(de.devin.cbbees.content.bee.client.BeeWorldRenderer::class.java)
            NeoForge.EVENT_BUS.register(BeehiveRangeHandler::class.java)
            NeoForge.EVENT_BUS.register(NetworkHighlightHandler::class.java)
            NeoForge.EVENT_BUS.register(ConstructionRenderer::class.java)
            NeoForge.EVENT_BUS.register(ConstructPrompt::class.java)
            NeoForge.EVENT_BUS.register(CargoPortLinkRenderer::class.java)
            NeoForge.EVENT_BUS.register(ZapperOutlineRenderer::class.java)
            NeoForge.EVENT_BUS.register(DroneViewClientEvents::class.java)
            NeoForge.EVENT_BUS.register(DroneRangeRenderer::class.java)
            NeoForge.EVENT_BUS.register(MasterPlannerClientEvents::class.java)
            NeoForge.EVENT_BUS.register(JobHistoryClientEvents::class.java)
            NeoForge.EVENT_BUS.register(de.devin.cbbees.content.deployer.client.ProgrammedSchematicRenderer::class.java)
            NeoForge.EVENT_BUS.register(de.devin.cbbees.content.deployer.client.DeployerPreviewRenderer::class.java)
            MOD_BUS.addListener<FMLClientSetupEvent> { onClientSetup(it) }
            MOD_BUS.addListener<RegisterKeyMappingsEvent> { AllKeys.register(it) }
            MOD_BUS.addListener<RegisterItemDecorationsEvent> { it.register(AllItems.MASTER_PLANNER, MasterPlannerDecorator) }
            MOD_BUS.addListener<RegisterGuiLayersEvent> { event ->
                event.registerAbove(
                    VanillaGuiLayers.CHAT,
                    asResource("construction_planner_hud")
                ) { guiGraphics, deltaTracker ->
                    ConstructionPlannerHUD.renderHUD(guiGraphics, deltaTracker)
                }
                event.registerAbove(
                    VanillaGuiLayers.CHAT,
                    asResource("planner_hud")
                ) { guiGraphics, deltaTracker ->
                    PlannerClientEvents.renderHud(guiGraphics, deltaTracker)
                }
                event.registerAbove(
                    VanillaGuiLayers.CHAT,
                    asResource("job_overlay")
                ) { guiGraphics, deltaTracker ->
                    JobLookOverlay.render(guiGraphics, deltaTracker)
                }
                event.registerAbove(
                    VanillaGuiLayers.CHAT,
                    asResource("drone_view_hud")
                ) { guiGraphics, deltaTracker ->
                    DroneViewHUD.renderHUD(guiGraphics, deltaTracker)
                }
            }
        }

        MOD_BUS.addListener<GatherDataEvent> { CCRDatagen.gatherData(it) }
        MOD_BUS.addListener<FMLCommonSetupEvent> { onCommonSetup(it) }

        MOD_BUS.addListener<RegisterCapabilitiesEvent> { event ->
            event.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK,
                AllBlockEntityTypes.MECHANICAL_BEEHIVE.get(),
                { be, side -> be.inventory }
            )
            event.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK,
                AllBlockEntityTypes.LOGISTICS_PORT.get(),
                { be, side -> be.getInventory(be.world) }
            )
            event.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK,
                AllBlockEntityTypes.SCHEMATIC_DEPLOYER.get(),
                { be, _ -> de.devin.cbbees.content.deployer.SchematicDeployerItemHandler(be) }
            )
            event.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK,
                AllBlockEntityTypes.MECHANICAL_APIARY.get(),
                { be, _ -> be.itemCapability }
            )
            event.registerBlockEntity(
                Capabilities.FluidHandler.BLOCK,
                AllBlockEntityTypes.MECHANICAL_APIARY.get(),
                { be, side -> be.getFluidCapability(side) }
            )
            event.registerItem(
                Capabilities.FluidHandler.ITEM,
                { stack, _ -> de.devin.cbbees.content.backpack.PortableBeehiveFluidHandler(stack) },
                de.devin.cbbees.items.AllItems.PORTABLE_BEEHIVE.get()
            )
        }

        NeoForge.EVENT_BUS.addListener<RegisterCommandsEvent> {
            BeeDebugCommand.register(it.dispatcher)
            BeeAdminCommand.register(it.dispatcher)
        }

        // Register server-side event handlers on the NeoForge event bus
        NeoForge.EVENT_BUS.register(CCRServerEvents::class.java)
        NeoForge.EVENT_BUS.register(PlayerTickEvent())
        if (SableCompat.isLoaded) NeoForge.EVENT_BUS.register(SubLevelNetworkTracker::class.java)
        AE2Compat.register()
        RefinedStorageCompat.register()
        ImmersiveEngineeringCompat.register()
    }

    fun asResource(path: String): ResourceLocation {
        return ResourceLocation.fromNamespaceAndPath(ID, path)
    }

    /**
     * This is used for initializing client specific
     * things such as renderers and keymaps
     * Fired on the mod specific event bus.
     */
    private fun onClientSetup(event: FMLClientSetupEvent) {
        LOGGER.log(Level.INFO, "Initializing client...")

        // Register Ponder plugin
        PonderIndex.addPlugin(CBBPonderPlugin())

        // Register external schematic source (visibility gated by server config in ConstructionPlannerScreen)
        ExternalSchematicSource.active = CreateModSchematicSource(
            hmacSecret = "5a0841453e5c2588583da1fb215f4af88a5a7d4ee86a720aea4ae27c4065dace"
        )
    }

    private fun onCommonSetup(event: FMLCommonSetupEvent) {
        LOGGER.log(Level.INFO, "Common setup...")
    }
}
