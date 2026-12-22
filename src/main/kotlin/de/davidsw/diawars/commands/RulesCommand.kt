package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

/**
 * Shows the server rules: the client-mod screen when the mod is installed,
 * otherwise the rules as chat text. The console always gets the chat text.
 */
class RulesCommand(private val plugin: Diawars) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (sender is Player) {
            plugin.rulesManager.openRules(sender)
        } else {
            plugin.rulesManager.sendChat(sender)
        }
        return true
    }
}
