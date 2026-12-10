package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

class MenuCommand(private val plugin: Diawars): CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (sender !is Player) return false
        // `/menu client` always opens the client-mod menu, even when the
        // player prefers the inventory menu (client-mod menu setting).
        if (args.isNotEmpty() && args[0].equals("client", ignoreCase = true)) {
            if (!plugin.menuGuiManager.openGui(sender, "client")) {
                plugin.menuManager.openMainMenu(sender)
            }
            return true
        }
        if (!plugin.menuGuiManager.openGui(sender)) {
            plugin.menuManager.openMainMenu(sender)
        }
        return true
    }
}