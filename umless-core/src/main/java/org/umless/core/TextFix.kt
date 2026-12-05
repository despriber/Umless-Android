package org.umless.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.TreeSet

/**
 * 识别结果与输出文本后处理（移植自桌面端 textfix.py，规范见 spec/asr.md 与 spec/output.md）：
 * 1. [fixCase]：修正 SenseVoice 输出的全大写英文（spec/asr.md）；常量与 spec/constants.json 的 asr 段一致。
 * 2. [applyGlossary] / [applyGlossaryWithSpans]：术语表纠错（大小写/分隔符/驼峰、英文近音拼写、中英混杂谐音、中文同音/近音词）。
 * 3. [convertChineseNumerals]：将口语数量、序号、小数、百分比与连续报数转为阿拉伯数字，保留成语与固定词。
 * 4. [convertChineseScript]：简繁中文确定性转换（基于 OpenCC s2tw / t2s 词表与单字表，严格幂等）。
 * 5. [formatOutput]：统一串联术语纠错、数字转换与简繁转换（润色结果与无 LLM 兜底共用）。
 */
object TextFix {
    // 常见英文短词（≤3 个字母、小写）：全大写时按单词处理改成小写；不在表里的短词视为缩写保留大写
    val COMMON_WORDS = listOf(
        "a", "ago", "ah", "all", "am", "an", "and", "any", "are", "as", "ask", "at",
        "bad", "be", "big", "but", "buy", "by", "can", "day", "did", "do", "few", "for",
        "get", "go", "got", "had", "has", "he", "her", "hey", "hi", "him", "his", "how",
        "if", "in", "is", "it", "its", "let", "lot", "man", "may", "me", "my", "new",
        "no", "nor", "not", "now", "of", "off", "oh", "old", "on", "one", "or", "our",
        "out", "own", "put", "run", "say", "see", "set", "she", "so", "the", "to", "too",
        "try", "two", "up", "us", "use", "was", "way", "we", "who", "why", "yes", "yet", "you",
    )
    const val SHORT_MAX = 3 // 不超过这个长度的全大写词才可能是缩写
    const val CJK_MIN = 0x2E80 // 码点 ≥ 此值视为中文语境（汉字、全角标点、假名、谚文、emoji 等）

    private val common = COMMON_WORDS.toHashSet()
    private const val WS = " \t\n\r\u000C\u000B" // 只认 ASCII 空白
    private val WS_RUN_RE = Regex("[ \t\n\r\u000C\u000B]+")
    private const val SENTENCE_END = ".!?。！？"
    private val TOKEN = Regex("[A-Za-z]+(?:['’][A-Za-z]+)*")

    /** 字符串上的半开区间 [start, end)（UTF-16 下标） */
    data class Span(val start: Int, val end: Int) : Comparable<Span> {
        override fun compareTo(other: Span): Int {
            val c = start.compareTo(other.start)
            return if (c != 0) c else end.compareTo(other.end)
        }
    }

    private class MutSpan(var start: Int, var end: Int)

    // ================================================================ 基础字符工具与词库加载

    private fun Char.isAsciiLetter() = this in 'A'..'Z' || this in 'a'..'z'
    private fun Char.isAsciiAlnum() = isAsciiLetter() || this in '0'..'9'
    private fun Char.isWs() = this in WS
    private fun Char.asciiLower() = if (this in 'A'..'Z') this + 32 else this
    private fun String.asciiLower() = String(CharArray(length) { this[it].asciiLower() })

    private fun isCjk(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2FA1F

    private class ZhTables(
        val s2tC: Map<Int, Int>,
        val s2tDiff: Map<String, String>,
        val s2tGuard: Set<String>,
        val s2tMax: Int,
        val t2sC: Map<Int, Int>,
        val t2sDiff: Map<String, String>,
        val t2sGuard: Set<String>,
        val t2sMax: Int,
        val pys: Map<Int, List<String>>,
        val cjkRev: Map<Int, List<Int>>,
    )

    @Volatile
    private var cachedTables: ZhTables? = null

    private fun tables(): ZhTables {
        cachedTables?.let { return it }
        synchronized(this) {
            cachedTables?.let { return it }
            val raw = Json.parseToJsonElement(Spec.text("zh_data.json")).jsonObject

            fun buildCharMap(arr: JsonArray): Map<Int, Int> {
                val a = Py.codePoints(arr[0].jsonPrimitive.content)
                val b = Py.codePoints(arr[1].jsonPrimitive.content)
                check(a.size == b.size) { "zh_data char map size mismatch: ${a.size} != ${b.size}" }
                val map = HashMap<Int, Int>(a.size * 2)
                for (i in a.indices) map[a[i]] = b[i]
                return map
            }

            fun buildPmap(diffObj: JsonObject, guardStr: String): Triple<Map<String, String>, Set<String>, Int> {
                val diff = HashMap<String, String>(diffObj.size * 2)
                var maxLen = 1
                for ((k, v) in diffObj) {
                    val s = v.jsonPrimitive.content
                    diff[k] = s
                    val kl = Py.len(k)
                    if (kl > maxLen) maxLen = kl
                }
                val parts = guardStr.split(' ')
                val guard = HashSet<String>(parts.size * 2)
                for (g in parts) {
                    if (g.isNotEmpty()) {
                        guard.add(g)
                        val gl = Py.len(g)
                        if (gl > maxLen) maxLen = gl
                    }
                }
                return Triple(diff, guard, maxLen)
            }

            val s2tC = buildCharMap(raw.getValue("s2t_chars") as JsonArray)
            val t2sC = buildCharMap(raw.getValue("t2s_chars") as JsonArray)
            val (s2tDiff, s2tGuard, s2tMax) = buildPmap(
                raw.getValue("s2t_diff").jsonObject,
                raw.getValue("s2t_guard").jsonPrimitive.content,
            )
            val (t2sDiff, t2sGuard, t2sMax) = buildPmap(
                raw.getValue("t2s_diff").jsonObject,
                raw.getValue("t2s_guard").jsonPrimitive.content,
            )

            val pys = HashMap<Int, MutableList<String>>(24_000)
            for ((syl, charsEl) in raw.getValue("pinyin").jsonObject) {
                for (cp in Py.codePoints(charsEl.jsonPrimitive.content)) {
                    pys.getOrPut(cp) { ArrayList(2) }.add(syl)
                }
            }

            // 保持与 Python t2s_c 遍历一致的反向映射
            val t2sArr = raw.getValue("t2s_chars") as JsonArray
            val tradCps = Py.codePoints(t2sArr[0].jsonPrimitive.content)
            val simpCps = Py.codePoints(t2sArr[1].jsonPrimitive.content)
            val cjkRev = HashMap<Int, MutableList<Int>>(t2sC.size * 2)
            for (i in tradCps.indices) {
                cjkRev.getOrPut(simpCps[i]) { ArrayList(2) }.add(tradCps[i])
            }

            return ZhTables(s2tC, s2tDiff, s2tGuard, s2tMax, t2sC, t2sDiff, t2sGuard, t2sMax, pys, cjkRev)
                .also { cachedTables = it }
        }
    }

    /** 单字繁转简（一对一码点映射，供指标规范化与术语比对使用） */
    fun toSimplifiedChar(cp: Int): Int = if (cp < 0x3400) cp else tables().t2sC[cp] ?: cp

    private fun fmmConvert(
        text: String,
        cmap: Map<Int, Int>,
        diff: Map<String, String>,
        guard: Set<String>,
        mlen: Int,
    ): String {
        val cps = Py.codePoints(text)
        val n = cps.size
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < n) {
            val cp = cps[i]
            if (cp < 0x3400) {
                sb.appendCodePoint(cp)
                i++
                continue
            }
            var matched = false
            for (length in minOf(mlen, n - i) downTo 2) {
                val sub = Py.fromCodePoints(cps, i, i + length)
                val d = diff[sub]
                if (d != null) {
                    sb.append(d)
                    i += length
                    matched = true
                    break
                }
                if (sub in guard) {
                    for (k in i until i + length) sb.appendCodePoint(cmap[cps[k]] ?: cps[k])
                    i += length
                    matched = true
                    break
                }
            }
            if (!matched) {
                sb.appendCodePoint(cmap[cp] ?: cp)
                i++
            }
        }
        return sb.toString()
    }

    /** 简繁中文确定性转换：script 为 "auto" / "simplified" / "traditional" */
    fun convertChineseScript(text: String, script: String = "auto"): String {
        if (text.isEmpty() || (script != "simplified" && script != "traditional")) return text
        val tb = tables()
        return if (script == "traditional") fmmConvert(text, tb.s2tC, tb.s2tDiff, tb.s2tGuard, tb.s2tMax)
        else fmmConvert(text, tb.t2sC, tb.t2sDiff, tb.t2sGuard, tb.t2sMax)
    }

    // ================================================================ 1. SenseVoice 大小写修正（spec/asr.md）

    /** 紧贴单词的字符是数字、下划线或拉丁扩展字母：说明是型号 / 标识符 / 外文单词的一部分，不改大小写 */
    private fun Char.glued() = this in '0'..'9' || this == '_' || code in 0x80..0x2FF

    /** 术语 [words] 在 [i] 处的匹配终点；不匹配返回 -1。只做 ASCII 大小写不敏感，词间是 ≥1 个 ASCII 空白 */
    private fun matchAt(text: String, i: Int, words: List<String>): Int {
        var p = i
        for ((k, w) in words.withIndex()) {
            if (k > 0) {
                if (p >= text.length || !text[p].isWs()) return -1
                while (p < text.length && text[p].isWs()) p++
            }
            if (p + w.length > text.length) return -1
            for (j in w.indices) if (text[p + j].asciiLower() != w[j].asciiLower()) return -1
            p += w.length
        }
        return p
    }

    /** 按 spec/asr.md 恢复大小写，返回新文本和被替换的区间（左闭右开） */
    private fun applyGlossaryCase(input: String, glossary: List<String>): Pair<String, List<MutSpan>> {
        val terms = glossary.map { g -> g.trim { it.isWs() } }
            .filter { g -> g.any { it.isAsciiLetter() } }
            .sortedByDescending { it.codePointCount(0, it.length) } // 长词优先；稳定排序，同长度保持原顺序
        var text = input
        val spans = mutableListOf<MutSpan>()
        for (term in terms) {
            val words = term.split(WS_RUN_RE)
            var s = 0
            while (s < text.length) {
                val e = matchAt(text, s, words)
                val ok = e >= 0 &&
                    (s == 0 || !text[s - 1].isAsciiAlnum()) && (e == text.length || !text[e].isAsciiAlnum()) &&
                    spans.none { s < it.end && it.start < e }
                if (!ok) {
                    s++
                    continue
                }
                val delta = term.length - (e - s)
                text = text.substring(0, s) + term + text.substring(e)
                for (sp in spans) if (sp.start >= e) { sp.start += delta; sp.end += delta }
                spans.add(MutSpan(s, s + term.length))
                s += term.length
            }
        }
        return text to spans
    }

    /** 从下标 i 起按 step 方向跳过空白后的第一个字符；到头返回 null */
    private fun neighbor(text: String, start: Int, step: Int): Char? {
        var i = start
        while (i in text.indices && text[i].isWs()) i += step
        return if (i in text.indices) text[i] else null
    }

    /** 单词孤立地夹在中文里（如"A 股""IT 部门"）：两侧都不是英文单词，且至少一侧是中文语境字符 */
    private fun inCjk(text: String, s: Int, e: Int): Boolean {
        val left = neighbor(text, s - 1, -1)
        val right = neighbor(text, e, 1)
        if (left?.isAsciiLetter() == true || right?.isAsciiLetter() == true) return false
        return (left != null && left.code >= CJK_MIN) || (right != null && right.code >= CJK_MIN)
    }

    private fun sentenceStart(text: String, s: Int): Boolean {
        val prev = neighbor(text, s - 1, -1)
        return prev == null || prev in SENTENCE_END
    }

    private fun fixWord(text: String, s: Int, e: Int): String {
        val w = text.substring(s, e)
        if (w.any { it in 'a'..'z' }) return w // 已有小写字母：模型或用户给出的大小写，不动
        if ((s > 0 && text[s - 1].glued()) || (e < text.length && text[e].glued())) return w
        if (w == "I" || (w[0] == 'I' && (w[1] == '\'' || w[1] == '’'))) return "I" + w.substring(1).asciiLower() // I、I'm、I'll …
        val plain = '\'' !in w && '’' !in w
        if (plain && w.length <= SHORT_MAX && (w.asciiLower() !in common || inCjk(text, s, e))) {
            return w // 缩写（GPU、API、OK），或夹在中文里的单个短词
        }
        val lower = w.asciiLower()
        return if (sentenceStart(text, s)) lower[0].uppercaseChar() + lower.substring(1) else lower
    }

    /** 修正全大写英文：先按术语表恢复写法，再把普通单词改成小写、句首大写，缩写保留大写 */
    fun fixCase(input: String, glossary: List<String>): String {
        if (input.none { it.isAsciiLetter() }) return input
        val (text, spans) = applyGlossaryCase(input, glossary)
        val out = StringBuilder(text.length)
        var last = 0
        for (m in TOKEN.findAll(text)) {
            val s = m.range.first
            val e = m.range.last + 1
            if (spans.any { s < it.end && it.start < e }) continue // 术语表替换出来的词
            out.append(text, last, s).append(fixWord(text, s, e))
            last = e
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    // ================================================================ 2. 增强术语表纠错（applyGlossary）

    private val CJK_STOP_CHARS: Set<Int> = (
        "的了着过吗呢吧啊呀哦嗯呃不没很太更最都也还就才只刚正再又在是有" +
            "我你他她它这那哪谁和与或把被用看写跑调装做学从到去来对给让比跟及等想能会要个为"
        ).let { s -> Py.codePoints(s).toHashSet() }

    private val SINGLE_CJK_TRANSLIT_BLOCK: Set<Int> = (
        "买卖拍排改开按向将由随带拿发加配建删查设转换分合存读导拉推切起停" +
            "大小新旧好真假全半多少高低快慢长短行页条段块层种类次版"
        ).let { s -> Py.codePoints(s).toHashSet() }

    private val COMMON_CJK_WORDS: Set<String> = hashSetOf(
        "不是", "就是", "这是", "那是", "也是", "还是", "只是", "都是", "全是", "真是", "正是", "可是", "但是",
        "因为", "所以", "可以", "可能", "没有", "已经", "自己", "我们", "你们", "他们", "她们", "它们", "大家",
        "什么", "怎么", "这么", "那么", "这个", "那个", "哪个", "一个", "一些", "一下", "一样", "一直", "一定",
        "一般", "一起", "其实", "知道", "觉得", "需要", "如果", "虽然", "或者", "而且", "然后", "不过", "时候",
        "地方", "问题", "事情", "工作", "时间", "现在", "今天", "明天", "昨天", "全力", "事实", "试试", "公事",
        "公式", "权利", "权力", "开始", "结束", "使用", "进行", "通过", "发现", "出现", "完成", "应该",
    )

    private val PARTICLE_CHARS: Set<Int> = Py.codePoints("的了着过吗呢吧啊呀哦嗯呃").toHashSet()
    private val PRON_NEG_CHARS: Set<Int> = Py.codePoints("我你他她它这那哪谁不没").toHashSet()

    private val SPLIT_SEP_RE = Regex("[ \t._-]+")
    private val RUN_RE = Regex("[A-Za-z0-9+]+|[^A-Za-z0-9+]+")
    private val CAMEL_SPLIT = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val ASCII_WORD_SEQ = Regex("[A-Za-z0-9]+(?:[ \t-]+(?=[A-Za-z0-9])[A-Za-z0-9]+)*")
    private val ASCII_SUBWORD = Regex("[A-Za-z0-9]+")

    private val NON_ALNUM_RE = Regex("[^a-z0-9]")
    private val PH_RE = Regex("ph")
    private val CK_RE = Regex("ck")
    private val QU_RE = Regex("qu")
    private val KN_HEAD_RE = Regex("^kn")
    private val WR_HEAD_RE = Regex("^wr")
    private val SOFT_C_RE = Regex("c(?=[eiy])")
    private val O_DIPH_RE = Regex("(?:au|aw|ou|ow)")
    private val I_DIPH_RE = Regex("(?:ea|ee|ie)")
    private val OO_RE = Regex("oo")
    private val DUP_LETTER_RE = Regex("([a-z])\\1+")

    private data class GlossaryEntry(val src: String, val target: String, val explicit: Boolean)

    private fun parseGlossary(glossary: List<String>): List<GlossaryEntry> {
        val entries = ArrayList<GlossaryEntry>(glossary.size * 2)
        val seen = HashSet<GlossaryEntry>()
        for (raw in glossary) {
            val item = raw.trim { it.isWs() }
            if (item.isEmpty()) continue
            var explicit = false
            for (sep in listOf("->", "=>")) {
                val idx = item.indexOf(sep)
                if (idx >= 0) {
                    val left = item.substring(0, idx).trim { it.isWs() }
                    val right = item.substring(idx + sep.length).trim { it.isWs() }
                    if (left.isNotEmpty() && right.isNotEmpty()) {
                        val rightCps = Py.codePoints(right)
                        val rightExp = rightCps.size == 1 && isCjk(rightCps[0])
                        for (pair in listOf(GlossaryEntry(left, right, true), GlossaryEntry(right, right, rightExp))) {
                            if (seen.add(pair)) entries.add(pair)
                        }
                        explicit = true
                    }
                    break
                }
            }
            if (!explicit) {
                val pair = GlossaryEntry(item, item, false)
                if (seen.add(pair)) entries.add(pair)
            }
        }
        return entries.sortedWith(
            compareByDescending<GlossaryEntry> { Py.len(it.src) }
                .thenByDescending { if (it.explicit) 1 else 0 }
        )
    }

    private fun escapeRegexCp(cp: Int): String = when {
        cp > 0xFFFF -> "\\x{${cp.toString(16)}}"
        cp.toChar() in "\\^$.|?*+()[]{}-" -> "\\${cp.toChar()}"
        else -> cp.toChar().toString()
    }

    private fun escapeRegex(s: String): String {
        val sb = StringBuilder(s.length + 4)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            sb.append(escapeRegexCp(cp))
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun termPattern(term: String): Regex {
        val parts = term.split(WS_RUN_RE).filter { it.isNotEmpty() }
        return Regex(parts.joinToString("[ \t\n\r\u000C\u000B]+") { escapeRegex(it) }, RegexOption.IGNORE_CASE)
    }

    private fun overlaps(s: Int, e: Int, spans: List<Span>): Boolean =
        spans.any { s < it.end && it.start < e }

    private fun replaceSpan(text: String, s: Int, e: Int, target: String, spans: List<Span>): Pair<String, List<Span>> {
        val delta = target.length - (e - s)
        val newText = text.substring(0, s) + target + text.substring(e)
        val newSpans = ArrayList<Span>(spans.size + 1)
        for (sp in spans) {
            newSpans.add(if (sp.start >= e) Span(sp.start + delta, sp.end + delta) else sp)
        }
        newSpans.add(Span(s, s + target.length))
        return newText to newSpans
    }

    private fun splitTermParts(term: String): List<String> {
        val parts = ArrayList<String>()
        for (chunk in term.split(SPLIT_SEP_RE)) {
            if (chunk.isEmpty()) continue
            for (m in RUN_RE.findAll(chunk)) {
                val run = m.value
                if (run[0].isAsciiAlnum()) {
                    for (p in CAMEL_SPLIT.split(run)) if (p.isNotEmpty()) parts.add(p)
                } else {
                    parts.add(run)
                }
            }
        }
        return parts
    }

    private fun cjkEquivRegex(s: String): String {
        val tb = tables()
        val sb = StringBuilder(s.length * 4)
        for (cp in Py.codePoints(s)) {
            if (!isCjk(cp)) {
                sb.append(escapeRegexCp(cp))
                continue
            }
            val simp = tb.t2sC[cp] ?: cp
            val alts = TreeSet<Int>()
            alts.add(cp)
            alts.add(simp)
            alts.add(tb.s2tC[simp] ?: simp)
            tb.cjkRev[simp]?.let { alts.addAll(it) }
            if (alts.size == 1) {
                sb.append(escapeRegexCp(cp))
            } else {
                sb.append('[')
                for (a in alts) sb.append(escapeRegexCp(a))
                sb.append(']')
            }
        }
        return sb.toString()
    }

    private fun asciiBoundaryOk(text: String, s: Int, e: Int, src: String): Boolean {
        val leftAlnum = src.first().isAsciiAlnum()
        val rightAlnum = src.last().isAsciiAlnum()
        if (leftAlnum && s > 0 && text[s - 1].isAsciiAlnum()) return false
        if (rightAlnum && e < text.length && text[e].isAsciiAlnum()) return false
        return true
    }

    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.length]
    }

    private fun enInit(ch: Char): String {
        return when (val c = ch.asciiLower()) {
            'c', 'k', 'q' -> "k"
            'v', 'w' -> "v"
            else -> c.toString()
        }
    }

    private fun enPhonetic(word: String): String {
        var s = NON_ALNUM_RE.replace(word.asciiLower(), "")
        if (s.isEmpty()) return ""
        s = PH_RE.replace(s, "f")
        s = CK_RE.replace(s, "k")
        s = QU_RE.replace(s, "kw")
        s = KN_HEAD_RE.replace(s, "n")
        s = WR_HEAD_RE.replace(s, "r")
        s = SOFT_C_RE.replace(s, "s")
        s = s.replace('c', 'k')
        s = O_DIPH_RE.replace(s, "o")
        s = I_DIPH_RE.replace(s, "i")
        s = OO_RE.replace(s, "u")
        s = DUP_LETTER_RE.replace(s, "$1")
        if (s.length > 3 && s.endsWith('e') && s[s.length - 2] !in "aeiou") {
            s = s.substring(0, s.length - 1)
        }
        return s
    }

    private fun isInflection(cand: String, base: String): Boolean =
        cand == "${base}s" || cand == "${base}es" || cand == "${base}ed" || cand == "${base}ing" || cand == "${base}er"

    private fun fuzzyPy(sylInput: String): String {
        var syl = sylInput
        if (syl.startsWith("zh") || syl.startsWith("ch") || syl.startsWith("sh")) {
            syl = syl[0] + syl.substring(2)
        } else if (syl.startsWith("l")) {
            syl = "n" + syl.substring(1)
        }
        syl = when {
            syl.endsWith("iang") -> syl.substring(0, syl.length - 4) + "ian"
            syl.endsWith("uang") -> syl.substring(0, syl.length - 4) + "uan"
            syl.endsWith("ang") || syl.endsWith("eng") || syl.endsWith("ing") -> syl.substring(0, syl.length - 1)
            else -> syl
        }
        return syl
    }

    private fun charPys(cp: Int): List<String> = tables().pys[cp] ?: emptyList()

    private fun pinyinSkeletonForEn(syls: List<String>): String {
        val parts = ArrayList<String>(syls.size)
        for ((idx, s) in syls.withIndex()) {
            if (idx < syls.size - 1 || syls.size > 1) {
                when (s) {
                    "ke", "de", "te", "ge", "le", "se", "ze",
                    "pu", "bu", "fu", "mu", "ku", "gu",
                    "si", "zi", "ci" -> {
                        parts.add(s.substring(0, 1))
                        continue
                    }
                }
            }
            parts.add(s)
        }
        var joined = parts.joinToString("")
        joined = joined.replace("ao", "o").replace("ou", "o").replace("ei", "e").replace("ui", "i")
        return enPhonetic(joined)
    }

    private fun enPartSkeleton(enPart: String): Set<String> {
        val low = enPart.asciiLower()
        val skels = LinkedHashSet<String>()
        skels.add(enPhonetic(low))
        if ('y' in low) {
            skels.add(enPhonetic(low.replace("y", "ai")))
            skels.add(enPhonetic(low.replace("y", "i")))
        }
        if ('v' in low) {
            skels.add(enPhonetic(low.replace("v", "we")))
            skels.add(enPhonetic(low.replace("v", "wei")))
        }
        return skels
    }

    private fun cjkMatchesEnPrefix(cjkCps: IntArray, enPart: String): Boolean {
        if (cjkCps.isEmpty() || cjkCps.size > 4) return false
        if (cjkCps.size == 1 && toSimplifiedChar(cjkCps[0]) in SINGLE_CJK_TRANSLIT_BLOCK) return false
        for (cp in cjkCps) {
            if (toSimplifiedChar(cp) in CJK_STOP_CHARS) return false
        }
        val pysOpts = Array(cjkCps.size) { idx -> charPys(cjkCps[idx]).take(4) }
        if (pysOpts.any { it.isEmpty() }) return false
        val enSkels = enPartSkeleton(enPart)
        val e0 = enInit(enPart[0])

        val chosen = ArrayList<String>(cjkCps.size)
        fun dfs(depth: Int): Boolean {
            if (depth == pysOpts.size) {
                val zhSkel = pinyinSkeletonForEn(chosen)
                if (zhSkel.isEmpty()) return false
                val z0 = enInit(zhSkel[0])
                val initOk = (e0 == z0) ||
                    (enPart[0].asciiLower() == 'g' && (z0 == "g" || z0 == "j")) ||
                    (enPart[0].asciiLower() == 'v' && z0 == "v")
                return initOk && enSkels.any { it.isNotEmpty() && lev(zhSkel, it) <= 1 }
            }
            for (py in pysOpts[depth]) {
                chosen.add(py)
                if (dfs(depth + 1)) return true
                chosen.removeAt(chosen.size - 1)
            }
            return false
        }
        return dfs(0)
    }

    /** 第 1 层：精确匹配、大小写不敏感匹配、分隔符/驼峰拆分连写匹配、中文简繁等价匹配 */
    private fun matchExactOrSplit(
        text: String,
        src: String,
        target: String,
        explicit: Boolean,
        spans: List<Span>,
    ): Pair<String, List<Span>> {
        val hasAscii = src.any { it.isAsciiLetter() }
        val srcCps = Py.codePoints(src)
        val hasCjk = srcCps.any { isCjk(it) }

        val patterns = ArrayList<Regex>(2)
        if (hasAscii && !hasCjk) {
            val parts = splitTermParts(src)
            val alnumLen = parts.sumOf { p -> p.count { it.isAsciiAlnum() } }
            if (parts.size >= 2 && alnumLen >= 4) {
                patterns.add(Regex(parts.joinToString("[ \t._-]*") { escapeRegex(it) }, RegexOption.IGNORE_CASE))
            }
            patterns.add(termPattern(src))
        } else if (hasCjk && !hasAscii) {
            if (srcCps.size >= 2 || explicit) {
                patterns.add(Regex(cjkEquivRegex(src)))
            }
        } else if (hasAscii && hasCjk) {
            val parts = splitTermParts(src)
            val segs = parts.map { p ->
                if (Py.codePoints(p).any { isCjk(it) }) cjkEquivRegex(p) else escapeRegex(p)
            }
            patterns.add(Regex(segs.joinToString("[ \t._-]*"), RegexOption.IGNORE_CASE))
        }

        var cur = text
        var curSpans = spans
        for (pat in patterns) {
            var pos = 0
            while (pos <= cur.length) {
                val m = pat.find(cur, pos) ?: break
                val s = m.range.first
                val e = m.range.last + 1
                if (e <= s) {
                    pos = s + 1
                    continue
                }
                if (!asciiBoundaryOk(cur, s, e, src) || overlaps(s, e, curSpans)) {
                    pos = s + 1
                    continue
                }
                val rep = replaceSpan(cur, s, e, target, curSpans)
                cur = rep.first
                curSpans = rep.second
                pos = s + target.length
            }
        }
        return cur to curSpans
    }

    /** 第 2 层：英文近音/近形纠错（如 "CLOUD COD" -> "Claude Code", "get hub" -> "GitHub"） */
    private fun matchFuzzyEnglish(
        text: String,
        src: String,
        target: String,
        spans: List<Span>,
    ): Pair<String, List<Span>> {
        if (Py.codePoints(src).any { isCjk(it) }) return text to spans
        val parts = splitTermParts(src).filter { p -> p.any { it.isAsciiAlnum() } }
        val termNorm = buildString {
            for (p in parts) for (c in p) if (c.isAsciiAlnum()) append(c.asciiLower())
        }
        if (termNorm.length < 5) return text to spans
        val termPhon = enPhonetic(termNorm)
        val kParts = parts.size

        var cur = text
        var curSpans = spans
        var pos = 0
        while (pos <= cur.length) {
            val m = ASCII_WORD_SEQ.find(cur, pos) ?: break
            val seqS = m.range.first
            val seqE = m.range.last + 1
            val words = ASCII_SUBWORD.findAll(m.value).map { wm ->
                Triple(seqS + wm.range.first, seqS + wm.range.last + 1, wm.value)
            }.toList()
            var replaced = false
            val maxW = minOf(words.size, kParts + 1)
            for (i in words.indices) {
                for (wlen in maxW downTo 1) {
                    if (i + wlen > words.size) continue
                    val ws = words[i].first
                    val we = words[i + wlen - 1].second
                    if (overlaps(ws, we, curSpans) || !asciiBoundaryOk(cur, ws, we, src)) continue
                    val candWords = words.subList(i, i + wlen).map { it.third }
                    val candNorm = buildString { for (w in candWords) append(w.asciiLower()) }
                    if (isInflection(candNorm, termNorm)) continue
                    if (enInit(candNorm[0]) != enInit(termNorm[0])) continue
                    if (wlen == kParts && kParts >= 2) {
                        var allInitsMatch = true
                        for (idx in 0 until kParts) {
                            if (enInit(candWords[idx][0]) != enInit(parts[idx][0])) {
                                allInitsMatch = false
                                break
                            }
                        }
                        if (!allInitsMatch) continue
                    }
                    val dist = lev(candNorm, termNorm)
                    val pdist = lev(enPhonetic(candNorm), termPhon)
                    val lenT = termNorm.length
                    val ok = (lenT >= 5 && dist <= 1 && (lenT >= 6 || candNorm.last() == termNorm.last() || pdist == 0)) ||
                        (lenT >= 8 && dist <= 2 && pdist <= 1) ||
                        (lenT >= 9 && kParts >= 2 && wlen == kParts && dist <= 3 && pdist <= 1)
                    if (ok) {
                        val rep = replaceSpan(cur, ws, we, target, curSpans)
                        cur = rep.first
                        curSpans = rep.second
                        pos = ws + target.length
                        replaced = true
                        break
                    }
                }
                if (replaced) break
            }
            if (!replaced) pos = seqE
        }
        return cur to curSpans
    }

    /** 第 3 层：中英混杂音译纠错（如 "派 torch" -> "PyTorch", "克劳德 code" -> "Claude Code"） */
    private fun matchMixedTranslit(
        text: String,
        src: String,
        target: String,
        spans: List<Span>,
    ): Pair<String, List<Span>> {
        if (Py.codePoints(src).any { isCjk(it) }) return text to spans
        val parts = splitTermParts(src).filter { p -> p.any { it.isAsciiLetter() } }
        val totalLen = parts.sumOf { it.length }
        if (parts.size < 2 || totalLen < 5) return text to spans
        val enTail = parts.last()
        val enHead = parts.dropLast(1).joinToString("")
        if (enTail.length < 3 || enHead.isEmpty()) return text to spans
        val tailPat = Regex(escapeRegex(enTail), RegexOption.IGNORE_CASE)

        var cur = text
        var curSpans = spans
        var pos = 0
        while (pos <= cur.length) {
            val m = tailPat.find(cur, pos) ?: break
            val ts = m.range.first
            val te = m.range.last + 1
            if ((ts > 0 && cur[ts - 1].isAsciiAlnum()) || (te < cur.length && cur[te].isAsciiAlnum())) {
                pos = ts + 1
                continue
            }
            var j = ts
            while (j > 0 && (cur[j - 1] == ' ' || cur[j - 1] == '\t')) j--

            // 向左收集最多 4 个紧邻码点
            val starts = IntArray(5)
            val leftCps = IntArray(4)
            starts[0] = j
            var maxCjk = 0
            var curIdx = j
            while (maxCjk < 4 && curIdx > 0) {
                val cp = Character.codePointBefore(cur, curIdx)
                curIdx -= Character.charCount(cp)
                leftCps[maxCjk] = cp
                maxCjk++
                starts[maxCjk] = curIdx
            }

            var matchedS = -1
            for (cjkLen in maxCjk downTo 1) {
                val cs = starts[cjkLen]
                val subCps = IntArray(cjkLen) { k -> leftCps[cjkLen - 1 - k] }
                if (!subCps.all { isCjk(it) }) continue
                if (overlaps(cs, te, curSpans)) continue
                if (cjkMatchesEnPrefix(subCps, enHead)) {
                    matchedS = cs
                    break
                }
            }
            if (matchedS >= 0) {
                val rep = replaceSpan(cur, matchedS, te, target, curSpans)
                cur = rep.first
                curSpans = rep.second
                pos = matchedS + target.length
            } else {
                pos = te
            }
        }
        return cur to curSpans
    }

    /** 第 4 层：纯中文术语的同音 / 近音（平翘舌、前后鼻音、鼻边音）纠错 */
    private fun matchCjkHomophone(
        text: String,
        src: String,
        target: String,
        spans: List<Span>,
    ): Pair<String, List<Span>> {
        val srcCps = Py.codePoints(src)
        if (srcCps.isEmpty() || !srcCps.all { isCjk(it) } || srcCps.size < 2) return text to spans
        val mLen = srcCps.size
        val srcSimp = IntArray(mLen) { toSimplifiedChar(srcCps[it]) }
        val srcPys = Array(mLen) { charPys(srcCps[it]) }
        if (srcPys.any { it.isEmpty() }) return text to spans
        val srcPysSets = Array(mLen) { srcPys[it].toHashSet() }
        val srcFuzzy = Array(mLen) { idx -> srcPys[idx].mapTo(HashSet()) { fuzzyPy(it) } }

        var cur = text
        var curSpans = spans
        var i = 0
        val subCps = IntArray(mLen)
        val subSimp = IntArray(mLen)

        while (i < cur.length) {
            val step = Character.charCount(cur.codePointAt(i))
            // 取从 i 起的 mLen 个码点
            var p = i
            var count = 0
            var allCjk = true
            while (count < mLen && p < cur.length) {
                val cp = cur.codePointAt(p)
                if (!isCjk(cp)) {
                    allCjk = false
                    break
                }
                subCps[count] = cp
                subSimp[count] = toSimplifiedChar(cp)
                p += Character.charCount(cp)
                count++
            }
            if (!allCjk) {
                i += step
                continue
            }
            if (count < mLen) break
            val end = p
            if (overlaps(i, end, curSpans)) {
                i += step
                continue
            }

            if (subSimp.contentEquals(srcSimp)) {
                if (cur.substring(i, end) != target) {
                    val rep = replaceSpan(cur, i, end, target, curSpans)
                    cur = rep.first
                    curSpans = rep.second
                    i += target.length
                    continue
                }
                curSpans = curSpans + Span(i, end)
                i = end
                continue
            }

            val subSimpStr = Py.fromCodePoints(subSimp)
            if (subSimpStr in COMMON_CJK_WORDS) {
                i += step
                continue
            }

            var exactCnt = 0
            var fuzzyCnt = 0
            var sameHanzi = 0
            var blocked = false
            for (k in 0 until mLen) {
                val sc = subSimp[k]
                val tc = srcSimp[k]
                if (sc == tc) {
                    sameHanzi++
                    exactCnt++
                    fuzzyCnt++
                    continue
                }
                if (mLen == 2 && sc in CJK_STOP_CHARS) {
                    blocked = true
                    break
                }
                if (mLen >= 3 && (k == 0 || k == mLen - 1) && sc in PARTICLE_CHARS) {
                    blocked = true
                    break
                }
                val cpPys = charPys(subCps[k])
                if (cpPys.isEmpty()) {
                    blocked = true
                    break
                }
                if (cpPys.any { it in srcPysSets[k] }) {
                    exactCnt++
                    fuzzyCnt++
                } else if (cpPys.any { fuzzyPy(it) in srcFuzzy[k] }) {
                    fuzzyCnt++
                } else {
                    blocked = true
                    break
                }
            }
            if (blocked) {
                i += step
                continue
            }

            val ok = if (mLen == 2) {
                (exactCnt == 2) || (fuzzyCnt == 2 && sameHanzi >= 1)
            } else {
                val pronBlocked = mLen == 3 && sameHanzi == 0 && subSimp.any { it in PRON_NEG_CHARS }
                !pronBlocked && (exactCnt == mLen || (fuzzyCnt == mLen && exactCnt >= mLen - 1 && sameHanzi >= 1))
            }

            if (ok) {
                val rep = replaceSpan(cur, i, end, target, curSpans)
                cur = rep.first
                curSpans = rep.second
                i += target.length
            } else {
                i += step
            }
        }
        return cur to curSpans
    }

    /** 应用增强术语表纠错，同时返回术语命中的区间（供后续数字/简繁步骤保护专有名词） */
    fun applyGlossaryWithSpans(text: String, glossary: List<String>): Pair<String, List<Span>> {
        if (text.isEmpty() || glossary.isEmpty()) return text to emptyList()
        val entries = parseGlossary(glossary)
        if (entries.isEmpty()) return text to emptyList()
        var cur = text
        var spans: List<Span> = emptyList()
        // 先跑所有精确 / 拆分 / 简繁等价匹配，再跑近音 / 音译 / 同音模糊匹配，避免模糊匹配抢占精确词
        for ((src, target, explicit) in entries) {
            val r = matchExactOrSplit(cur, src, target, explicit, spans)
            cur = r.first
            spans = r.second
        }
        for ((src, target, _) in entries) {
            var r = matchFuzzyEnglish(cur, src, target, spans)
            cur = r.first; spans = r.second
            r = matchMixedTranslit(cur, src, target, spans)
            cur = r.first; spans = r.second
            r = matchCjkHomophone(cur, src, target, spans)
            cur = r.first; spans = r.second
        }
        return cur to spans
    }

    /** 应用增强术语表纠错 */
    fun applyGlossary(text: String, glossary: List<String>): String =
        applyGlossaryWithSpans(text, glossary).first

    // ================================================================ 3. 中文数字 → 阿拉伯数字（convertChineseNumerals）

    private val DIGITS: Map<Int, Long> = mapOf(
        '零'.code to 0L, '〇'.code to 0L, '一'.code to 1L, '二'.code to 2L, '两'.code to 2L, '兩'.code to 2L,
        '三'.code to 3L, '四'.code to 4L, '五'.code to 5L, '六'.code to 6L, '七'.code to 7L, '八'.code to 8L, '九'.code to 9L,
    )

    private val SEQ_DIGITS: Map<Int, Char> = mapOf(
        '零'.code to '0', '〇'.code to '0', '一'.code to '1', '二'.code to '2', '三'.code to '3',
        '四'.code to '4', '五'.code to '5', '六'.code to '6', '七'.code to '7', '八'.code to '8', '九'.code to '9', '幺'.code to '1',
    )

    private val SMALL_UNITS: Map<Int, Long> = mapOf('十'.code to 10L, '百'.code to 100L, '千'.code to 1000L)
    private val LARGE_UNITS: Map<Int, Long> = mapOf(
        '万'.code to 10_000L, '萬'.code to 10_000L, '亿'.code to 100_000_000L, '億'.code to 100_000_000L,
    )
    private val NUM_CHARS: Set<Int> = (DIGITS.keys + SMALL_UNITS.keys + LARGE_UNITS.keys).toHashSet()
    private val NUM_OR_YAO: Set<Int> = (NUM_CHARS + '幺'.code).toHashSet()

    private val FIXED_NUM_WORDS = listOf(
        // 四字及多字成语/固定词
        "一模一样", "一心一意", "一生一世", "一言一行", "一举一动", "一点一滴", "一字一句", "一针一线", "一朝一夕",
        "一草一木", "一举两得", "一石二鸟", "一分为二", "一刀两断", "一来二去", "一清二楚", "一干二净", "一穷二白",
        "一五一十", "一呼百应", "一了百了", "一劳永逸", "一目十行", "一本万利", "一泻千里", "一日千里", "一言九鼎",
        "一成不变", "一知半解", "一见钟情", "一帆风顺", "一鸣惊人", "一气呵成", "一拍即合", "一目了然", "一视同仁",
        "一席之地", "一臂之力", "一技之长", "一败涂地", "一无所有", "一筹莫展", "一塌糊涂", "一日三餐", "一举多得",
        "一概而论", "一针见血", "一锤定音", "一鼓作气", "一尘不染", "一网打尽", "一脉相承", "一如既往", "一厢情愿",
        "一落千丈", "一步到位", "一步一步", "一点一点", "有一说一",
        "一本正经", "一笔勾销", "一笔带过", "一盘散沙", "一年一度", "一元复始", "冰山一角", "胡说八道", "三天两头", "六道轮回",
        "独一无二", "数一数二", "略知一二", "百里挑一", "万无一失", "万众一心", "九牛一毛", "九死一生", "十有八九",
        "八九不离十", "十拿九稳", "十全十美", "十面埋伏", "十万火急", "三七二十一", "三下五除二", "三心二意",
        "三言两语", "三番五次", "三令五申", "三长两短", "三头六臂", "三五成群", "乱七八糟", "七上八下", "七嘴八舌",
        "七手八脚", "七零八落", "七拼八凑", "四面八方", "四平八稳", "四通八达", "四分五裂", "四舍五入", "四海一家",
        "五花八门", "五颜六色", "五湖四海", "五光十色", "五体投地", "六神无主", "八仙过海", "九九八十一", "九霄云外",
        "百发百中", "百依百顺", "千方百计", "千军万马", "千变万化", "千差万别", "千辛万苦", "成千上万", "万紫千红",
        "千家万户", "千言万语", "千真万确", "千丝万缕",
        "第一时间", "第一人称", "第二人称", "第三人称", "第一印象", "第一要务", "第三世界", "第一桶金",
        // 三字与二字固定词
        "一会儿", "一下子", "一点儿", "一点点", "一辈子", "一瞬间", "一块儿", "一部分", "一系列", "一时间", "一团糟",
        "一个人", "一家人", "进一步", "下一步", "上一步", "退一步", "让一步", "下一个", "上一个", "前一个", "后一个",
        "一条龙", "一条心", "一根筋", "一杯羹", "一碗水", "老一套",
        "第一线", "第一手", "第三方", "第三者",
        "有一天", "有一点", "有一些", "有一阵", "二维码", "二进制", "三角形", "三明治", "零花钱", "零容忍", "零基础",
        "零距离",
        "一定", "一般", "一起", "一下", "一直", "一旦", "一共", "一律", "一致", "一再", "一带", "一面", "一边",
        "一些", "一切", "一样", "一同", "一齐", "一向", "一贯", "一流", "一味", "一概", "一并", "一举", "一经",
        "一连", "一旁", "一早", "一晚", "一生", "一时", "统一", "唯一", "单一", "专一", "不一",
        "如一", "合一", "逐一", "划一", "每一", "同一", "某一", "哪一", "另一", "这一", "那一",
        "二手", "二流", "三维", "三观", "三甲", "四季", "五官", "万能",
        "万物", "万事", "万幸", "百货", "百姓", "百科",
        "零散", "零食", "零件", "零售", "零钱", "零碎", "零星",
    )

    private val FIXED_BY_LEN: Map<Int, Set<String>> = FIXED_NUM_WORDS.groupBy { Py.len(it) }.mapValues { it.value.toHashSet() }
    private val FIXED_MAX_LEN: Int = FIXED_BY_LEN.keys.maxOrNull() ?: 0

    private val PROT_PATTERNS = listOf(
        Regex("(?:星期|周|礼拜)[一二三四五六日天]"),
        Regex("初[一二三四五六七八九十]"),
        Regex("(?:正月|腊月)"),
        Regex("([\\u4e00-\\u9fff])一\\1"),
        Regex("([\\u4e00-\\u9fff])复一\\1"),
        Regex("(?<![零〇一二两三四五六七八九十百千万亿])一((?![\\u3007零一二两三四五六七八九十百千万亿])[\\p{L}\\p{N}_])\\1"),
        Regex("十几二十"),
        Regex("(?<![零〇一二三四五六七八九点第])一一(?![零〇一二三四五六七八九])"),
        Regex("零零(?:散散|碎碎|星星|落落)"),
        Regex("([零一二两三四五六七八九十百千万])\\1([零一二两三四五六七八九十百千万])\\2"),
        Regex("(?<![零〇一二三四五六七八九点第])(?:一两|两三|二三|三四|三五|四五|五六|六七|七八|八九)[十百千万亿]?(?![零〇一二三四五六七八九])"),
        Regex("(?<![零〇一二三四五六七八九点第])十分(?![钟秒])"),
        Regex("八成(?=是|会|要|能|没|不)"),
        Regex("(?:[零〇一二两三四五六七八九十千万亿][零〇一二两三四五六七八九十百千万亿]*|[二两三四五六七八九]百|百[万亿][零〇一二两三四五六七八九十百千万亿]*)分之[零〇一二两三四五六七八九十百千万亿]+(?:点[零〇一二三四五六七八九]+)?"),
        Regex("(?<!分)之一"),
        Regex("(?<![零〇一二两三四五六七八九十百])千万"),
        Regex("(?<![零〇一二两三四五六七八九十百千])万一"),
        Regex("(?<![零〇一二两三四五六七八九十百千])(?:万分(?!之)|万岁)"),
        Regex("(?<![零〇一二两三四五六七八九十千])百度"),
        Regex("(?<![零〇一二两三四五六七八九百千])(?:十字|十足|十全)"),
        Regex("(?<![零〇一二两三四五六七八九十百千])一度(?!电)"),
        Regex("(?<![零〇一二两三四五六七八九十百千])三角(?!钱|硬币)"),
    )

    private val MULTI_UNITS = listOf(
        "摄氏度", "平方米", "千米", "公里", "厘米", "毫米", "千克", "公斤", "毫升",
        "分钟", "小时", "钟头", "秒钟", "星期", "礼拜", "块钱", "个月", "个人", "点钟", "点半", "点一刻",
    )

    private val UNITS_2_TO_9: Set<Int> = Py.codePoints(
        "个位名条件次遍趟场种类项款版期批组队套份张页本册篇章节目段行列层楼室栋座间台辆架艘支枝只双颗粒块元毛角倍" +
            "米克斤吨升度岁年天周月日号点分秒人步包瓶盒袋杯碗盘罐箱桶根棵朵匹道门集首封句笔"
    ).toHashSet()

    private val UNITS_FOR_ONE: Set<Int> = Py.codePoints(
        "个位名条件次遍趟项款版期批套份张页本册篇章行列层楼室栋座台辆架支只双颗元毛角倍米克斤吨升度岁年天周月秒" +
            "包瓶盒袋杯碗盘罐箱桶根棵朵集首封句笔"
    ).toHashSet()

    private val UNITS_FOR_ZERO: Set<Int> = Py.codePoints("度分元秒次个条点").toHashSet()
    private val TIME_PREFIX = Regex("(?:早上|早晨|上午|中午|下午|晚上|傍晚|凌晨|半夜|夜里)$")
    private val COLLOQ_SHORTHAND_UNITS: Set<Int> = Py.codePoints("块元米斤丈尺").toHashSet()
    private val SHORTHAND_TAILS: Set<Int> = Py.codePoints("的了呢吧啊呀左右高上下多").toHashSet()
    private val ONE_TO_NINE: Set<Int> = Py.codePoints("一二三四五六七八九").toHashSet()
    private val STRIP_LIST_PUNCT: Set<Int> = Py.codePoints(" \t\n\r,，、。！？!?；;：:").toHashSet()
    private val LIST_SEP: Set<Int> = Py.codePoints(" \t,，、/").toHashSet()
    private val CLOCK_TAILS: Set<Int> = Py.codePoints("钟半刻整").toHashSet()
    private val DOT_CLOCK_STOP: Set<Int> = Py.codePoints("点钟半刻整").toHashSet()

    private val TRAD_SHARED_CHARS: Set<Int> = Py.codePoints("台里后系余范谷舍卷云松板表面只杰恒占账").toHashSet()
    private val TW_TAI_TERMS: Set<String> = hashSetOf("台北", "台中", "台南", "台大", "台塑", "台泥", "台新", "台啤", "台西")

    private fun parseSection(sec: IntArray): Long? {
        if (sec.isEmpty() || Py.fromCodePoints(sec) == "二百五") return null

        var total = 0L
        var curDigit: Long? = null
        var hasUnit = false
        var lastUnit: Long? = null
        var zeroAfterUnit = false
        for (cp in sec) {
            val d = DIGITS[cp]
            if (d != null) {
                if (d == 0L) {
                    if (curDigit != null && curDigit != 0L) return null
                    curDigit = 0L
                    if (hasUnit) zeroAfterUnit = true
                    continue
                }
                if (curDigit != null && curDigit != 0L) return null
                curDigit = d
            } else {
                val u = SMALL_UNITS[cp] ?: return null
                if (lastUnit != null && u >= lastUnit) return null
                hasUnit = true
                if (curDigit == null) {
                    if (u == 10L && total == 0L) total += 10L else return null
                } else if (curDigit == 0L) {
                    return null
                } else {
                    total += curDigit * u
                }
                curDigit = null
                lastUnit = u
                zeroAfterUnit = false
            }
        }
        if (curDigit == 0L) return if (sec.size == 1) 0L else null
        if (curDigit != null) {
            if (hasUnit && !zeroAfterUnit && (lastUnit == 100L || lastUnit == 1000L)) {
                total += curDigit * (lastUnit / 10L)
            } else {
                total += curDigit
            }
        }
        return if (hasUnit || sec.size == 1) total else null
    }

    private fun parsePlaceValue(s: IntArray): Long? {
        if (s.isEmpty()) return null
        if (s.size == 1) {
            DIGITS[s[0]]?.let { return it }
            return if (s[0] == '十'.code) 10L else null
        }
        if (s[0] !in DIGITS && s[0] != '十'.code) return null

        val simp = IntArray(s.size) { idx ->
            when (val cp = s[idx]) {
                '萬'.code -> '万'.code
                '億'.code -> '亿'.code
                else -> cp
            }
        }
        var total = 0L
        var rem = simp
        var sawYi = false

        val yiIdx = rem.indexOf('亿'.code)
        if (yiIdx >= 0) {
            val head = rem.copyOfRange(0, yiIdx)
            rem = rem.copyOfRange(yiIdx + 1, rem.size)
            if (head.isEmpty() || rem.indexOf('亿'.code) >= 0) return null
            val hv = parsePlaceValue(head) ?: return null
            total += hv * 100_000_000L
            sawYi = true
            if (rem.size == 1) {
                val d = DIGITS[rem[0]]
                if (d != null && d != 0L) return total + d * 10_000_000L
            }
        }

        val wanIdx = rem.indexOf('万'.code)
        if (wanIdx >= 0) {
            var head = rem.copyOfRange(0, wanIdx)
            rem = rem.copyOfRange(wanIdx + 1, rem.size)
            if (head.isEmpty() || rem.indexOf('万'.code) >= 0) return null
            if (sawYi && (head[0] == '零'.code || head[0] == '〇'.code)) {
                var st = 0
                while (st < head.size && (head[st] == '零'.code || head[st] == '〇'.code)) st++
                if (st == head.size) return null
                head = head.copyOfRange(st, head.size)
            }
            val hv = parseSection(head) ?: return null
            total += hv * 10_000L
            if (rem.size == 1) {
                val d = DIGITS[rem[0]]
                if (d != null && d != 0L) return total + d * 1_000L
            }
        }

        if (rem.isNotEmpty()) {
            if (rem.size == 1 && (rem[0] == '零'.code || rem[0] == '〇'.code)) return null
            var start = 0
            while (start < rem.size && (rem[start] == '零'.code || rem[start] == '〇'.code)) start++
            if (start == rem.size) return null
            if (start > 0) rem = rem.copyOfRange(start, rem.size)
            val rv = parseSection(rem) ?: return null
            total += rv
        }
        return total
    }

    private fun startsWithAny(simpCps: IntArray, pos: Int, prefixes: List<String>): Boolean {
        for (p in prefixes) {
            val pcps = Py.codePoints(p)
            if (pos + pcps.size > simpCps.size) continue
            var ok = true
            for (k in pcps.indices) if (simpCps[pos + k] != pcps[k]) { ok = false; break }
            if (ok) return true
        }
        return false
    }

    private fun unitFollows(simpCps: IntArray, pos: Int, singleCp: Int?): Boolean {
        if (pos >= simpCps.size) return false
        if (startsWithAny(simpCps, pos, MULTI_UNITS)) return true
        val u = simpCps[pos]
        if (u == '节'.code && startsWithAny(simpCps, pos, listOf("节目", "节日", "节奏", "节点", "节省", "节制", "节能"))) return false
        if (u == '月'.code && startsWithAny(simpCps, pos, listOf("月亮", "月光", "月球", "月饼", "月色", "月牙"))) return false
        if (u == '升'.code && startsWithAny(simpCps, pos, listOf("升级", "升到", "升至", "升高", "升起", "升温", "升值", "升职", "升学", "升空", "升华"))) return false
        if (u == '行'.code && startsWithAny(simpCps, pos, listOf("行业", "行为", "行动", "行政", "行李", "行情", "行驶"))) return false
        if (u == '度'.code && startsWithAny(simpCps, pos, listOf("度过", "度假", "度量"))) return false
        if (u == '天'.code && startsWithAny(simpCps, pos, listOf("天下", "天空", "天气", "天才", "天然", "天堂"))) return false
        if (u == '道'.code && startsWithAny(simpCps, pos, listOf("道理", "道路", "道歉", "道德"))) return false
        if (u == '步'.code && startsWithAny(simpCps, pos, listOf("步骤", "步行", "步调", "步伐"))) return false
        if (u == '人'.code && startsWithAny(simpCps, pos, listOf("人生", "人类", "人民", "人间", "人物", "人才", "人工"))) return false
        if (u == '条'.code && startsWithAny(simpCps, pos, listOf("条件"))) return false
        if (u == '日'.code && (pos < 2 || simpCps[pos - 2] != '月'.code) && !startsWithAny(simpCps, pos, listOf("日游"))) return false
        if (singleCp == '零'.code || singleCp == '〇'.code) return u in UNITS_FOR_ZERO
        if (singleCp == '一'.code) {
            if (u == '点'.code) {
                val bStart = maxOf(0, pos - 3)
                val bEnd = maxOf(bStart, pos - 1)
                val before = Py.fromCodePoints(simpCps, bStart, bEnd)
                return TIME_PREFIX.containsMatchIn(before) || startsWithAny(simpCps, pos, listOf("点钟", "点半", "点一刻"))
            }
            if (u == '号'.code || u == '日'.code) return true
            if (u == '天'.code && pos >= 2 && (simpCps[pos - 2] == '前'.code || simpCps[pos - 2] == '头'.code || simpCps[pos - 2] == '后'.code)) {
                return false
            }
            return u in UNITS_FOR_ONE
        }
        return u in UNITS_2_TO_9
    }

    private fun standaloneOrList(simpCps: IntArray, prot: BooleanArray, s: Int, e: Int): Boolean {
        var ls = 0
        var le = simpCps.size
        while (ls < le && simpCps[ls] in STRIP_LIST_PUNCT) ls++
        while (le > ls && simpCps[le - 1] in STRIP_LIST_PUNCT) le--
        if (ls == s && le == e) return true

        var j = s - 1
        if (j >= 0 && simpCps[j] in LIST_SEP) {
            var hasComma = false
            while (j >= 0 && simpCps[j] in LIST_SEP) {
                hasComma = hasComma || (simpCps[j] == ','.code || simpCps[j] == '，'.code)
                j--
            }
            if (j >= 0 && !prot[j] && (simpCps[j] in SEQ_DIGITS || Character.isDigit(simpCps[j]))) {
                if (!hasComma || e == simpCps.size || !isCjk(simpCps[e])) return true
            }
        }
        j = e
        if (j < simpCps.size && simpCps[j] in LIST_SEP) {
            var hasComma = false
            while (j < simpCps.size && simpCps[j] in LIST_SEP) {
                hasComma = hasComma || (simpCps[j] == ','.code || simpCps[j] == '，'.code)
                j++
            }
            if (j < simpCps.size && !prot[j] && (simpCps[j] in SEQ_DIGITS || Character.isDigit(simpCps[j]))) {
                if (!hasComma || s == 0 || !isCjk(simpCps[s - 1])) return true
            }
        }
        return false
    }

    private fun isClockDot(simpCps: IntArray, numStart: Int, intVal: Long, fracCps: IntArray, afterFrac: Int): Boolean {
        if (afterFrac < simpCps.size && simpCps[afterFrac] in CLOCK_TAILS) return true
        if (intVal !in 0L..24L) return false
        if (fracCps.size == 2 && (fracCps[0] == '零'.code || fracCps[0] == '〇'.code) && fracCps[1] != '零'.code) {
            val before = Py.fromCodePoints(simpCps, maxOf(0, numStart - 2), numStart)
            if (TIME_PREFIX.containsMatchIn(before)) return true
            if (afterFrac < simpCps.size && simpCps[afterFrac] == '分'.code) return true
        }
        return false
    }

    private fun convertNumRun(simpCps: IntArray, prot: BooleanArray, s: Int, e: Int): String? {
        val sub = simpCps.copyOfRange(s, e)
        if (sub.all { it in SEQ_DIGITS }) {
            val stdCnt = sub.count { it != '幺'.code }
            if ((sub.size >= 3 && stdCnt >= 2) ||
                (sub.size == 2 && stdCnt == 2 && ('零'.code in sub || '〇'.code in sub))
            ) {
                return String(CharArray(sub.size) { SEQ_DIGITS.getValue(sub[it]) })
            }
            if (sub.size == 2 &&
                stdCnt == 2 &&
                s >= 2 &&
                simpCps[s - 1] in COLLOQ_SHORTHAND_UNITS &&
                (simpCps[s - 2] in NUM_CHARS || Character.isDigit(simpCps[s - 2])) &&
                (e == simpCps.size || !isCjk(simpCps[e]) || simpCps[e] in SHORTHAND_TAILS)
            ) {
                return String(CharArray(sub.size) { SEQ_DIGITS.getValue(sub[it]) })
            }
        }

        val value = parsePlaceValue(sub) ?: return null
        if (sub.size >= 2) return value.toString()

        val ch = sub[0]
        val prev = if (s > 0) simpCps[s - 1] else -1
        if (prev == '第'.code && ch != '两'.code && ch != '零'.code && ch != '〇'.code) return value.toString()
        if ((prev == '点'.code || prev == '點'.code) && s >= 2 && (simpCps[s - 2] in NUM_CHARS || Character.isDigit(simpCps[s - 2]))) {
            if (e < simpCps.size && simpCps[e] == '刻'.code) return null
            return value.toString()
        }
        if (ch == '十'.code) {
            return if (unitFollows(simpCps, e, null) || standaloneOrList(simpCps, prot, s, e)) "10" else null
        }
        if (unitFollows(simpCps, e, ch) || standaloneOrList(simpCps, prot, s, e)) return value.toString()
        if (prev in COLLOQ_SHORTHAND_UNITS &&
            ch in ONE_TO_NINE &&
            s >= 2 &&
            (simpCps[s - 2] in NUM_CHARS || Character.isDigit(simpCps[s - 2])) &&
            (e == simpCps.size || !isCjk(simpCps[e]) || simpCps[e] in SHORTHAND_TAILS)
        ) {
            return value.toString()
        }
        return null
    }

    /** 将口语中的数量、序号、小数、百分比与连续报数转为阿拉伯数字，保留成语与固定词语 */
    fun convertChineseNumerals(text: String, protectedSpans: List<Span> = emptyList()): String {
        if (text.isEmpty()) return text
        val cps = Py.codePoints(text)
        val n = cps.size
        val simpCps = IntArray(n) { toSimplifiedChar(cps[it]) }
        val simp = Py.fromCodePoints(simpCps)
        val prot = BooleanArray(n)

        for (sp in protectedSpans) {
            val cs = text.codePointCount(0, sp.start.coerceIn(0, text.length))
            val ce = text.codePointCount(0, sp.end.coerceIn(0, text.length))
            for (k in cs until ce) prot[k] = true
        }
        for (pat in PROT_PATTERNS) {
            for (m in pat.findAll(simp)) {
                val cs = simp.codePointCount(0, m.range.first)
                val ce = simp.codePointCount(0, m.range.last + 1)
                for (k in cs until ce) prot[k] = true
            }
        }
        for (i in 0 until n) {
            for (length in minOf(FIXED_MAX_LEN, n - i) downTo 2) {
                val set = FIXED_BY_LEN[length] ?: continue
                if (Py.fromCodePoints(simpCps, i, i + length) in set) {
                    if (length <= 3 && simpCps[i] == '一'.code && i > 0 && !prot[i - 1] &&
                        (simpCps[i - 1] == '十'.code || simpCps[i - 1] == '零'.code || simpCps[i - 1] == '〇'.code)
                    ) {
                        continue
                    }
                    for (k in i until i + length) prot[k] = true
                    break
                }
            }
        }

        fun matchNumEnd(start: Int, seqOnly: Boolean = false): Int {
            var j = start
            val pool = if (seqOnly) SEQ_DIGITS.keys else NUM_OR_YAO
            while (j < n && !prot[j] && simpCps[j] in pool) j++
            return j
        }

        val out = StringBuilder(text.length)
        var i = 0
        while (i < n) {
            if (prot[i]) {
                out.appendCodePoint(cps[i])
                i++
                continue
            }

            // 1. 百分比：百分之<整数或小数> -> <num>%
            if (i + 3 <= n && simpCps[i] == '百'.code && simpCps[i + 1] == '分'.code && simpCps[i + 2] == '之'.code &&
                !prot[i] && !prot[i + 1] && !prot[i + 2]
            ) {
                val ns = i + 3
                if (ns < n && simpCps[ns] == '百'.code && (ns + 1 == n || prot[ns + 1] || simpCps[ns + 1] !in NUM_CHARS)) {
                    out.append("100%")
                    i = ns + 1
                    continue
                }
                val ne = matchNumEnd(ns)
                if (ne > ns) {
                    val iv = parsePlaceValue(simpCps.copyOfRange(ns, ne))
                    if (iv != null) {
                        if (ne + 1 < n && !prot[ne] && simpCps[ne] == '点'.code) {
                            val fe = matchNumEnd(ne + 1, seqOnly = true)
                            val fsub = simpCps.copyOfRange(ne + 1, fe)
                            if (fsub.isNotEmpty() && '幺'.code !in fsub) {
                                val fdigits = String(CharArray(fsub.size) { SEQ_DIGITS.getValue(fsub[it]) })
                                out.append(iv).append('.').append(fdigits).append('%')
                                i = fe
                                continue
                            }
                        }
                        out.append(iv).append('%')
                        i = ne
                        continue
                    }
                }
            }

            // 2. 多段点号序列（版本号/IPv4：零点三点一 -> 0.3.1，三点十二点一 -> 3.12.1）、小数或普通数字段
            if (simpCps[i] in NUM_OR_YAO) {
                val ne = matchNumEnd(i)
                if (ne > i) {
                    if (ne + 1 < n && !prot[ne] && simpCps[ne] == '点'.code) {
                        val segs = ArrayList<IntArray>()
                        segs.add(simpCps.copyOfRange(i, ne))
                        var curE = ne
                        while (curE + 1 < n && !prot[curE] && simpCps[curE] == '点'.code) {
                            val nxtE = matchNumEnd(curE + 1)
                            if (nxtE == curE + 1) break
                            segs.add(simpCps.copyOfRange(curE + 1, nxtE))
                            curE = nxtE
                        }
                        if (segs.size >= 3 && !(curE < n && simpCps[curE] in DOT_CLOCK_STOP)) {
                            val parsedSegs = ArrayList<String>(segs.size)
                            for ((idxS, seg) in segs.withIndex()) {
                                if ('幺'.code in seg || (idxS > 0 && ('两'.code in seg || '兩'.code in seg))) break
                                if (seg.all { it in SEQ_DIGITS }) {
                                    parsedSegs.add(String(CharArray(seg.size) { SEQ_DIGITS.getValue(seg[it]) }))
                                } else {
                                    val pv = parsePlaceValue(seg) ?: break
                                    parsedSegs.add(pv.toString())
                                }
                            }
                            if (parsedSegs.size == segs.size) {
                                out.append(parsedSegs.joinToString("."))
                                i = curE
                                continue
                            }
                        }

                        val iv = parsePlaceValue(simpCps.copyOfRange(i, ne))
                        if (iv != null) {
                            val fe = matchNumEnd(ne + 1, seqOnly = true)
                            val fsub = simpCps.copyOfRange(ne + 1, fe)
                            if (fsub.isNotEmpty() &&
                                '幺'.code !in fsub &&
                                !(fe < n && simpCps[fe] == '点'.code) &&
                                !isClockDot(simpCps, i, iv, fsub, fe)
                            ) {
                                val fdigits = String(CharArray(fsub.size) { SEQ_DIGITS.getValue(fsub[it]) })
                                out.append(iv).append('.').append(fdigits)
                                i = fe
                                continue
                            }
                        }
                    }

                    val conv = convertNumRun(simpCps, prot, i, ne)
                    if (conv != null) {
                        out.append(conv)
                        i = ne
                        continue
                    }
                    for (k in i until ne) out.appendCodePoint(cps[k])
                    i = ne
                    continue
                }
            }

            out.appendCodePoint(cps[i])
            i++
        }
        return out.toString()
    }

    // ================================================================ 4. 统一输出格式化（formatOutput）

    private fun toSimplifiedChars(text: String): String {
        val cps = Py.codePoints(text)
        return Py.fromCodePoints(IntArray(cps.size) { toSimplifiedChar(cps[it]) })
    }

    /** 对润色结果或无 LLM 时的原始输出统一执行：术语纠错 → 阿拉伯数字转换 → 简繁转换 */
    fun formatOutput(
        text: String,
        glossary: List<String> = emptyList(),
        chineseScript: String = "auto",
        arabicNumerals: Boolean = false,
    ): String {
        if (text.isEmpty()) return text
        var (cur, spans) = applyGlossaryWithSpans(text, glossary)
        if (arabicNumerals) {
            cur = convertChineseNumerals(cur, protectedSpans = spans)
            if ((chineseScript == "simplified" || chineseScript == "traditional") && glossary.isNotEmpty()) {
                spans = applyGlossaryWithSpans(cur, glossary).second
            }
        }
        if (chineseScript == "simplified" || chineseScript == "traditional") {
            if (spans.isEmpty()) return convertChineseScript(cur, chineseScript)
            val tb = tables()
            val explicitVariants = HashSet<String>()
            for ((src, right, exp) in parseGlossary(glossary)) {
                if (exp && Py.codePoints(right).any { isCjk(it) } && toSimplifiedChars(src) == toSimplifiedChars(right)) {
                    explicitVariants.add(right)
                }
            }
            val out = StringBuilder(cur.length)
            var last = 0
            for (sp in spans.sorted()) {
                if (sp.start < last) continue
                out.append(convertChineseScript(cur.substring(last, sp.start), chineseScript))
                val seg = cur.substring(sp.start, sp.end)
                val segCps = Py.codePoints(seg)
                val keepTrad = chineseScript == "traditional" && (
                    seg in explicitVariants ||
                        seg in TW_TAI_TERMS ||
                        (segCps.any { it in tb.t2sC } &&
                            segCps.none { it in tb.s2tC && it !in tb.t2sC && it !in TRAD_SHARED_CHARS })
                    )
                if (keepTrad) {
                    out.append(seg)
                } else {
                    out.append(convertChineseScript(seg, chineseScript))
                }
                last = sp.end
            }
            out.append(convertChineseScript(cur.substring(last), chineseScript))
            return out.toString()
        }
        return cur
    }
}
