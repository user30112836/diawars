package de.davidsw.diawars.managers

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.davidsw.diawars.Diawars
import de.davidsw.diawars.util.ConfigFiles
import de.davidsw.diawars.util.MiniMessageHelper.escape
import de.davidsw.diawars.util.MiniMessageHelper.mm
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player

/**
 * Server rules shown to players in the client-mod menu (main-menu button
 * "Serverregeln", section "rules") and in chat via <code>/rules</code>
 * (the fallback for players without the mod). The rule texts live in
 * <code>rules.yml</code> (<code>title</code> + <code>entries</code>) in
 * legal paragraph style: an explicit "§1 …" entry is a section heading,
 * "§1.1 …" a paragraph under it. Legacy forms keep working with derived
 * labels: "# …" is the next section heading (§2, §3, …) and plain text the
 * next paragraph of the current section (§2.1, §2.2, …; before any section
 * a top-level §1, §2, …). Empty entries are blank lines. Explicit labels
 * resync the counters, so plain entries after "§2.5 …" continue at §2.6.
 * Admins edit them in the file (+ <code>/admin reload</code>) or with
 * <code>/admin rules add|remove|set|title</code>, which rewrite the file.
 * Note that a command edit re-saves the YAML through Bukkit, which strips
 * its comments (same as the other config files).
 */
class RulesManager(private val plugin: Diawars) {

    companion object {
        const val MAX_ENTRY_LENGTH = 500
        const val MAX_ENTRIES = 200
        const val MAX_TITLE_LENGTH = 80
    }

    enum class Kind { HEADING, BLANK, RULE }

    /**
     * One display entry: [label] is the paragraph label ("§1", "§1.1", …;
     * empty for blanks), [number] the legacy flat number (section or
     * sub-paragraph number, 0 for blanks) older clients still show.
     */
    data class RuleEntry(val kind: Kind, val text: String, val number: Int, val label: String = "")

    private val rulesFile = ConfigFiles.resolve(plugin, "rules.yml")

    var title: String = "Serverregeln"
        private set

    private var rawEntries: List<String> = emptyList()

    init {
        loadFromConfig()
    }

    fun loadFromConfig() {
        val config = YamlConfiguration.loadConfiguration(rulesFile)
        title = config.getString("title")?.trim()?.take(MAX_TITLE_LENGTH)
            ?.takeIf { it.isNotEmpty() } ?: "Serverregeln"
        rawEntries = config.getStringList("entries")
            .map { it.replace('\n', ' ').take(MAX_ENTRY_LENGTH) }
            .take(MAX_ENTRIES)
        plugin.logger.info("Loaded ${entries().count { it.kind == Kind.RULE }} server rule(s).")
    }

    /** Explicit paragraph label at the start of an entry: "§1 …", "§1.1 …", "§1.1.1 …". */
    private val explicitLabel = Regex("^§(\\d+(?:\\.\\d+)*)(?:\\s+(.*))?$")

    /**
     * The entries classified into § sections/paragraphs: explicit "§…"
     * prefixes win (one component = section heading, deeper = paragraph),
     * "#" headings and plain texts get the next derived label. Explicit
     * labels resync the counters for the derived entries that follow.
     */
    fun entries(): List<RuleEntry> {
        var section = 0
        var sub = 0
        return rawEntries.map { raw ->
            val text = raw.trim()
            val explicit = explicitLabel.matchEntire(text)
            when {
                text.isEmpty() -> RuleEntry(Kind.BLANK, "", 0)
                explicit != null -> {
                    val parts = explicit.groupValues[1].split(".").mapNotNull { it.toIntOrNull() }
                    val label = parts.joinToString(".", prefix = "§")
                    val body = explicit.groupValues[2].trim()
                    if (parts.size == 1) {
                        section = parts[0]
                        sub = 0
                        RuleEntry(Kind.HEADING, body, section, label)
                    } else {
                        section = parts[0]
                        sub = parts[1]
                        RuleEntry(Kind.RULE, body, parts.last(), label)
                    }
                }
                text.startsWith("#") -> {
                    section++
                    sub = 0
                    RuleEntry(Kind.HEADING, text.removePrefix("#").trim(), section, "§$section")
                }
                section == 0 -> {
                    section++
                    RuleEntry(Kind.RULE, text, section, "§$section")
                }
                else -> {
                    sub++
                    RuleEntry(Kind.RULE, text, sub, "§$section.$sub")
                }
            }
        }
    }

    fun ruleCount(): Int = entries().count { it.kind == Kind.RULE }

    /** Number of stored entries (the indices `/admin rules` works with). */
    fun entryCount(): Int = rawEntries.size

    /** The "rules" menu section for the client mod. */
    fun buildSection(): JsonObject {
        val parsed = entries()
        return JsonObject().apply {
            addProperty("title", title)
            addProperty("totalRules", parsed.count { it.kind == Kind.RULE })
            add("entries", JsonArray().apply {
                parsed.forEach { entry ->
                    add(JsonObject().apply {
                        addProperty("kind", entry.kind.name.lowercase())
                        addProperty("number", entry.number)
                        addProperty("label", entry.label)
                        addProperty("text", entry.text)
                    })
                }
            })
        }
    }

    /**
     * Shows the rules to [player]: the client-mod screen when the mod is
     * installed (menu channel present), the chat text otherwise.
     */
    fun openRules(player: Player): Boolean {
        if (plugin.menuGuiManager.openGui(player, "rules")) return true
        sendChat(player)
        return false
    }

    /** The rules as MiniMessage chat lines (player texts escaped). */
    fun formatChatLines(): List<String> {
        val parsed = entries()
        val lines = mutableListOf("<gold><bold>${escape(title)}</bold></gold>")
        if (parsed.isEmpty()) {
            lines += "<gray>Noch keine Regeln hinterlegt.</gray>"
            return lines
        }
        parsed.forEach { entry ->
            lines += when (entry.kind) {
                Kind.BLANK -> ""
                Kind.HEADING -> "<aqua><bold>${escape(entry.label)} ${escape(entry.text)}</bold></aqua>"
                Kind.RULE -> "<gold>${escape(entry.label)}</gold> <white>${escape(entry.text)}</white>"
            }
        }
        return lines
    }

    fun sendChat(sender: CommandSender) {
        sender.sendMessage(mm(formatChatLines().joinToString("\n")))
    }

    // ------------------------------------------------------------------
    // admin editing (/admin rules ...), persisted to rules.yml
    // ------------------------------------------------------------------

    /** Admin listing with the 1-based storage indices remove/set expect. */
    fun formatAdminList(): List<String> {
        val lines = mutableListOf("<gold>=== Serverregeln (${rawEntries.size} Einträge) ===</gold>")
        if (rawEntries.isEmpty()) {
            lines += "<gray>Keine Einträge. Füge mit <white>/admin rules add <text></white> welche hinzu.</gray>"
            return lines
        }
        entries().forEachIndexed { index, entry ->
            lines += when (entry.kind) {
                Kind.BLANK -> "<yellow>${index + 1}</yellow> <gray>(Leerzeile)</gray>"
                Kind.HEADING -> "<yellow>${index + 1}</yellow> <aqua><bold>${escape(entry.label)} ${escape(entry.text)}</bold></aqua>"
                Kind.RULE -> "<yellow>${index + 1}</yellow> <gold>${escape(entry.label)}</gold> <white>${escape(entry.text)}</white>"
            }
        }
        lines += "<gray>Ändern: <white>/admin rules set|remove <nummer></white> – „§1 …“ ist ein Abschnitt, „§1.1 …“ ein Paragraf, „# …“ eine nummerierte Überschrift, „-“ eine Leerzeile.</gray>"
        return lines
    }

    fun addEntry(raw: String): String {
        val text = cleanEntry(raw) ?: return "<red>Gib einen Text für die Regel an!</red>"
        if (rawEntries.size >= MAX_ENTRIES) {
            return "<red>Maximal $MAX_ENTRIES Einträge sind möglich.</red>"
        }
        val updated = rawEntries + text
        return persist(updated, title, "<green>✓ Regel hinzugefügt: <white>${escape(text)}</white></green>")
    }

    fun setEntry(index: Int, raw: String): String {
        if (index !in 1..rawEntries.size) {
            return "<red>Eintrag <yellow>$index</yellow> existiert nicht (1–${rawEntries.size}).</red>"
        }
        val text = cleanEntry(raw) ?: return "<red>Gib einen neuen Text an (oder \"-\" für eine Leerzeile)!</red>"
        val updated = rawEntries.toMutableList().also { it[index - 1] = text }
        return persist(updated, title, "<green>✓ Eintrag <yellow>$index</yellow> geändert: <white>${escape(text)}</white></green>")
    }

    fun removeEntry(index: Int): String {
        if (index !in 1..rawEntries.size) {
            return "<red>Eintrag <yellow>$index</yellow> existiert nicht (1–${rawEntries.size}).</red>"
        }
        val removed = rawEntries[index - 1]
        val updated = rawEntries.toMutableList().also { it.removeAt(index - 1) }
        val shown = removed.trim().takeIf { it.isNotEmpty() } ?: "(Leerzeile)"
        return persist(updated, title, "<green>✓ Eintrag <yellow>$index</yellow> entfernt: <white>${escape(shown)}</white></green>")
    }

    fun setTitle(text: String): String {
        val newTitle = text.trim().replace('\n', ' ').take(MAX_TITLE_LENGTH)
        if (newTitle.isEmpty()) {
            return "<red>Gib einen Titel an!</red>"
        }
        return persist(rawEntries, newTitle, "<green>✓ Titel auf <white>${escape(newTitle)}</white> gesetzt.</green>")
    }

    private fun cleanEntry(raw: String): String? {
        // "-" is the chat-friendly way to say "blank line" (no empty argument).
        if (raw.trim() == "-") return ""
        return raw.trim().replace('\n', ' ').take(MAX_ENTRY_LENGTH).takeIf { it.isNotEmpty() }
    }

    private fun persist(newEntries: List<String>, newTitle: String, success: String): String {
        return try {
            val config = YamlConfiguration.loadConfiguration(rulesFile)
            config.set("title", newTitle)
            config.set("entries", newEntries)
            config.save(rulesFile)
            loadFromConfig()
            success
        } catch (e: Exception) {
            plugin.logger.warning("Could not save rules.yml: ${e.message}")
            "<red>Fehler beim Speichern von rules.yml! Siehe Konsole für Details.</red>"
        }
    }
}
