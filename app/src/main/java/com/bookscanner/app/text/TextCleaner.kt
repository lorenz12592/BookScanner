package com.bookscanner.app.text

import com.bookscanner.app.ocr.SplitDecision
import com.bookscanner.app.ocr.SpreadSplitter
import com.bookscanner.app.ocr.WordBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Turns raw OCR lines of all scanned pages into clean page text:
 *  - removes printed page numbers (and reads them for the label)
 *  - removes running headers / footers that repeat on nearby pages
 *  - rebuilds paragraphs from the line layout
 *  - joins words hyphenated across lines (and across pages)
 *
 * It always runs over the whole book, so a header that is only recognised as
 * "repeating" on page 2 is also removed from page 1 when the document is rebuilt.
 */
object TextCleaner {

    private const val HEADER_WINDOW = 6

    private class Row(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val height: Float get() = bottom - top
    }

    private class Analyzed(
        val rows: List<Row>,
        val candidates: List<Int>,
        val isolated: Set<Int>,
        val lineHeight: Float,
    )

    fun process(pages: List<RawPage>): List<CleanPage> {
        val analyzed = pages.map { analyze(it) }
        val removed = analyzed.map { mutableSetOf<Int>() }
        val printed = arrayOfNulls<Int>(pages.size)

        // 1. Lines that are only a page number ("12", "- 12 -", "• 12 •")
        analyzed.forEachIndexed { i, a ->
            for (idx in a.candidates) {
                val n = pureNumberOf(a.rows[idx].text)
                if (n != null) {
                    if (printed[i] == null) printed[i] = n
                    removed[i].add(idx)
                }
            }
        }

        // 2. Running headers / footers: isolated top/bottom lines whose letters
        //    repeat on another page close by (book title, chapter name, ...).
        val keys: List<List<Pair<Int, String>>> = analyzed.mapIndexed { i, a ->
            a.candidates.filter { it !in removed[i] }.map { it to headerKey(a.rows[it].text) }
        }
        keys.forEachIndexed { i, list ->
            for ((idx, key) in list) {
                if (key.length < 3) continue
                val from = max(0, i - HEADER_WINDOW)
                val to = min(keys.lastIndex, i + HEADER_WINDOW)
                var repeated = false
                for (j in from..to) {
                    if (j == i) continue
                    if (keys[j].any { similar(key, it.second) }) {
                        repeated = true
                        break
                    }
                }
                if (repeated) {
                    removed[i].add(idx)
                    if (printed[i] == null) printed[i] = numberInHeader(analyzed[i].rows[idx].text)
                }
            }
        }

        // 2b. Short isolated header/footer line with a page number at its edge
        //     ("Skrivnost Srži 1 · 5", "6 JAKOB KONDA", "l· 27") even if it doesn't repeat.
        analyzed.forEachIndexed { i, a ->
            for (idx in a.candidates) {
                if (idx in removed[i]) continue
                val text = a.rows[idx].text
                val n = numberInHeader(text) ?: continue
                val words = wordsIn(text)
                val outer = idx == 0 || idx == a.rows.lastIndex
                if ((words <= 4 && (outer || idx in a.isolated)) || (words <= 6 && idx in a.isolated)) {
                    removed[i].add(idx)
                    if (printed[i] == null) printed[i] = n
                }
            }
        }

        // 3. Paragraphs
        val bodies: List<MutableList<String>> =
            analyzed.mapIndexed { i, a -> buildParagraphs(a, removed[i]).toMutableList() }

        // 4. Word hyphenated across the page break: "poli-" | "tika je ..."
        for (i in 0 until bodies.size - 1) {
            val prev = bodies[i]
            val next = bodies[i + 1]
            if (prev.isEmpty() || next.isEmpty()) continue
            val last = prev.last()
            val first = next.first()
            if (endsWithHyphenatedWord(last) && first.firstOrNull()?.isLowerCase() == true) {
                val sp = first.indexOf(' ')
                val word = if (sp < 0) first else first.substring(0, sp)
                val rest = if (sp < 0) "" else first.substring(sp + 1).trim()
                prev[prev.lastIndex] = last.dropLast(1) + word
                if (rest.isEmpty()) next.removeAt(0) else next[0] = rest
            }
        }

        // 5. Labels from printed numbers, falling back to previous + 1
        val labels = assignLabels(printed.toList())
        return pages.indices.map { CleanPage(labels[it], printed[it], bodies[it]) }
    }

    /** Printed page numbers -> label per page. Unreadable / implausible ones become previous + 1. */
    fun assignLabels(printed: List<Int?>): List<Int> {
        val n = printed.size
        if (n == 0) return emptyList()
        val labels = arrayOfNulls<Int>(n)
        var last: Int? = null
        for (i in 0 until n) {
            val p = printed[i]
            var ok = false
            if (p != null) {
                val l = last
                // the next one or two pages must agree, so a single misread can't jump the count
                val confirmed = (i + 1 < n && printed[i + 1] == p + 1) || (i + 2 < n && printed[i + 2] == p + 2)
                val nextContradicts = i < n - 1 && printed[i + 1] != null && printed[i + 1] != p + 1
                ok = if (l == null) {
                    confirmed || !nextContradicts
                } else {
                    p == l + 1 || (p > l && p <= l + 40 && confirmed)
                }
            }
            val l = last
            labels[i] = if (ok) p else l?.plus(1)
            if (labels[i] != null) last = labels[i]
        }
        val firstKnown = labels.indexOfFirst { it != null }
        if (firstKnown < 0) return List(n) { it + 1 }
        val anchor = labels[firstKnown] ?: 1
        for (j in 0 until firstKnown) labels[j] = max(1, anchor - (firstKnown - j))
        return labels.map { it ?: 1 }
    }

    /** Jaccard similarity of the words of two pages (used to skip a page captured twice). */
    fun similarity(a: List<OcrLine>, b: List<OcrLine>): Float {
        val wa = wordSet(a)
        val wb = wordSet(b)
        if (wa.isEmpty() || wb.isEmpty()) return 0f
        val inter = wa.count { it in wb }
        return inter.toFloat() / (wa.size + wb.size - inter).toFloat()
    }

    fun wordCount(lines: List<OcrLine>): Int =
        lines.sumOf { line -> line.text.split(WHITESPACE).count { w -> w.any { it.isLetter() } } }

    // ---------------------------------------------------------------- analysis

    private fun analyze(page: RawPage): Analyzed {
        val lines = columnOrder(page.lines.filter { it.text.isNotBlank() && it.bottom > it.top }, page.width)
        val rows = lines.flatMap { groupRows(it) }
        val lh = median(rows.map { it.height }) ?: 0f
        val candidates = mutableListOf<Int>()
        val isolated = mutableSetOf<Int>()

        if (rows.size >= 3) {
            // typical gap between body lines: ignore the first and last gap (possible header/footer)
            val gaps = (0 until rows.size - 1).map { rows[it + 1].top - rows[it].bottom }
            val inner = if (gaps.size > 2) gaps.subList(1, gaps.size - 1) else emptyList()
            val gapMedian = median(inner.filter { it > 0f }) ?: (lh * 0.5f)
            val big = max(lh * 0.9f, gapMedian * 2.0f)
            fun gapAfter(i: Int) = rows[i + 1].top - rows[i].bottom
            fun gapBefore(i: Int) = rows[i].top - rows[i - 1].bottom

            // first and last row are always checked; removed only if they look like
            // a page number, repeat on nearby pages, or are short + isolated + numbered
            candidates.add(0)
            if (gapAfter(0) > big) isolated.add(0)
            if (rows.size >= 5) {
                candidates.add(1)
                if (gapAfter(1) > big) isolated.add(1)
            }
            val l = rows.lastIndex
            if (l !in candidates) {
                candidates.add(l)
                if (gapBefore(l) > big) isolated.add(l)
                if (rows.size >= 5 && (l - 1) !in candidates) {
                    candidates.add(l - 1)
                    if (gapBefore(l - 1) > big) isolated.add(l - 1)
                }
            }
        } else {
            rows.forEachIndexed { i, r -> if (pureNumberOf(r.text) != null) candidates.add(i) }
        }
        return Analyzed(rows, candidates, isolated, lh)
    }

    /**
     * If a stored "page" still holds two columns of text (open book that was not split,
     * or a piece of the neighbouring page), read the left column first, then the right one,
     * and drop a small fragment of the neighbouring page.
     */
    private fun columnOrder(lines: List<OcrLine>, width: Float): List<List<OcrLine>> {
        if (lines.size < 8) return listOf(lines)
        val boxes = lines.map { WordBox(it.left, it.top, it.right, it.bottom) }
        return when (val d = SpreadSplitter.decide(boxes, width, minBoxes = 8)) {
            is SplitDecision.Spread -> {
                val (left, right) = lines.partition { it.centerX < d.gutterX }
                listOf(left, right)
            }
            is SplitDecision.SingleTrimmed ->
                listOf(lines.filter { it.centerX >= d.keepFrom && it.centerX < d.keepTo })
            SplitDecision.Single -> listOf(lines)
        }
    }

    /** Merge OCR lines that sit on the same visual row (e.g. "12" left and a header right). */
    private fun groupRows(lines: List<OcrLine>): List<Row> {
        val sorted = lines.sortedBy { it.top }
        val groups = mutableListOf<MutableList<OcrLine>>()
        for (line in sorted) {
            val g = groups.lastOrNull()
            if (g != null) {
                val gTop = g.minOf { it.top }
                val gBottom = g.maxOf { it.bottom }
                val overlap = min(gBottom, line.bottom) - max(gTop, line.top)
                val minH = min(gBottom - gTop, line.height)
                val disjoint = g.all { it.right <= line.left || it.left >= line.right }
                val shortPiece = wordsIn(line.text) <= 5 || g.all { wordsIn(it.text) <= 5 }
                if (minH > 0f && overlap > 0.5f * minH && disjoint && shortPiece) {
                    g.add(line)
                    continue
                }
            }
            groups.add(mutableListOf(line))
        }
        return groups.map { g ->
            val s = g.sortedBy { it.left }
            Row(
                text = s.joinToString(" ") { it.text.trim() },
                left = s.minOf { it.left },
                top = s.minOf { it.top },
                right = s.maxOf { it.right },
                bottom = s.maxOf { it.bottom },
            )
        }
    }

    /** Words with a letter or digit ("Skrivnost Srži l · 41" -> 4). */
    private fun wordsIn(text: String): Int = text.trim().split(WHITESPACE).count { w -> w.any { it.isLetterOrDigit() } }

    private fun buildParagraphs(a: Analyzed, removed: Set<Int>): List<String> {
        val body = a.rows.filterIndexed { i, _ -> i !in removed }
        if (body.isEmpty()) return emptyList()
        val lh = if (a.lineHeight > 0f) a.lineHeight else (median(body.map { it.height }) ?: 1f)
        val rightMargin = percentile(body.map { it.right }, 0.8f)
        val steps = (0 until body.size - 1).map { body[it + 1].top - body[it].top }.filter { it > 0f }
        val step = median(steps) ?: (lh * 1.5f)

        val paragraphs = mutableListOf<String>()
        var current = StringBuilder(body[0].text.trim())
        for (i in 1 until body.size) {
            val prev = body[i - 1]
            val row = body[i]
            val text = row.text.trim()

            // left edge of the normal (not indented) lines around this one
            val around = ((i - 3)..(i + 3))
                .filter { it != i && it in body.indices }
                .map { body[it].left }
            val localLeft = around.minOrNull() ?: row.left
            val indented = row.left - localLeft > lh * 0.6f

            val bigGap = row.top - prev.top > step * 1.6f
            val prevShort = prev.right < rightMargin - lh * 2.5f
            val newParagraph = bigGap || indented || (prevShort && endsSentence(prev.text))

            if (newParagraph) {
                paragraphs.add(current.toString())
                current = StringBuilder(text)
            } else {
                joinLine(current, text)
            }
        }
        paragraphs.add(current.toString())
        return paragraphs.map { it.replace(WHITESPACE, " ").trim() }.filter { it.isNotEmpty() }
    }

    // ---------------------------------------------------------------- helpers

    private val WHITESPACE = Regex("\\s+")
    private val HYPHENS = charArrayOf('-', '‐', '‑', '¬', '­')
    private val PURE_NUMBER = Regex("^[\\s\\-–—•.·|*]*([0-9lIOo]{1,4})[\\s\\-–—•.·|*]*$")
    private val LEADING_NUMBER = Regex("^\\s*(\\d{1,4})\\s*[^\\d\\s].*$")
    private val TRAILING_NUMBER = Regex("^(?=.*[^\\d\\s\u00B7.\\-]).*?(\\d{1,4})\\s*$")

    /** "12", "- 12 -", "l2" (OCR mistake) -> 12. Anything with words -> null. */
    fun pureNumberOf(text: String): Int? {
        val m = PURE_NUMBER.matchEntire(text.trim()) ?: return null
        val raw = m.groupValues[1]
        if (raw.none { it.isDigit() }) return null
        val fixed = raw.map {
            when (it) {
                'l', 'I' -> '1'
                'O', 'o' -> '0'
                else -> it
            }
        }.joinToString("")
        return fixed.toIntOrNull()?.takeIf { it in 1..3000 }
    }

    /** "12   NASLOV KNJIGE" or "Prvo poglavje   13" -> number. */
    private fun numberInHeader(text: String): Int? {
        val t = text.trim()
        val m = LEADING_NUMBER.matchEntire(t) ?: TRAILING_NUMBER.matchEntire(t) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 1..3000 }
    }

    private fun headerKey(text: String): String = text.lowercase().filter { it.isLetter() }

    private fun similar(a: String, b: String): Boolean {
        if (a == b) return a.isNotEmpty()
        if (a.length < 3 || b.length < 3) return false
        val longest = max(a.length, b.length)
        val allowed = (longest * 0.2f).toInt()
        if (abs(a.length - b.length) > allowed) return false
        return levenshtein(a, b, allowed) <= allowed
    }

    private fun levenshtein(a: String, b: String, limit: Int): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > limit) return limit + 1
            val t = prev
            prev = cur
            cur = t
        }
        return prev[b.length]
    }

    private fun joinLine(sb: StringBuilder, next: String) {
        if (next.isEmpty()) return
        if (sb.isEmpty()) {
            sb.append(next)
            return
        }
        val last = sb[sb.length - 1]
        if (last in HYPHENS && sb.length >= 2 && sb[sb.length - 2].isLetter()) {
            val first = next[0]
            if (first.isLowerCase()) {
                // "poli-" + "tika" -> "politika"
                sb.setLength(sb.length - 1)
                sb.append(next)
                return
            }
            if (first.isLetterOrDigit()) {
                // real hyphen before a capital, e.g. "Avstro-" + "Ogrska"
                sb.setCharAt(sb.length - 1, '-')
                sb.append(next)
                return
            }
        }
        sb.append(' ').append(next)
    }

    private fun endsWithHyphenatedWord(s: String): Boolean =
        s.length >= 2 && s[s.length - 1] in HYPHENS && s[s.length - 2].isLetter()

    private fun endsSentence(s: String): Boolean {
        val c = s.trimEnd().lastOrNull() ?: return false
        return c in ".!?:…\"»«”“)'"
    }

    private fun wordSet(lines: List<OcrLine>): Set<String> =
        lines.flatMap { it.text.lowercase().split(NON_LETTER) }.filter { it.length >= 3 }.toSet()

    private val NON_LETTER = Regex("[^\\p{L}]+")

    private fun median(values: List<Float>): Float? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2f
    }

    private fun percentile(values: List<Float>, p: Float): Float {
        if (values.isEmpty()) return 0f
        val s = values.sorted()
        val idx = ((s.size - 1) * p).toInt().coerceIn(0, s.size - 1)
        return s[idx]
    }
}
