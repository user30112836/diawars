package de.davidsw.diawars.util

import org.bukkit.GameRules
import org.bukkit.World

/**
 * Snapshot of one world's daytime for `/admin realtime` and the admin mod's
 * realtime section. Minecraft day ticks run 0 (06:00) .. 23999 (05:59).
 */
object WorldClock {

    data class Info(
        val world: String,
        val environment: String,
        val ticks: Long,
        val fullTime: Long,
        val day: Long,
        val clock: String,
        val phase: String,
        val dayTime: Boolean,
        val advanceTime: Boolean,
    )

    private const val DAY_TICKS = 24000L

    fun info(world: World): Info {
        val ticks = ((world.time % DAY_TICKS) + DAY_TICKS) % DAY_TICKS
        return Info(
            world = world.name,
            environment = world.environment.name,
            ticks = ticks,
            fullTime = world.fullTime,
            day = Math.floorDiv(world.fullTime, DAY_TICKS) + 1,
            clock = clockLabel(ticks),
            phase = phaseLabel(ticks),
            dayTime = world.isDayTime,
            advanceTime = world.getGameRuleValue(GameRules.ADVANCE_TIME) == true,
        )
    }

    /** Primary world first (first overworld, else the first loaded world). */
    fun infos(worlds: List<World>): List<Info> {
        val primary = worlds.firstOrNull { it.environment == World.Environment.NORMAL }
            ?: worlds.firstOrNull()
            ?: return emptyList()
        val rest = worlds.filter { it !== primary }
            .map(::info)
            .sortedBy { it.world.lowercase() }
        return listOf(info(primary)) + rest
    }

    fun primary(worlds: List<World>): Info? = infos(worlds).firstOrNull()

    /** Minecraft ticks -> clock time (0 ticks = 06:00). */
    fun clockLabel(ticks: Long): String {
        val t = ((ticks % DAY_TICKS) + DAY_TICKS) % DAY_TICKS
        val hour = ((t / 1000) + 6) % 24
        val minute = (t % 1000) * 60 / 1000
        return "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
    }

    fun phaseLabel(ticks: Long): String {
        val t = ((ticks % DAY_TICKS) + DAY_TICKS) % DAY_TICKS
        return when (t) {
            in 0 until 1000 -> "Sonnenaufgang"
            in 1000 until 11000 -> "Tag"
            in 11000 until 13000 -> "Sonnenuntergang"
            in 13000 until 23000 -> "Nacht"
            else -> "Morgengrauen"
        }
    }
}
