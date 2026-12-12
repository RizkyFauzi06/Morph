package com.morph.app.core

import com.morph.app.core.DocText.appendText

/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * PBI 6.4: Markdown (CommonMark plus the GFM parts people use: tables, ~~strike~~, task lists,
 * footnotes) into a DocBook. Raw HTML tags are dropped and their text kept. Relative links and
 * images keep only their text: the book can't reach the files next to the .md, and nothing is
 * ever downloaded.
 */
object MarkdownReader {

    fun read(source: String): DocBook {
        val ctx = Ctx()
        val lines = prepare(source, ctx)
        val blocks = BlockParser(ctx).parse(lines)
        // A note may cite another note, so the list can grow while it is read
        val notes = mutableListOf<List<DocInline>>()
        var i = 0
        while (i < ctx.noteOrder.size) {
            notes += inline(ctx.noteDefs.getValue(ctx.noteOrder[i]), ctx)
            i++
        }
        return DocBook(blocks, notes)
    }

    private class Ctx {
        val refs = HashMap<String, String>()
        val noteDefs = HashMap<String, String>()
        val noteOrder = mutableListOf<String>()

        fun noteNumber(label: String): Int? {
            val key = label.lowercase()
            if (key !in noteDefs) return null
            val i = noteOrder.indexOf(key)
            if (i >= 0) return i + 1
            noteOrder += key
            return noteOrder.size
        }
    }

    private val whitespaceRun = Regex("\\s+")
    private fun normalizeLabel(label: String) = label.trim().lowercase().replace(whitespaceRun, " ")

    // --- Line patterns ---

    private val fenceOpen = Regex("^( *)(`{3,}|~{3,})(.*)$")
    private val fenceClose = Regex("^ *(`{3,}|~{3,}) *$")
    private val atxHeading = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?(?:[ \\t]+#+)?[ \\t]*$")
    private val setextLine = Regex("^ {0,3}(=+|-+)[ \\t]*$")
    // No repeated groups in these patterns: Java's regex recurses per repetition of a group and a
    // 5,000-character line of "*" or "|---" would overflow the stack. Such lines are checked by hand.
    private val quoteLine = Regex("^ {0,3}> ?")
    private val listMarker = Regex("^( *)([-*+]|\\d{1,9}[.)])( +|$)(.*)$")
    private val taskBox = Regex("^\\[([ xX])] +")
    private val delimiterCell = Regex("^:?-+:?$")
    private val refDef = Regex("^ {0,3}\\[([^\\]^][^\\]]*)]:[ \\t]*(?:<([^>]*)>|(\\S+))(?:[ \\t]+(?:\"[^\"]*\"|'[^']*'|\\([^)]*\\)))?[ \\t]*$")
    private val noteDef = Regex("^ {0,3}\\[\\^([^\\]\\s]+)]:[ \\t]?(.*)$")
    private val yamlKey = Regex("^[A-Za-z0-9_-]+[ \\t]*:")

    /**
     * The first character after leading spaces (' ' on a blank line). Each line pattern can only match
     * after one of a few characters, so this is checked first: on Android every Regex match allocates a
     * native ICU matcher, about 1 s of a 300-chapter book when five patterns ran on every line.
     */
    private fun lead(line: String): Char = line.firstOrNull { it != ' ' } ?: ' '

    private fun headingMatch(line: String) = if (lead(line) == '#') atxHeading.matchEntire(line) else null
    private fun quoteMatch(line: String) = if (lead(line) == '>') quoteLine.find(line) else null
    private fun listMatch(line: String) = lead(line).let { if (it in "-*+" || it in '0'..'9') listMarker.matchEntire(line) else null }

    /** Tabs in the leading whitespace become 4 spaces; the rest of the line is kept as it is. */
    private fun expandLeadingTabs(line: String): String {
        var n = 0
        var tab = false
        while (n < line.length && (line[n] == ' ' || line[n] == '\t')) { if (line[n] == '\t') tab = true; n++ }
        return if (tab) line.substring(0, n).replace("\t", "    ") + line.substring(n) else line
    }

    /** "***", "- - -", "___": three or more of one marker and nothing else. */
    private fun isThematicBreak(line: String): Boolean {
        val s = line.trimEnd()
        val start = indentOf(s)
        if (start > 3 || start >= s.length || s[start] !in "*-_") return false
        val c = s[start]
        var count = 0
        for (k in start until s.length) {
            when (s[k]) {
                c -> count++
                ' ', '\t' -> Unit
                else -> return false
            }
        }
        return count >= 3
    }

    private fun fenceOpening(line: String): MatchResult? =
        if (lead(line) != '`' && lead(line) != '~') null
        else fenceOpen.matchEntire(line)?.takeIf { !(it.groupValues[2][0] == '`' && it.groupValues[3].contains('`')) }

    private fun closesFence(line: String, fence: String): Boolean {
        if (lead(line) != fence[0]) return false
        val m = fenceClose.matchEntire(line) ?: return false
        return m.groupValues[1][0] == fence[0] && m.groupValues[1].length >= fence.length
    }

    private fun startsBlock(line: String): Boolean =
        fenceOpening(line) != null || headingMatch(line) != null || isThematicBreak(line) ||
            quoteMatch(line) != null || listMatch(line) != null

    private fun indentOf(line: String) = line.length - line.trimStart(' ').length

    /**
     * Lines ready for block parsing: front matter, HTML comment blocks, link reference and
     * footnote definitions taken out (never inside code fences), leading tabs as 4 spaces.
     */
    private fun prepare(source: String, ctx: Ctx): List<String> {
        var lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            .map(::expandLeadingTabs)

        if (lines.firstOrNull()?.trim() == "---" && lines.getOrNull(1)?.let { yamlKey.containsMatchIn(it) } == true) {
            val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" || lines[it].trim() == "..." }
            if (end != null) lines = lines.drop(end + 1)
        }

        val out = ArrayList<String>(lines.size)
        var fence: String? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (fence != null) {
                if (closesFence(line, fence)) fence = null
                out += line
                i++
                continue
            }
            fenceOpening(line)?.let {
                fence = it.groupValues[2]
                out += line
                i++
                continue
            }
            if (line.trimStart().startsWith("<!--")) {
                // A comment block runs to the line holding "-->" (or the end); text after it stays
                var j = i
                var rest: String? = null
                while (j < lines.size) {
                    val from = if (j == i) lines[j].indexOf("<!--") + 4 else 0
                    val end = lines[j].indexOf("-->", from)
                    if (end >= 0) { rest = lines[j].substring(end + 3); break }
                    j++
                }
                if (!rest.isNullOrBlank()) out += rest
                i = j + 1
                continue
            }
            if (lead(line) == '[') noteDef.matchEntire(line)?.let { m ->
                val text = StringBuilder(m.groupValues[2].trim())
                var j = i + 1
                while (j < lines.size) {
                    if (lines[j].isBlank()) {
                        val next = (j until lines.size).firstOrNull { lines[it].isNotBlank() }
                        if (next != null && indentOf(lines[next]) >= 4) { text.append("\\\n"); j = next; continue }
                        break
                    }
                    if (indentOf(lines[j]) < 4) break
                    if (!text.endsWith("\\\n")) text.append('\n')
                    text.append(lines[j].trim())
                    j++
                }
                ctx.noteDefs.putIfAbsent(m.groupValues[1].lowercase(), text.toString())
                i = j
                continue
            }
            if (lead(line) == '[') refDef.matchEntire(line)?.let { m ->
                val url = m.groupValues[2].ifEmpty { m.groupValues[3] }
                ctx.refs.putIfAbsent(normalizeLabel(m.groupValues[1]), url)
                i++
                continue
            }
            out += line
            i++
        }
        return out
    }

    // --- Blocks ---

    private class BlockParser(private val ctx: Ctx) {
        private val blocks = mutableListOf<DocBlock>()
        private val para = mutableListOf<String>()
        private val listIndents = mutableListOf<Int>() // marker column per open list level

        private fun emit(b: DocBlock) {
            if (b !is DocBlock.ListItem) listIndents.clear()
            blocks += b
        }

        private fun flush() {
            if (para.isEmpty()) return
            val content = inline(para.joinToString("\n"), ctx)
            para.clear()
            if (!DocText.isBlank(content)) emit(DocBlock.Paragraph(content))
        }

        fun parse(lines: List<String>): List<DocBlock> {
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.isBlank()) { flush(); i++; continue }

                fenceOpening(line)?.let { flush(); i = fencedCode(lines, i, it); continue }

                headingMatch(line)?.let {
                    flush()
                    val content = inline(it.groupValues[2], ctx)
                    // A bare "#" would make a chapter with no title
                    if (!DocText.isBlank(content)) emit(DocBlock.Heading(it.groupValues[1].length, content))
                    i++
                    continue
                }
                if (para.isNotEmpty() && (lead(line) == '=' || lead(line) == '-')) setextLine.matchEntire(line)?.let {
                    val level = if (it.groupValues[1][0] == '=') 1 else 2
                    val content = inline(para.joinToString("\n"), ctx)
                    para.clear()
                    emit(DocBlock.Heading(level, content))
                    i++
                    continue
                }
                if (isThematicBreak(line)) { flush(); emit(DocBlock.Rule); i++; continue }
                if (quoteMatch(line) != null) { flush(); i = quote(lines, i); continue }
                if (line.contains('|') && i + 1 < lines.size && isTableStart(line, lines[i + 1])) { flush(); i = table(lines, i); continue }

                val item = listMatch(line)
                // Inside a paragraph only "- x" or "1. x" start a list: "2023. was a year" stays text
                if (item != null && (para.isEmpty() || (item.groupValues[4].isNotBlank() && item.groupValues[2].let { !it[0].isDigit() || it.dropLast(1) == "1" }))) {
                    flush()
                    i = listItem(lines, i, item)
                    continue
                }
                if (para.isEmpty() && line.startsWith("    ") && blocks.lastOrNull() !is DocBlock.ListItem) {
                    i = indentedCode(lines, i)
                    continue
                }
                para += line.trimStart()
                i++
            }
            flush()
            return blocks
        }

        private fun fencedCode(lines: List<String>, start: Int, open: MatchResult): Int {
            val indent = open.groupValues[1].length
            val fence = open.groupValues[2]
            val body = mutableListOf<String>()
            var j = start + 1
            while (j < lines.size) {
                val l = lines[j]
                j++
                if (closesFence(l, fence)) break
                body += l.drop(minOf(indent, indentOf(l)))
            }
            emit(DocBlock.Code(body.joinToString("\n")))
            return j
        }

        private fun indentedCode(lines: List<String>, start: Int): Int {
            val body = mutableListOf<String>()
            var j = start
            while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("    "))) {
                body += if (lines[j].isBlank()) "" else lines[j].substring(4)
                j++
            }
            while (body.lastOrNull()?.isEmpty() == true) body.removeAt(body.size - 1)
            emit(DocBlock.Code(body.joinToString("\n")))
            return j
        }

        private fun quote(lines: List<String>, start: Int): Int {
            val inner = mutableListOf<String>()
            var j = start
            var lazy = false // a paragraph line inside the quote may continue without ">"
            while (j < lines.size) {
                val l = lines[j]
                val m = quoteMatch(l)
                if (m != null) {
                    inner += l.substring(m.range.last + 1)
                    lazy = inner.last().isNotBlank()
                    j++
                    continue
                }
                if (l.isBlank() || !lazy || startsBlock(l)) break
                inner += l
                j++
            }
            val content = BlockParser(ctx).parse(inner)
            if (content.isNotEmpty()) emit(DocBlock.Quote(content))
            return j
        }

        private fun isTableStart(header: String, next: String): Boolean =
            next.contains('|') && splitRow(next).let { cells ->
                cells.all { delimiterCell.matches(it) } && cells.size == splitRow(header).size
            }

        private fun table(lines: List<String>, start: Int): Int {
            val header = splitRow(lines[start])
            val rows = mutableListOf(DocRow(header.map { DocCell(inline(it, ctx)) }, header = true))
            var j = start + 2
            while (j < lines.size && lines[j].isNotBlank() && !startsBlock(lines[j])) {
                val cells = splitRow(lines[j])
                rows += DocRow(header.indices.map { k -> DocCell(inline(cells.getOrElse(k) { "" }, ctx)) })
                j++
            }
            emit(DocBlock.Table(rows))
            return j
        }

        /** Cells of a pipe-table row; "\|" stays in the cell (the inline parser unescapes it). */
        private fun splitRow(line: String): List<String> {
            var s = line.trim()
            if (s.startsWith("|")) s = s.substring(1)
            if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
            val cells = mutableListOf<String>()
            val cell = StringBuilder()
            var k = 0
            while (k < s.length) {
                val c = s[k]
                if (c == '\\' && k + 1 < s.length) { cell.append(c).append(s[k + 1]); k += 2; continue }
                if (c == '|') { cells += cell.toString().trim(); cell.clear() } else cell.append(c)
                k++
            }
            cells += cell.toString().trim()
            return cells
        }

        private fun listItem(lines: List<String>, start: Int, m: MatchResult): Int {
            val indent = m.groupValues[1].length
            val marker = m.groupValues[2]
            val contentColumn = indent + marker.length + m.groupValues[3].length.coerceIn(1, 4)
            while (listIndents.isNotEmpty() && indent < listIndents.last()) listIndents.removeAt(listIndents.size - 1)
            if (listIndents.isEmpty() || indent > listIndents.last()) listIndents += indent
            val level = listIndents.size - 1

            var first = m.groupValues[4]
            taskBox.find(first)?.let { box ->
                first = (if (box.groupValues[1] == " ") "☐ " else "☑ ") + first.substring(box.range.last + 1)
            }
            val text = StringBuilder(first)
            var breakNext = false
            var j = start + 1
            while (j < lines.size) {
                val l = lines[j]
                if (l.isBlank()) {
                    // A blank line then text indented under the item: a second paragraph of the same item
                    val next = (j until lines.size).firstOrNull { lines[it].isNotBlank() }
                    if (next != null && indentOf(lines[next]) >= contentColumn && listMatch(lines[next]) == null && fenceOpening(lines[next]) == null) {
                        breakNext = true
                        j = next
                        continue
                    }
                    break
                }
                if (listMatch(l) != null || startsBlock(l)) break
                text.append(if (breakNext) "\\\n" else "\n").append(l.trim())
                breakNext = false
                j++
            }
            emit(DocBlock.ListItem(marker[0].isDigit(), level, inline(text.toString(), ctx)))
            return j
        }
    }

    // --- Inlines ---

    private fun inline(text: String, ctx: Ctx): List<DocInline> = InlineParser(text, ctx).parse()

    private const val ASCII_PUNCT = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    private val autolink = Regex("<([A-Za-z][A-Za-z0-9+.-]{1,31}:[^\\s<>]*)>")
    private val emailLink = Regex("<([A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+)>")
    // Only tags HTML really has, so "List<String>" or "<nama>" in prose is kept as text
    private val htmlTag = Regex(
        "</?(a|abbr|b|big|blockquote|br|center|cite|code|dd|del|details|div|dl|dt|em|figcaption|figure|font|" +
            "h[1-6]|hr|i|iframe|img|ins|kbd|li|mark|ol|p|picture|pre|q|s|samp|small|source|span|strike|strong|" +
            "sub|summary|sup|table|tbody|td|tfoot|th|thead|tr|tt|u|ul|var|video)\\b[^<>]*>",
        RegexOption.IGNORE_CASE
    )

    private fun isPunct(c: Char) = c in ASCII_PUNCT || (!c.isLetterOrDigit() && !c.isWhitespace())

    /** CommonMark-style inline parsing: code spans, links, autolinks, then emphasis by delimiter runs. */
    private class InlineParser(private val s: String, private val ctx: Ctx) {

        /** Plain text, a finished atom (code, link...), or a run of * _ ~ that may become emphasis. */
        private class Node(
            val text: String,
            val delim: Char = ' ',
            var count: Int = 0,
            val length: Int = 0,
            var canOpen: Boolean = false,
            var canClose: Boolean = false,
            val atom: List<DocInline>? = null
        ) {
            var style = 0
        }

        private val nodes = ArrayList<Node>()
        private val buf = StringBuilder()

        private fun flushText() {
            if (buf.isEmpty()) return
            nodes += Node(EpubParser.decodeHtmlEntities(buf.toString()))
            buf.clear()
        }

        private fun atom(vararg content: DocInline) {
            flushText()
            nodes += Node("", atom = content.toList())
        }

        private fun lineBreak() {
            while (buf.endsWith(" ")) buf.setLength(buf.length - 1)
            atom(DocInline.Text("\n"))
        }

        fun parse(): List<DocInline> {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                i = when {
                    c == '\\' && i + 1 < s.length && s[i + 1] == '\n' -> { lineBreak(); skipSpaces(i + 2) }
                    c == '\\' && i + 1 < s.length && s[i + 1] in ASCII_PUNCT -> { buf.append(s[i + 1]); i + 2 }
                    c == '\n' -> {
                        if (buf.endsWith("  ")) lineBreak() else {
                            while (buf.endsWith(" ")) buf.setLength(buf.length - 1)
                            buf.append(' ')
                        }
                        skipSpaces(i + 1)
                    }
                    c == '`' -> codeSpan(i)
                    c == '!' && s.startsWith("![[", i) -> s.indexOf("]]", i + 3).let { end -> if (end < 0) literal(i) else end + 2 }
                    c == '!' && i + 1 < s.length && s[i + 1] == '[' -> link(i, image = true).takeIf { it >= 0 } ?: literal(i)
                    c == '[' -> bracket(i)
                    c == '<' -> angle(i)
                    c == '*' || c == '_' || c == '~' -> delimiterRun(i)
                    c == 'h' && (s.startsWith("http://", i) || s.startsWith("https://", i)) &&
                        (i == 0 || !s[i - 1].isLetterOrDigit()) -> bareUrl(i)
                    else -> literal(i)
                }
            }
            flushText()
            emphasis()
            val out = mutableListOf<DocInline>()
            for (n in nodes) {
                when {
                    n.atom != null -> n.atom.forEach {
                        if (it is DocInline.Text) out.appendText(it.text, it.style or n.style, it.href) else out += it
                    }
                    n.delim != ' ' -> out.appendText(n.delim.toString().repeat(n.count), n.style)
                    else -> out.appendText(n.text, n.style)
                }
            }
            return DocText.trim(out)
        }

        private fun literal(i: Int): Int {
            buf.append(s[i])
            return i + 1
        }

        private fun skipSpaces(from: Int): Int {
            var k = from
            while (k < s.length && (s[k] == ' ' || s[k] == '\t')) k++
            return k
        }

        private fun codeSpan(i: Int): Int {
            var n = 0
            while (i + n < s.length && s[i + n] == '`') n++
            var from = i + n
            while (true) {
                val k = s.indexOf('`', from)
                if (k < 0) { buf.append("`".repeat(n)); return i + n }
                var m = 0
                while (k + m < s.length && s[k + m] == '`') m++
                if (m == n) {
                    var code = s.substring(i + n, k).replace('\n', ' ')
                    if (code.length >= 2 && code.startsWith(' ') && code.endsWith(' ') && code.isNotBlank()) code = code.substring(1, code.length - 1)
                    atom(DocInline.Text(code, DocStyle.CODE))
                    return k + n
                }
                from = k + m
            }
        }

        private fun bracket(i: Int): Int {
            if (s.startsWith("[[", i)) {
                // Obsidian wiki link: [[Page]] or [[Page|shown text]]
                val end = s.indexOf("]]", i + 2)
                if (end > 0 && s.indexOf('\n', i).let { it < 0 || it > end }) {
                    val inner = s.substring(i + 2, end)
                    atom(DocInline.Text(inner.substringAfter('|', inner.substringBefore('#').ifEmpty { inner })))
                    return end + 2
                }
            }
            if (s.startsWith("[^", i)) {
                val end = s.indexOf(']', i)
                val label = if (end > 0) s.substring(i + 2, end) else ""
                if (label.isNotEmpty() && label.none { it.isWhitespace() }) {
                    ctx.noteNumber(label)?.let { atom(DocInline.NoteRef(it)); return end + 1 }
                }
            }
            return link(i, image = false).takeIf { it >= 0 } ?: literal(i)
        }

        /** [text](url "title"), [text][ref], [ref]; images keep only their alt text. -1 if not a link. */
        private fun link(i: Int, image: Boolean): Int {
            val open = if (image) i + 1 else i
            val close = closingBracket(open) ?: return -1
            val label = s.substring(open + 1, close)
            var url: String? = null
            var end = -1
            val after = close + 1
            if (after < s.length && s[after] == '(') {
                destination(after + 1)?.let { (u, e) -> url = u; end = e }
            }
            if (end < 0 && after < s.length && s[after] == '[') {
                val k = s.indexOf(']', after + 1)
                if (k > 0) ctx.refs[normalizeLabel(s.substring(after + 1, k).ifBlank { label })]?.let { url = it; end = k + 1 }
            }
            if (end < 0) ctx.refs[normalizeLabel(label)]?.let { url = it; end = after }
            if (end < 0) return -1

            val inner = InlineParser(label, ctx).parse()
            if (image) {
                val alt = DocRenderer.plainInline(inner)
                if (alt.isNotBlank()) atom(DocInline.Text(alt))
            } else {
                val href = DocText.linkOrNull(url)
                atom(*inner.map { if (it is DocInline.Text) it.copy(href = href) else it }.toTypedArray())
            }
            return end
        }

        private fun closingBracket(open: Int): Int? {
            var depth = 0
            var k = open
            while (k < s.length) {
                when (s[k]) {
                    '\\' -> k++
                    '[' -> depth++
                    ']' -> if (--depth == 0) return k
                }
                k++
            }
            return null
        }

        /** "(url "title")" after "]": the url and the index after ")", or null. */
        private fun destination(from: Int): Pair<String, Int>? {
            var k = skipWhitespace(from)
            val url: String
            if (k < s.length && s[k] == '<') {
                val e = s.indexOf('>', k)
                if (e < 0) return null
                url = s.substring(k + 1, e)
                k = e + 1
            } else {
                val begin = k
                var depth = 0
                while (k < s.length) {
                    val ch = s[k]
                    if (ch.isWhitespace()) break
                    if (ch == '\\' && k + 1 < s.length) { k += 2; continue }
                    if (ch == '(') depth++
                    if (ch == ')') { if (depth == 0) break; depth-- }
                    k++
                }
                url = s.substring(begin, k)
            }
            k = skipWhitespace(k)
            if (k < s.length && s[k] in "\"'(") {
                val closeCh = if (s[k] == '(') ')' else s[k]
                val e = s.indexOf(closeCh, k + 1)
                if (e < 0) return null
                k = skipWhitespace(e + 1)
            }
            return if (k < s.length && s[k] == ')') url to k + 1 else null
        }

        private fun skipWhitespace(from: Int): Int {
            var k = from
            while (k < s.length && s[k].isWhitespace()) k++
            return k
        }

        private fun angle(i: Int): Int {
            if (s.startsWith("<!--", i)) {
                val e = s.indexOf("-->", i + 4)
                if (e >= 0) return e + 3
            }
            autolink.matchAt(s, i)?.let { m ->
                val url = m.groupValues[1]
                atom(DocInline.Text(url, href = DocText.linkOrNull(url)))
                return m.range.last + 1
            }
            emailLink.matchAt(s, i)?.let { m ->
                atom(DocInline.Text(m.groupValues[1], href = "mailto:${m.groupValues[1]}"))
                return m.range.last + 1
            }
            htmlTag.matchAt(s, i)?.let { m ->
                if (m.groupValues[1].equals("br", ignoreCase = true)) lineBreak()
                return m.range.last + 1
            }
            return literal(i)
        }

        private fun bareUrl(i: Int): Int {
            var k = i
            while (k < s.length && !s[k].isWhitespace() && s[k] != '<') k++
            // Sentence punctuation and closing markup after a link are not part of it
            while (k > i && (s[k - 1] in ".,:;!?\"'*_~" || (s[k - 1] == ')' && s.substring(i, k).count { it == '(' } < s.substring(i, k).count { it == ')' }))) k--
            val url = s.substring(i, k)
            atom(DocInline.Text(url, href = DocText.linkOrNull(url)))
            return k
        }

        private fun delimiterRun(i: Int): Int {
            val c = s[i]
            var end = i
            while (end < s.length && s[end] == c) end++
            val n = end - i
            // GFM strikethrough is exactly "~~"; "~5 minutes" stays text
            if (c == '~' && n != 2) { buf.append(s, i, end); return end }
            val before = if (i == 0) ' ' else s[i - 1]
            val after = if (end >= s.length) ' ' else s[end]
            val left = !after.isWhitespace() && (!isPunct(after) || before.isWhitespace() || isPunct(before))
            val right = !before.isWhitespace() && (!isPunct(before) || after.isWhitespace() || isPunct(after))
            // "_" inside a word (snake_case) is never emphasis
            val canOpen = if (c == '_') left && (!right || isPunct(before)) else left
            val canClose = if (c == '_') right && (!left || isPunct(after)) else right
            flushText()
            nodes += Node(c.toString().repeat(n), c, n, n, canOpen, canClose)
            return end
        }

        /** Pairs delimiter runs into bold, italic and strike (CommonMark's "process emphasis"). */
        private fun emphasis() {
            for (ci in nodes.indices) {
                val closer = nodes[ci]
                if (closer.delim == ' ' || !closer.canClose) continue
                while (closer.count > 0) {
                    var oi = ci - 1
                    while (oi >= 0) {
                        val o = nodes[oi]
                        if (o.delim == closer.delim && o.canOpen && o.count > 0) {
                            // "Rule of 3": *a**b* must not pair the ** with a *
                            val both = o.canClose || closer.canOpen
                            if (!(both && (o.length + closer.length) % 3 == 0 && !(o.length % 3 == 0 && closer.length % 3 == 0))) break
                        }
                        oi--
                    }
                    if (oi < 0) break
                    val opener = nodes[oi]
                    val n = if (closer.delim == '~' || (opener.count >= 2 && closer.count >= 2)) 2 else 1
                    val flag = when {
                        closer.delim == '~' -> DocStyle.STRIKE
                        n == 2 -> DocStyle.BOLD
                        else -> DocStyle.ITALIC
                    }
                    for (k in oi + 1 until ci) {
                        val node = nodes[k]
                        node.style = node.style or flag
                        // Unpaired runs inside a pair can no longer pair across it
                        node.canOpen = false
                        node.canClose = false
                    }
                    opener.count -= n
                    closer.count -= n
                }
            }
        }
    }
}
