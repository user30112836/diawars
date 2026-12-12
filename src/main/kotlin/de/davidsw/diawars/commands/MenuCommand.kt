package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

class MenuCommand(private val plugin: Diawars): CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (sender !is Player) return false
        // The menu only exists as the client-mod GUI; the legacy
        // `/menu client` spelling is still accepted as an alias.
        if (!plugin.menuGuiManager.openGui(sender)) {
            sender.sendMessage(mm("<red>Du brauchst die Diawars-Client-Mod, um das Menü zu öffnen.</red>"))
        }
        return true
    }
}
