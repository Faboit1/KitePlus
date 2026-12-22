package dev.echonine.kite.api

import dev.echonine.kite.Kite
import dev.echonine.kite.scripting.ScriptContext
import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask

/** Same as [EntityScheduler.run] but uses Kite instance as plugin and is more Kotlin-friendly.
 *
 * @param task The task to run.
 * @param retired The task to run when the entity is retired.
 * @return The [ScheduledTask] that represents the scheduled task.
 */
context(context: ScriptContext)
fun EntityScheduler.run(task: (KiteScheduledTask) -> Unit, retired: () -> Unit = {}): KiteScheduledTask? {
    lateinit var kiteTask: KiteScheduledTask
    // Wrapping ScheduledTask as KiteScheduledTask in order to expose the overridden cancel() method.
    // While this technically does not make any effect on 'run' - we should still use the wrapper for consistency with other extensions.
    kiteTask = KiteScheduledTask(context, this.run(Kite.INSTANCE!!, { task(kiteTask) }, retired) ?: return null)
    // Run now tasks are not tracked in ScriptContext as they execute immediately.
    return kiteTask
}

/** Same as [EntityScheduler.runDelayed] but uses Kite instance as plugin and is more Kotlin-friendly.
 *
 * @param delayTicks The time delay to pass before executing the task.
 * @param task The task to run.
 * @param retired The task to run when the entity is retired.
 * @return The [ScheduledTask] that represents the scheduled task.
 */
context(context: ScriptContext)
fun EntityScheduler.runDelayed(
    delayTicks: Long,
    task: (KiteScheduledTask) -> Unit,
    retired: () -> Unit = {}
): KiteScheduledTask? {
    lateinit var kiteTask: KiteScheduledTask
    // Read by the retired callback. When the entity is removed (e.g. the player quits) the task never runs,
    // so it has to be dropped from the context's list there, or it (and what it captured) stays forever.
    var tracked: KiteScheduledTask? = null
    // Wrapping ScheduledTask as KiteScheduledTask in order to expose the overridden cancel() method.
    kiteTask = KiteScheduledTask(context, this.runDelayed(
        Kite.INSTANCE!!,
        {
            try {
                task(kiteTask)
            } finally {
                // Remove the task from the context's list after execution.
                context.foliaTasks.remove(kiteTask)
            }
        },
        {
            tracked?.let { context.foliaTasks.remove(it) }
            retired()
        },
        delayTicks,
    ) ?: return null)
    tracked = kiteTask
    context.foliaTasks.add(kiteTask)
    return kiteTask
}

/** Same as [EntityScheduler.runAtFixedRate] but uses Kite instance as plugin and is more Kotlin-friendly.
 *
 * @param initialDelayTicks The time delay to pass before the first execution of the task.
 * @param periodTicks The time between task executions after the first execution of the task.
 * @param task The task to run.
 * @param retired The task to run when the entity is retired. Default is an empty function.
 * @return The [ScheduledTask] that represents the scheduled task.
 */
context(context: ScriptContext)
fun EntityScheduler.runAtFixedRate(
    initialDelayTicks: Long = 0,
    periodTicks: Long,
    task: (KiteScheduledTask) -> Unit,
    retired: () -> Unit = {}
): KiteScheduledTask? {
    lateinit var kiteTask: KiteScheduledTask
    // See runDelayed: a retired entity's repeating task must be dropped from the context's list too.
    var tracked: KiteScheduledTask? = null
    // Wrapping ScheduledTask as KiteScheduledTask in order to expose the overridden cancel() method.
    kiteTask = KiteScheduledTask(context, this.runAtFixedRate(
        Kite.INSTANCE!!,
        { task(kiteTask) },
        {
            tracked?.let { context.foliaTasks.remove(it) }
            retired()
        },
        initialDelayTicks,
        periodTicks
    ) ?: return null)
    tracked = kiteTask
    context.foliaTasks.add(kiteTask)
    return kiteTask
}
