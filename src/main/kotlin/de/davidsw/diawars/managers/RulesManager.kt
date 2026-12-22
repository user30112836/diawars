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
 * "Serverregeln", section "rules": one rule per page, scrollable when it
 * does not fit) and in chat via <code>/rules</code> (the fallback for
 * players without the mod, always the complete list).
 *
 * <p>The texts live in <code>rules.yml</code> (<code>title</code> +
 * <code>rules</code>) in legal paragraph style: every main rule is a
 * named paragraph (§1, §2, …) with a short header name ("Kein
 * Cheating"), a detailed explanation underneath and optional subrules
 * (§1.1, §1.2, …; each a plain text or a name+text pair). Labels are
 * derived from position, never stored. Legacy flat <code>entries</code>
 * lists ("§1 …" / "§1.1 …" / "# …" / plain text) are still read and
 * converted on load (§ headings become the main rules' names, their
 * paragraphs become subrules); the next <code>/admin rules</code> edit
 * rewrites the file in the new structure.</p>
 *
 * <p>Admins edit <code>rules.yml</code> (+ <code>/admin reload</code>)
 * or with <code>/admin rules add|addsub|setname|settext|remove|title</code>,
 * which rewrite the file (Bukkit re-saves strip YAML comments, same as
 * the other config files).</p>
 */
class RulesManager(private val plugin: Diawars) {

    companion object {
        const val MAX_NAME_LENGTH = 120
        const val MAX_TEXT_LENGTH = 2000
        const val MAX_RULES = 100
        const val MAX_SUBRULES = 50
        const val MAX_TITLE_LENGTH = 80
        private const val MAX_LEGACY_ENTRY_LENGTH = 500
        private const val MAX_LEGACY_ENTRIES = 200

        /** Explicit paragraph label at the start of a legacy entry: "§1 …", "§1.1 …". */
        val explicitLabel = Regex("^§(\\d+(?:\\.\\d+)*)(?:\\s+(.*))?$")
    }

    enum class Kind { HEADING, BLANK, RULE }

    /** One display entry of the legacy flat format (only used to convert old files). */
    private data class LegacyEntry(val kind: Kind, val text: String, val label: String)

    /** One subrule: a plain [text] and/or a short [name] header above it. */
    data class SubRule(val name: String = "", val text: String = "")

    /**
     * One main rule: short header [name] ("Kein Cheating"), detailed
     * [text] underneath (may span paragraphs) and [subrules]. Its label
     * is derived from its position: §1, §2, … (subrules §1.1, §1.2, …).
     */
    data class Rule(val name: String = "", val text: String = "", val subrules: List<SubRule> = emptyList())

    private val rulesFile = ConfigFiles.resolve(plugin, "rules.yml")

    var title: String = "Serverregeln"
        private set

    private var storedRules: List<Rule> = emptyList()

    init {
        loadFromConfig()
    }

    fun loadFromConfig() {
        val config = YamlConfiguration.loadConfiguration(rulesFile)
        title = config.getString("title")?.trim()?.take(MAX_TITLE_LENGTH)
            ?.takeIf { it.isNotEmpty() } ?: "Serverregeln"
        storedRules = when {
            config.isList("rules") -> parseRules(config.getList("rules").orEmpty())
            config.isList("entries") -> convertLegacy(
                config.getStringList("entries")
                    .map { it.replace('\n', ' ').take(MAX_LEGACY_ENTRY_LENGTH) }
                    .take(MAX_LEGACY_ENTRIES),
            )
            else -> emptyList()
        }
        plugin.logger.info("Loaded ${storedRules.size} server rule(s) (${storedRules.sumOf { it.subrules.size }} subrules).")
    }

    /** The structured rules (main rules in display order). */
    fun rules(): List<Rule> = storedRules

    /** Number of main rules (the main-menu button lore). */
    fun ruleCount(): Int = storedRules.size

    /** All paragraph labels: "§1", "§1.1", … (tab completion). */
    fun labels(): List<String> = storedRules.flatMapIndexed { i, rule ->
        listOf("§${i + 1}") + rule.subrules.indices.map { j -> "§${i + 1}.${j + 1}" }
    }

    /** Only the main-rule labels: "§1", "§2", … (tab completion for addsub). */
    fun mainLabels(): List<String> = storedRules.indices.map { "§${it + 1}" }

    // ------------------------------------------------------------------
    // parsing: new "rules" structure + legacy "entries" conversion
    // ------------------------------------------------------------------

    private fun parseRules(raw: List<*>): List<Rule> = raw.take(MAX_RULES).mapNotNull { item ->
        when (item) {
            is String -> Rule(text = cleanText(item))
            is Map<*, *> -> Rule(
                name = cleanName(item["name"]?.toString().orEmpty()),
                text = cleanText(item["text"]?.toString().orEmpty()),
                subrules = parseSubrules(item["subrules"] as? List<*> ?: emptyList<Any>()),
            )
            else -> {
                plugin.logger.warning("Skipped unexpected rules entry: $item")
                null
            }
        }
    }

    private fun parseSubrules(raw: List<*>): List<SubRule> = raw.take(MAX_SUBRULES).mapNotNull { item ->
        when (item) {
            is String -> SubRule(text = cleanText(item)).takeIf { it.text.isNotEmpty() }
            is Map<*, *> -> SubRule(
                name = cleanName(item["name"]?.toString().orEmpty()),
                text = cleanText(item["text"]?.toString().orEmpty()),
            ).takeIf { it.name.isNotEmpty() || it.text.isNotEmpty() }
            else -> {
                plugin.logger.warning("Skipped unexpected subrules entry: $item")
                null
            }
        }
    }

    /**
     * Converts the legacy flat entries ("§1 …" sections, "§1.1 …"
     * paragraphs, "# …" headings, plain texts) into structured rules:
     * each section becomes a main rule named after it, its paragraphs
     * become subrules. Blank lines are dropped.
     */
    private fun convertLegacy(rawEntries: List<String>): List<Rule> {
        val result = mutableListOf<Rule>()
        fun appendSub(text: String) {
            if (result.isEmpty()) result.add(Rule())
            val current = result.last()
            result[result.lastIndex] = current.copy(subrules = current.subrules + SubRule(text = text))
        }
        parseLegacy(rawEntries).forEach { entry ->
            when (entry.kind) {
                Kind.BLANK -> Unit
                Kind.HEADING -> result.add(Rule(name = entry.text))
                Kind.RULE -> {
                    val isTopLevel = entry.label.count { it == '.' } == 0
                    if (isTopLevel && result.isEmpty()) {
                        result.add(Rule(text = entry.text))
                    } else if (isTopLevel && entry.label.removePrefix("§").toIntOrNull() == result.size + 1) {
                        // A top-level §n right after the previous section could be
                        // either a named section without heading text or free text;
                        // treat its text as the explanation of a new main rule.
                        result.add(Rule(text = entry.text))
                    } else {
                        appendSub(entry.text)
                    }
                }
            }
        }
        return result.take(MAX_RULES).map { rule ->
            rule.copy(subrules = rule.subrules.take(MAX_SUBRULES))
        }
    }

    private fun parseLegacy(rawEntries: List<String>): List<LegacyEntry> {
        var section = 0
        var sub = 0
        return rawEntries.map { raw ->
            val text = raw.trim()
            val explicit = explicitLabel.matchEntire(text)
            when {
                text.isEmpty() -> LegacyEntry(Kind.BLANK, "", "")
                explicit != null -> {
                    val parts = explicit.groupValues[1].split(".").mapNotNull { it.toIntOrNull() }
                    val label = parts.joinToString(".", prefix = "§")
                    val body = explicit.groupValues[2].trim()
                    if (parts.size == 1) {
                        section = parts[0]
                        sub = 0
                        LegacyEntry(Kind.HEADING, body, label)
                    } else {
                        section = parts[0]
                        sub = parts[1]
                        LegacyEntry(Kind.RULE, body, label)
                    }
                }
                text.startsWith("#") -> {
                    section++
                    sub = 0
                    LegacyEntry(Kind.HEADING, text.removePrefix("#").trim(), "§$section")
                }
                section == 0 -> {
                    section++
                    LegacyEntry(Kind.RULE, text, "§$section")
                }
                else -> {
                    sub++
                    LegacyEntry(Kind.RULE, text, "§$section.$sub")
                }
            }
        }
    }

    private fun cleanName(raw: String): String = raw.replace('\n', ' ').trim().take(MAX_NAME_LENGTH)

    private fun cleanText(raw: String): String = raw.trim().take(MAX_TEXT_LENGTH)

    private fun cleanChatText(raw: String): String =
        // Chat input is one line; "\\n" in it means a real line break.
        raw.replace("\\n", "\n").trim().take(MAX_TEXT_LENGTH)

    // ------------------------------------------------------------------
    // display: client-mod section (one rule per page) + chat (all rules)
    // ------------------------------------------------------------------

    /** The "rules" menu section for the client mod: exactly one main rule (by 1-based [filter] page). */
    fun buildSection(filter: String): JsonObject {
        val totalPages = storedRules.size.coerceAtLeast(1)
        val page = (filter.trim().toIntOrNull() ?: 1).coerceIn(1, totalPages)
        val result = JsonObject().apply {
            addProperty("title", title)
            addProperty("page", page)
            addProperty("totalPages", totalPages)
            addProperty("totalRules", storedRules.size)
            add("entries", JsonArray())
        }
        val rule = storedRules.getOrNull(page - 1) ?: return result
        val entries = result.getAsJsonArray("entries")
        fun entry(kind: String, label: String, text: String) {
            entries.add(JsonObject().apply {
                addProperty("kind", kind)
                addProperty("label", label)
                addProperty("text", text)
            })
        }
        entry("heading", "§$page", rule.name)
        if (rule.text.isNotBlank()) entry("text", "", rule.text)
        rule.subrules.forEachIndexed { j, sub ->
            val label = "§$page.${j + 1}"
            if (sub.name.isNotBlank()) {
                entry("subheading", label, sub.name)
                if (sub.text.isNotBlank()) entry("subtext", label, sub.text)
            } else {
                entry("subheading", label, sub.text)
            }
        }
        return result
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

    /** All rules as MiniMessage chat lines (player texts escaped). */
    fun formatChatLines(): List<String> {
        val lines = mutableListOf("<gold><bold>${escape(title)}</bold></gold>")
        if (storedRules.isEmpty()) {
            lines += "<gray>Noch keine Regeln hinterlegt.</gray>"
            return lines
        }
        storedRules.forEachIndexed { i, rule ->
            val label = labelText(listOf(i + 1))
            lines += if (rule.name.isNotBlank()) {
                "<aqua><bold>$label ${escape(rule.name)}</bold></aqua>"
            } else {
                "<aqua><bold>$label</bold></aqua>"
            }
            if (rule.text.isNotBlank()) lines += "<gray>${escape(rule.text).replace("\n", "\n ")}</gray>"
            rule.subrules.forEachIndexed { j, sub ->
                val subLabel = labelText(listOf(i + 1, j + 1))
                if (sub.name.isNotBlank()) {
                    lines += "<gold>$subLabel</gold> <white>${escape(sub.name)}</white>"
                    if (sub.text.isNotBlank()) lines += "<gray>  ${escape(sub.text).replace("\n", "\n  ")}</gray>"
                } else {
                    lines += "<gold>$subLabel</gold> <white>${escape(sub.text).replace("\n", "\n  ")}</white>"
                }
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

    /** Admin listing of all rules with their § labels. */
    fun formatAdminList(): List<String> {
        val lines = mutableListOf("<gold>=== Serverregeln (${storedRules.size} Regeln) ===</gold>")
        if (storedRules.isEmpty()) {
            lines += "<gray>Keine Regeln. Füge mit <white>/admin rules add <name></white> welche hinzu.</gray>"
            return lines
        }
        storedRules.forEachIndexed { i, rule ->
            val label = labelText(listOf(i + 1))
            val name = rule.name.ifBlank { "(ohne Namen)" }
            lines += "<aqua><bold>$label ${escape(name)}</bold></aqua>"
            if (rule.text.isNotBlank()) {
                lines += "<gray>  ${escape(truncate(rule.text))}</gray>"
            }
            rule.subrules.forEachIndexed { j, sub ->
                val subLabel = labelText(listOf(i + 1, j + 1))
                val shown = sub.name.ifBlank { truncate(sub.text) }
                lines += "<yellow>  $subLabel</yellow> <white>${escape(shown)}</white>" +
                    if (sub.name.isNotBlank() && sub.text.isNotBlank()) " <gray>(${escape(truncate(sub.text))})</gray>" else ""
            }
        }
        lines += "<gray>Regel: <white>/admin rules add <name> [| <text>]</white> · Unterregel: <white>/admin rules addsub <nr> [name |] <text></white> · " +
            "<white>setname|settext|remove <nr> …</white> (Nummern wie 1 oder 1.1, das § ist optional)</gray>"
        return lines
    }

    private fun truncate(text: String, max: Int = 90): String {
        val oneLine = text.replace('\n', ' ').trim()
        return if (oneLine.length <= max) oneLine else oneLine.take(max - 1) + "…"
    }

    /** Splits "name | text" chat input; without "|" everything is the name (for [forMain]) or text. */
    private fun splitNameText(raw: String, nameComesFirst: Boolean): Pair<String, String> {
        val parts = raw.split("|", limit = 2)
        return if (parts.size == 2) {
            cleanName(parts[0]) to cleanChatText(parts[1])
        } else if (nameComesFirst) {
            cleanName(raw) to ""
        } else {
            "" to cleanChatText(raw)
        }
    }

    fun addRule(raw: String): String {
        val (name, text) = splitNameText(raw, nameComesFirst = true)
        if (name.isEmpty() && text.isEmpty()) return "<red>Gib einen Namen für die Regel an!</red>"
        if (storedRules.size >= MAX_RULES) return "<red>Maximal $MAX_RULES Regeln sind möglich.</red>"
        val label = labelText(listOf(storedRules.size + 1))
        return persist(storedRules + Rule(name = name, text = text), title,
            "<green>✓ Regel <gold>$label</gold> hinzugefügt: <white>${escape(name.ifBlank { truncate(text) })}</white></green>")
    }

    fun addSubRule(mainRaw: String, raw: String): String {
        val parts = parseLabel(mainRaw) ?: return "<red>Ungültige Regel-Nummer: <yellow>${escape(mainRaw)}</yellow> (z. B. 1)</red>"
        if (parts.size != 1) return "<red>Für Unterregeln brauchst du die Nummer der Hauptregel (z. B. 1).</red>"
        val index = parts[0] - 1
        val rule = storedRules.getOrNull(index)
            ?: return "<red>Regel <yellow>${labelText(listOf(parts[0]))}</yellow> existiert nicht (1–${storedRules.size}).</red>"
        if (rule.subrules.size >= MAX_SUBRULES) return "<red>Maximal $MAX_SUBRULES Unterregeln pro Regel.</red>"
        val (name, text) = splitNameText(raw, nameComesFirst = false)
        if (name.isEmpty() && text.isEmpty()) return "<red>Gib einen Text für die Unterregel an!</red>"
        val label = labelText(listOf(parts[0], rule.subrules.size + 1))
        val updated = storedRules.mapIndexed { i, r ->
            if (i == index) r.copy(subrules = r.subrules + SubRule(name = name, text = text)) else r
        }
        return persist(updated, title,
            "<green>✓ Unterregel <gold>$label</gold> hinzugefügt: <white>${escape(name.ifBlank { truncate(text) })}</white></green>")
    }

    fun setName(labelRaw: String, raw: String): String {
        val (parts, transform) = resolveLabel(labelRaw) ?: return labelError(labelRaw)
        val name = if (raw.trim() == "-") "" else cleanName(raw)
        if (name.isEmpty() && raw.trim() != "-") return "<red>Gib einen neuen Namen an (oder \"-\" zum Leeren)!</red>"
        return persist(transform { rule, sub ->
            if (sub != null) sub.copy(name = name) else rule.copy(name = name)
        }, title, "<green>✓ Name von <gold>${labelText(parts)}</gold> gesetzt: <white>${escape(name)}</white></green>")
    }

    fun setText(labelRaw: String, raw: String): String {
        val (parts, transform) = resolveLabel(labelRaw) ?: return labelError(labelRaw)
        val text = if (raw.trim() == "-") "" else cleanChatText(raw)
        if (text.isEmpty() && raw.trim() != "-") return "<red>Gib einen neuen Text an (oder \"-\" zum Leeren)!</red>"
        return persist(transform { rule, sub ->
            if (sub != null) sub.copy(text = text) else rule.copy(text = text)
        }, title, "<green>✓ Text von <gold>${labelText(parts)}</gold> gesetzt.</green>")
    }

    fun removeByLabel(labelRaw: String): String {
        val parts = parseLabel(labelRaw) ?: return labelError(labelRaw)
        val updated = when (parts.size) {
            1 -> {
                if (parts[0] !in 1..storedRules.size) return labelError(labelRaw)
                storedRules.filterIndexed { i, _ -> i != parts[0] - 1 }
            }
            2 -> {
                val rule = storedRules.getOrNull(parts[0] - 1) ?: return labelError(labelRaw)
                if (parts[1] !in 1..rule.subrules.size) return labelError(labelRaw)
                storedRules.mapIndexed { i, r ->
                    if (i == parts[0] - 1) r.copy(subrules = r.subrules.filterIndexed { j, _ -> j != parts[1] - 1 }) else r
                }
            }
            else -> return "<red>Unter-Unterregeln gibt es nicht – nutze z. B. 1.1.</red>"
        }
        return persist(updated, title, "<green>✓ <gold>${labelText(parts)}</gold> entfernt.</green>")
    }

    fun setTitle(text: String): String {
        val newTitle = text.trim().replace('\n', ' ').take(MAX_TITLE_LENGTH)
        if (newTitle.isEmpty()) return "<red>Gib einen Titel an!</red>"
        return persist(storedRules, newTitle, "<green>✓ Titel auf <white>${escape(newTitle)}</white> gesetzt.</green>")
    }

    private fun parseLabel(raw: String): List<Int>? {
        val parts = raw.trim().removePrefix("§").split(".")
            .mapNotNull { it.trim().toIntOrNull() }
        if (parts.isEmpty() || parts.any { it < 1 }) return null
        // reject trailing garbage like "1a" (toIntOrNull already fails) and empty parts
        if (parts.size != raw.trim().removePrefix("§").split(".").size) return null
        return parts
    }

    /**
     * Display form of a label ("§ 1.1"): the space after § is load-bearing —
     * Minecraft text rendering legacy-parses "§1" as the dark-blue color
     * code (eating the glyph and recoloring the text), while "§ 1" renders
     * literally. Command input/tab completion keeps the canonical "§1.1".
     */
    private fun labelText(parts: List<Int>): String = parts.joinToString(".", prefix = "§ ")

    private fun labelError(raw: String): String =
        "<red>Regel <yellow>${escape(raw)}</yellow> existiert nicht. Nutze z. B. 1 oder 1.1 (siehe /admin rules list).</red>"

    /**
     * Resolves a § label to an updater over a copy of the rules: the
     * lambda receives (rule, subruleOrNull) and returns the replacement
     * (rule when subrule is null, subrule otherwise).
     */
    private fun resolveLabel(labelRaw: String): Pair<List<Int>, ((Rule, SubRule?) -> Any) -> List<Rule>>? {
        val parts = parseLabel(labelRaw) ?: return null
        if (parts.size > 2) return null
        val main = storedRules.getOrNull(parts[0] - 1) ?: return null
        if (parts.size == 2 && main.subrules.getOrNull(parts[1] - 1) == null) return null
        val transform: ((Rule, SubRule?) -> Any) -> List<Rule> = { fn ->
            storedRules.mapIndexed { i, rule ->
                if (i != parts[0] - 1) rule else if (parts.size == 1) {
                    fn(rule, null) as Rule
                } else {
                    rule.copy(subrules = rule.subrules.mapIndexed { j, sub ->
                        if (j == parts[1] - 1) fn(rule, sub) as SubRule else sub
                    })
                }
            }
        }
        return parts to transform
    }

    private fun persist(newRules: List<Rule>, newTitle: String, success: String): String {
        return try {
            val config = YamlConfiguration.loadConfiguration(rulesFile)
            config.set("title", newTitle)
            config.set("entries", null)
            config.set("rules", newRules.map { rule ->
                LinkedHashMap<String, Any>().apply {
                    if (rule.name.isNotBlank()) this["name"] = rule.name
                    if (rule.text.isNotBlank()) this["text"] = rule.text
                    if (rule.subrules.isNotEmpty()) {
                        this["subrules"] = rule.subrules.map { sub ->
                            LinkedHashMap<String, Any>().apply {
                                if (sub.name.isNotBlank()) this["name"] = sub.name
                                if (sub.text.isNotBlank()) this["text"] = sub.text
                            }
                        }
                    }
                }
            })
            config.save(rulesFile)
            loadFromConfig()
            success
        } catch (e: Exception) {
            plugin.logger.warning("Could not save rules.yml: ${e.message}")
            "<red>Fehler beim Speichern von rules.yml! Siehe Konsole für Details.</red>"
        }
    }
}
