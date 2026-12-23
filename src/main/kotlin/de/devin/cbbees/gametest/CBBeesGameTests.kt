package de.devin.cbbees.gametest

import de.devin.cbbees.CreateBuzzyBeez
import de.devin.cbbees.compat.ae2.AE2Compat
import de.devin.cbbees.compat.refinedstorage.RefinedStorageCompat
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.TestFunction
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.RegisterGameTestsEvent
import java.lang.reflect.Method
import java.util.function.Consumer

/**
 * Registers all cbbees game tests with NeoForge's GameTest framework.
 *
 * Manually constructs [TestFunction] objects with the `cbbees:` namespace prefix
 * so they pass NeoForge's namespace filter.
 */
object CBBeesGameTests {

    private val testHolders = arrayOf(
        de.devin.cbbees.gametest.flight.FlightPlanTests::class.java,
        de.devin.cbbees.gametest.flight.ActionThrottleTests::class.java,
        de.devin.cbbees.gametest.inventory.BeeInventoryTests::class.java,
        de.devin.cbbees.gametest.inventory.ItemHandlerExtensionTests::class.java,
        de.devin.cbbees.gametest.deconstruction.DeconstructionTests::class.java,
        de.devin.cbbees.gametest.logistics.LogisticsPortTests::class.java,
        de.devin.cbbees.gametest.logistics.WagglePortTests::class.java,
        de.devin.cbbees.gametest.construction.ConstructionTests::class.java,
        de.devin.cbbees.gametest.construction.MissingMaterialsTests::class.java,
        de.devin.cbbees.gametest.construction.BuildModeTests::class.java,
        de.devin.cbbees.gametest.construction.EntityPlacementTests::class.java,
        de.devin.cbbees.gametest.construction.BeltPlacementTests::class.java,
        de.devin.cbbees.gametest.dock.DockPortTests::class.java,
        de.devin.cbbees.gametest.planner.MasterPlannerTests::class.java,
        de.devin.cbbees.gametest.transport.TransportTests::class.java,
        de.devin.cbbees.gametest.portable.PortableBeehiveTests::class.java,
        de.devin.cbbees.gametest.network.NetworkLinkingTests::class.java,
        de.devin.cbbees.gametest.network.ProviderChoiceTests::class.java,
        de.devin.cbbees.gametest.built.BuiltSchematicTests::class.java,
        de.devin.cbbees.gametest.job.JobPhaseTests::class.java,
        de.devin.cbbees.gametest.job.GravityPhaseTests::class.java,
        de.devin.cbbees.gametest.job.JobStallTests::class.java,
        de.devin.cbbees.gametest.job.BatchReleaseTests::class.java,
        de.devin.cbbees.gametest.job.ActionFailureTests::class.java,
        de.devin.cbbees.gametest.job.UnreachableTests::class.java,
        de.devin.cbbees.gametest.deconstruction.BreakSpeedTests::class.java,
        de.devin.cbbees.gametest.history.BeltHistoryTests::class.java,
        de.devin.cbbees.gametest.zapper.ZapperPlanningTests::class.java,
        de.devin.cbbees.gametest.zapper.ZapperShapeTests::class.java,
        de.devin.cbbees.gametest.apiary.MechanicalApiaryTests::class.java,
        de.devin.cbbees.gametest.history.JobHistoryTests::class.java,
        de.devin.cbbees.gametest.copy.CopyPlannerTests::class.java,
    )

    private val compatTestHolders: List<Class<*>>
        get() = listOfNotNull(
            de.devin.cbbees.gametest.compat.AE2SchematicTests::class.java.takeIf { AE2Compat.isLoaded },
            de.devin.cbbees.gametest.compat.RefinedStorageSchematicTests::class.java.takeIf { RefinedStorageCompat.isLoaded },
        )

    fun onRegisterGameTests(event: RegisterGameTestsEvent) {
        event.register(CBBeesGameTests::class.java)
        NeoForge.EVENT_BUS.addListener(GameTestSandbox::onServerAboutToStart)
    }

    @net.minecraft.gametest.framework.GameTestGenerator
    @JvmStatic
    fun generateTests(): Collection<TestFunction> {
        return (testHolders.toList() + compatTestHolders).flatMap { holder ->
            holder.declaredMethods
                .filter { it.isAnnotationPresent(GameTest::class.java) }
                .map { toTestFunction(it) }
        }
    }

    private fun toTestFunction(method: Method): TestFunction {
        val annotation = method.getAnnotation(GameTest::class.java)
        val className = method.declaringClass.simpleName
        val testName = "${CreateBuzzyBeez.ID}:$className.${method.name}"
        val template = annotation.template.let {
            if (it.contains(":")) it else "${CreateBuzzyBeez.ID}:$it"
        }

        return TestFunction(
            annotation.batch,           // batchName
            testName,                   // testName
            template,                   // structureName
            net.minecraft.world.level.block.Rotation.NONE, // rotation
            annotation.timeoutTicks,    // maxTicks
            annotation.setupTicks.toLong(), // setupTicks
            annotation.required,        // required
            false,                      // manualOnly
            annotation.attempts,        // maxAttempts
            annotation.requiredSuccesses, // requiredSuccesses
            false,                      // skyAccess
            Consumer { helper: GameTestHelper ->
                GameTestSandbox.enter(helper)
                method.invoke(null, helper)
            },
        )
    }
}
