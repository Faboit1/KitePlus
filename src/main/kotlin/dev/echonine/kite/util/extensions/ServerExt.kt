package dev.echonine.kite.util.extensions

import dev.echonine.kite.Kite
import org.bukkit.Server
import java.util.concurrent.atomic.AtomicBoolean

/** Set while a command tree re-send is already waiting to run. */
private val commandSyncPending = AtomicBoolean(false)

/**
 * Re-sends the command tree to every online player. On Folia each player is updated on their own
 * region thread. Skipped while Kite is disabling (shutdown), where scheduling is not allowed.
 */
fun Server.syncCommands() {
    val plugin = Kite.INSTANCE ?: return
    if (!plugin.isEnabled) return
    // Rebuilding the tree is expensive and runs once per online player, while a (re)load asks for it
    // twice per script. Requests made within the same half second therefore share one re-send.
    // (Commands work as soon as they are registered; this only updates the clients' suggestions.)
    if (!commandSyncPending.compareAndSet(false, true)) return
    this.globalRegionScheduler.runDelayed(plugin, {
        // Cleared first: a change made while sending schedules another re-send.
        commandSyncPending.set(false)
        this.onlinePlayers.forEach { player ->
            player.scheduler.run(plugin, { player.updateCommands() }, null)
        }
    }, 10L)
}
