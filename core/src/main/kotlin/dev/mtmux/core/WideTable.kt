package dev.mtmux.core

import java.util.Base64

data class TerminalRowSelection(
    val columns: Int,
    val row: Int,
    val column: Int,
    val firstRow: Int,
    val cells: List<List<String>>
)

data class WideTable(val lines: List<String>, val columns: Int)

object WideTables {
    private val top = Regex("[┌╭][─┬]+[┐╮]")
    private val middle = Regex("├[─┼]+┤")
    private val bottom = Regex("[└╰][─┴]+[┘╯]")
    private val bottomFragment = Regex("[─┴┘╯]+")

    internal fun captureCommand(binding: PaneBinding, path: String): String {
        Tmux.version(path)
        val tmux = Tmux.quote(path) + " -u"
        val target = Tmux.quote(binding.target)
        val active = Tmux.quote(binding.session + ":")
        val identity = Tmux.quote(binding.identity + ":0:")
        val dollar = '$'
        val format = Tmux.quote(Tmux.bindingFormat +
            ":#{pane_dead}:#{pane_left}:#{pane_top}:#{pane_width}:#{pane_height}:#{window_width}:#{history_size}:#{scroll_position}:#{pane_mode}:#{status-position}")
        return """
            LC_ALL=C; export LC_ALL; set -f
            before=$($tmux display-message -p -t $active $format) || exit 1
            fields=${dollar}{before#$identity}
            [ "${dollar}fields" != "${dollar}before" ] || exit 1
            IFS=:; set -- ${dollar}fields; unset IFS
            [ "$#" -eq 9 ] || exit 1
            width=$3; height=$4; history=$6; offset=${'$'}{7:-0}
            [ "${dollar}width" -le 256 ] && [ "${dollar}height" -le 160 ] || exit 1
            [ "${dollar}offset" -le "${dollar}history" ] || exit 1
            start=$((-offset - 150))
            end=$((-offset + height - 1 + 150))
            [ "${dollar}start" -ge "$((-history))" ] || start=$((-history))
            [ "${dollar}end" -lt "${dollar}height" ] || end=$((height - 1))
            physical=$($tmux capture-pane -p -t $target -S "${dollar}start" -E "${dollar}end" && printf .) || exit 1
            joined=$($tmux capture-pane -p -J -t $target -S "${dollar}start" -E "${dollar}end" && printf .) || exit 1
            [ "${'$'}{#physical}" -le 170000 ] && [ "${'$'}{#joined}" -le 170000 ] || exit 1
            after=$($tmux capture-pane -p -t $target -S "${dollar}start" -E "${dollar}end" && printf .) || exit 1
            [ "${dollar}after" = "${dollar}physical" ] || exit 1
            [ "${dollar}before" = "$($tmux display-message -p -t $active $format)" ] || exit 1
            printf '%s\n%s\n' "${dollar}fields" "${dollar}start"
            printf '%s' "${'$'}{physical%.}" | base64 | tr -d '\r\n'; printf '\n'
            printf '%s' "${'$'}{joined%.}" | base64 | tr -d '\r\n'; printf '\n'
        """.trimIndent()
    }

    fun read(client: SshClient, binding: PaneBinding, path: String, selection: TerminalRowSelection): WideTable? {
        val result = client.exec(captureCommand(binding, path), timeoutMs = 3500)
        return if (result.status == 0) find(result.output, selection) else null
    }

    internal fun find(output: String, selection: TerminalRowSelection): WideTable? {
        val parts = output.removeSuffix("\n").split('\n')
        if (parts.size != 4) return null
        val fields = parts[0].split(':')
        if (fields.size != 9) return null
        val left = fields[0].toIntOrNull() ?: return null
        val paneTop = fields[1].toIntOrNull() ?: return null
        val width = fields[2].toIntOrNull() ?: return null
        val height = fields[3].toIntOrNull() ?: return null
        val windowWidth = fields[4].toIntOrNull() ?: return null
        val offset = fields[6].ifEmpty { "0" }.toIntOrNull() ?: return null
        val mode = fields[7]
        if (mode.isNotEmpty() && mode != "copy-mode") return null
        val screenTop = paneTop + if (fields[8] == "top") 1 else 0
        if (windowWidth != selection.columns || width !in 2..256 || height !in 1..160 ||
            left !in 0..windowWidth - width || selection.column !in left until left + width ||
            selection.row !in screenTop until screenTop + height) return null
        val from = parts[1].toIntOrNull() ?: return null
        fun decode(index: Int) = String(Base64.getDecoder().decode(parts[index]), Charsets.UTF_8)
            .removeSuffix("\n").split('\n').map { it.trimEnd(' ') }
        val physical = decode(2)
        val joined = decode(3)
        val selected = selection.row - screenTop - offset - from
        if (selected !in physical.indices) return null
        val anchors = selection.cells.mapIndexedNotNull { index, cells ->
            val row = selection.firstRow + index - screenTop
            if (row !in 0 until height || (mode == "copy-mode" && row == 0) || cells.size != windowWidth) return@mapIndexedNotNull null
            val line = cells.subList(left, left + width).joinToString("").trimEnd(' ')
            if (line.isBlank()) null else (row - offset - from) to line
        }
        if (anchors.size < 2 || anchors.any { (row, line) -> physical.getOrNull(row) != line }) return null
        val (anchorRow, anchorText) = anchors.first()
        if (physical.indices.any { other ->
                other != anchorRow && physical[other] == anchorText &&
                    anchors.all { (row, line) -> physical.getOrNull(row + other - anchorRow) == line }
            }) return null

        fun starts(line: String) = line.trimStart(' ').let { it.startsWith('┌') || it.startsWith('╭') }
        val physicalStarts = physical.indices.filter { starts(physical[it]) }
        val startIndex = physicalStarts.indexOfLast { it <= selected }
        if (startIndex < 0) return null
        val start = physicalStarts[startIndex]
        val next = physicalStarts.getOrNull(startIndex + 1) ?: physical.size
        val bottomStart = (start + 1 until next).firstOrNull {
            physical[it].trimStart(' ').let { line -> line.startsWith('└') || line.startsWith('╰') }
        } ?: return null
        var end = bottomStart
        while (!physical[end].endsWith('┘') && !physical[end].endsWith('╯')) {
            if (end + 1 >= next || !bottomFragment.matches(physical[end + 1])) return null
            end++
        }
        if (selected > end) return null

        val joinedStarts = joined.indices.filter { starts(joined[it]) }
        if (joinedStarts.size != physicalStarts.size ||
            physicalStarts.zip(joinedStarts).any { (p, j) -> !joined[j].startsWith(physical[p]) }) return null
        val logicalStart = joinedStarts[startIndex]
        val logicalNext = joinedStarts.getOrNull(startIndex + 1) ?: joined.size
        val indent = joined[logicalStart].takeWhile { it == ' ' }
        val logicalEnd = (logicalStart + 1 until logicalNext).firstOrNull {
            bottom.matches(joined[it].removePrefix(indent))
        } ?: return null
        if (!joined[logicalEnd].startsWith(physical[bottomStart])) return null
        val block = joined.subList(logicalStart, logicalEnd + 1)
        if (block.any { !it.startsWith(indent) }) return null
        val lines = block.map { it.removePrefix(indent) }
        val heading = lines.first()
        val separators = heading.indices.filter { heading[it] == '┬' }
        if (!top.matches(heading) || separators.isEmpty() || heading.length > 256 || lines.size !in 3..150) return null
        if (lines.last().indices.filter { lines.last()[it] == '┴' } != separators ||
            lines.last().length != heading.length) return null
        for (line in lines.drop(1).dropLast(1)) {
            if (line.any { it.isISOControl() }) return null
            if (middle.matches(line)) {
                if (line.length != heading.length || line.indices.filter { line[it] == '┼' } != separators) return null
            } else if (!line.startsWith('│') || !line.endsWith('│') ||
                line.count { it == '│' } != separators.size + 2) return null
        }
        return WideTable(lines, heading.length)
    }
}
