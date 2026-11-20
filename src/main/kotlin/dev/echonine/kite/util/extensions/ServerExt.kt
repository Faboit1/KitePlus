package dev.echonine.kite.util.extensions

import dev.echonine.kite.Kite
import org.bukkit.Server

/**
 * Re-sends the command tree to every online player. On Folia each player is updated on their own
 * region thread. Skipped while Kite is disabling (shutdown), where scheduling is not allowed.
 */
fun Server.syncCommands() {
    val plugin = Kite.INSTANCE ?: return
    if (!plugin.isEnabled) return
    this.onlinePlayers.forEach { player ->
        player.scheduler.run(plugin, { player.updateCommands() }, null)
    }
}
