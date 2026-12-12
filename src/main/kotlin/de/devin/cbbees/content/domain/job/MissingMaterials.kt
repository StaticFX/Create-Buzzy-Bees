package de.devin.cbbees.content.domain.job

import com.simibubi.create.content.logistics.BigItemStack
import com.simibubi.create.content.schematics.cannon.MaterialChecklist
import de.devin.cbbees.content.domain.action.ItemConsumingAction
import de.devin.cbbees.content.domain.action.ToolUsingAction
import de.devin.cbbees.content.domain.network.BeeNetwork
import de.devin.cbbees.content.domain.task.BeeTask
import de.devin.cbbees.content.domain.task.TaskStatus
import de.devin.cbbees.util.ItemStackKey
import net.minecraft.world.item.ItemStack

object MissingMaterials {

    private val FINISHED = setOf(TaskStatus.COMPLETED, TaskStatus.CANCELLED)

    fun checklistFor(job: BeeJob, network: BeeNetwork?): MaterialChecklist =
        checklist(job.tasks.filter { it.status !in FINISHED }, network)

    /** What [network] still needs to order for the pending batches of [jobs] it can work on. */
    fun forJobs(network: BeeNetwork, jobs: Collection<BeeJob>): List<BigItemStack> {
        val tasks = jobs
            .filter { it.status == JobStatus.IN_PROGRESS }
            .flatMap { it.pendingBatches }
            .filter(network::canWorkOn)
            .flatMap { it.tasks }
        return if (tasks.isEmpty()) emptyList() else toRequest(tasks, network)
    }

    fun toRequest(tasks: Collection<BeeTask>, network: BeeNetwork): List<BigItemStack> {
        val checklist = checklist(tasks.filter { it.status == TaskStatus.PENDING }, network)
        return checklist.required.keys.mapNotNull { item ->
            val missing = checklist.getRequiredAmount(item) - checklist.gathered.getInt(item)
            if (missing > 0) BigItemStack(ItemStack(item), missing) else null
        }
    }

    private fun checklist(tasks: Collection<BeeTask>, network: BeeNetwork?): MaterialChecklist {
        val checklist = MaterialChecklist()

        val required = tasks.asSequence()
            .mapNotNull { it.action as? ItemConsumingAction }
            .flatMap { it.requiredItems }
            .filterNot(ItemStack::isEmpty)
            .onEach { checklist.required.mergeInt(it.item, it.count, Integer::sum) }
            .mapTo(HashSet(), ::ItemStackKey)

        // Count only the required items; listing a whole ME or RS network is far more expensive
        network?.ports.orEmpty()
            .filter { it.isValidForPickup() }
            .distinct()
            .mapNotNull { it.storage() }
            .forEach { storage ->
                required.forEach { checklist.gathered.mergeInt(it.stack.item, storage.count(it.stack), Integer::sum) }
            }

        // A tool is worn down, not used up, so one with durability left covers every use
        tasks.asSequence()
            .flatMap { (it.action as? ToolUsingAction)?.tools.orEmpty() }
            .distinct()
            .forEach { tool ->
                checklist.required.mergeInt(tool, 1, Integer::sum)
                if (network?.findTool(tool) != null) checklist.gathered.mergeInt(tool, 1, Integer::sum)
            }

        return checklist
    }

    fun MaterialChecklist.missingCount(): Int =
        required.keys.count { getRequiredAmount(it) > gathered.getInt(it) }
}
