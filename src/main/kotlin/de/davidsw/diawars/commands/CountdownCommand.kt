package de.davidsw.diawars.commands

import de.davidsw.diawars.Diawars
import de.davidsw.diawars.managers.CountdownManager
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender

/** Player-facing `/countdown`: shows the time left until the server start. */
class CountdownCommand(private val plugin: Diawars) : CommandExecutor {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val countdown = plugin.countdownManager
        val target = countdown.targetEpochSeconds()
        if (!countdown.isRunning() || target == null) {
            sender.sendMessage(mm("<gray>Aktuell läuft kein Serverstart-Countdown.</gray>"))
        } else {
            sender.sendMessage(
                mm(
                    "<gold>Serverstart in <yellow>${CountdownManager.formatRemaining(countdown.remainingSeconds())}</yellow></gold>" +
                        "<gray> (Ziel: ${countdown.formatTargetTime(target)}).</gray>",
                ),
            )
        }
        return true
    }
}
