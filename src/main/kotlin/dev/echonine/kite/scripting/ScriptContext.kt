package dev.echonine.kite.scripting

import dev.echonine.kite.Kite
import dev.echonine.kite.util.extensions.syncCommands
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import java.io.File
import java.util.concurrent.ConcurrentHashMap


class ScriptContext(
    /** Effective name of the script. Either file name with no extensions or script's folder name. */
    val name: String,
    /** File representing entry point file of the script. It is either the script itself, or main.kite.kts file inside the script's folder. */
    val entryPoint: File
) {
    private val onLoadCBs = mutableListOf<() -> Unit>()
    private val onUnloadCBs = mutableListOf<() -> Unit>()
    private val commands = mutableListOf<KiteScriptCommand>()
    val eventListeners = mutableListOf<Listener>()
    val logger = ComponentLogger.logger("Kite/$name")

    // Because BukkitTask#cancel() method (which essentially removes task from this list) can be called from different threads, this should be a concurrent set.
    val bukkitTasks = ConcurrentHashMap.newKeySet<Int>()

    // Because ScheduledTask#cancel() method (which essentially removes task from this list) can be called from different threads, this should be a concurrent set.
    val foliaTasks = ConcurrentHashMap.newKeySet<ScheduledTask>()

    fun onLoad(cb: () -> Unit) {
        onLoadCBs.add(cb)
    }

    fun runOnLoad() {
        // Calling all onLoad callbacks.
        onLoadCBs.forEach { it() }
        // Registering commands and syncing them for all online players.
        commands.forEach { command ->
            Kite.INSTANCE?.server?.commandMap?.register(command.namespace, command)
        }
        Kite.INSTANCE?.server?.syncCommands()
    }

    fun onUnload(cb: () -> Unit) {
        onUnloadCBs.add(cb)
    }

    fun runOnUnload() {
        onUnloadCBs.forEach { it() }
    }

    internal fun cleanup() {
        // Unregister event listeners
        eventListeners.forEach { listener ->
            HandlerList.unregisterAll(listener)
        }
        eventListeners.clear()

        // Unregister commands. Remove every command-map entry that points at one of THIS script's commands:
        // the plain label, the "kite-script:" namespaced label and all aliases. Previously only the plain
        // labels were removed, so "/kite-script:<name>" kept running the unloaded script's old code, and an
        // entry was removed by name even when it belonged to another plugin (e.g. a vanilla command).
        val commandMap = Kite.INSTANCE?.server?.commandMap
        if (commandMap != null && commands.isNotEmpty()) {
            val known = commandMap.knownCommands
            commands.forEach { command ->
                command.unregister(commandMap)
                known.entries.filter { it.value === command }.map { it.key }.forEach { known.remove(it) }
            }
            Kite.INSTANCE?.server?.syncCommands()
        }
        commands.clear()

        // Cancel scheduled bukkit tasks
        val scheduler = Kite.INSTANCE?.server?.scheduler
        bukkitTasks.forEach { taskId ->
            scheduler?.cancelTask(taskId)
        }
        bukkitTasks.clear()

        // Cancel Folia scheduled tasks
        foliaTasks.forEach { task ->
            task.cancel()
        }
        foliaTasks.clear()

        onLoadCBs.clear()
        onUnloadCBs.clear()
    }

    inline fun <reified T : Event> on(
        priority: EventPriority = EventPriority.NORMAL,
        noinline handler: (T) -> Unit
    ) {
        val listener = object : Listener {}
        Kite.INSTANCE?.server?.pluginManager?.registerEvent(T::class.java, listener, priority, { _, event ->
            if (event is T) {
                handler(event)
            }
        }, Kite.INSTANCE!!)
        this.eventListeners.add(listener)
    }

    fun command(name: String, builder: CommandBuilder.() -> Unit) {
        val cmdData = CommandBuilder(name).apply(builder)
        val cmd = KiteScriptCommand(cmdData)
        commands.add(cmd)
    }

}