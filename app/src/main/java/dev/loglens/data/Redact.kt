package dev.loglens.data

import java.security.MessageDigest

/**
 * 发送前的脱敏。
 *
 * 老版本只有五条正则，其中「长串」（16 位以上十六进制）没有任何上下文判断，
 * 于是正经 hex 数据、指针、堆栈帧地址全被换成 `<长串>`——这就是「误伤」的来源。
 * 另一边 UUID 因为被 `-` 切开、每段最长 12 位，反而一条都不中，最典型的设备/会话标识被放了出去。
 *
 * 现在按业界那套组合拳来：
 *  1. 上下文词 + ±40 字符窗口：附近没有 id/token/session 这类词的长串，一律放过；
 *  2. 形态白名单：`0x` 指针、堆栈帧地址、一行的 hex 候选超过 3 个（二进制 dump）都不动；
 *  3. 熵门槛：全是同一个字符的填充串（熵为 0）不脱；
 *  4. 替换成「类型 + 短指纹」：`<hex:9f8a>`、`<uuid:550e>`、`<md5:3f1c>`。
 *     同一原值必然得到同一个码，所以 AI 仍然能判断「这两处是同一个 ID」——
 *     这是单纯换成 `<长串>` 丢掉的信息。
 */
object Redact {

    // 保守脱敏：只替换一眼能确认是敏感值的形态，不擅自改写日志语义
    private val KV = Regex(
        """(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|passwd|pwd|authorization)\s*[:=]\s*)["']?[A-Za-z0-9\-._~+/]{8,}["']?"""
    )
    private val BEARER = Regex("""(?i)(bearer\s+)[A-Za-z0-9\-._~+/]{8,}""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val PHONE = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")

    /** 8-4-4-4-12，整体认出来，别让 `-` 把它切碎 */
    private val UUID = Regex(
        """(?<![0-9a-fA-F])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![0-9a-fA-F])"""
    )
    private val HEX = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{16,}(?![0-9a-fA-F])""")

    /** 堆栈帧：这类行里的地址是内存位置，没有隐私含义，脱掉只会让解析变难 */
    private val FRAME = Regex("""^\s*at\s+[\w$.<>]+\(|\.java:\d+|\.kt:\d+|\.so\+0x""")

    /**
     * 上下文词。前后必须是「非字母数字」，`android_id=` 里的 `id` 能命中，
     * 而 `android`、`provider` 里顺带的 id 不会。
     */
    private val CONTEXT = Regex(
        """(?i)(?:^|[^a-z0-9])(id|uid|guid|uuid|token|key|secret|session|sid|trace|span|device|serial|imei|oaid|hash|sign|sig|nonce|fingerprint)(?:$|[^a-z0-9])"""
    )

    private const val WINDOW = 40
    private const val MIN_ENTROPY = 3.0
    private const val DUMP_THRESHOLD = 3

    fun redact(line: String): String {
        var s = line
        s = KV.replace(s) { it.groupValues[1] + "<已脱敏>" }
        s = BEARER.replace(s) { it.groupValues[1] + "<已脱敏>" }
        s = EMAIL.replace(s, "<邮箱>")
        s = PHONE.replace(s, "<手机号>")
        s = UUID.replace(s) { m -> "<uuid:" + fingerprint(m.value) + ">" }
        s = redactHex(s)
        return s
    }

    private fun redactHex(line: String): String {
        val hits = HEX.findAll(line).toList()
        if (hits.isEmpty()) return line
        // 一行里挤着三个以上长 hex，多半是 dump / 哈希表输出，不是标识符
        val dump = hits.size > DUMP_THRESHOLD
        val frame = FRAME.containsMatchIn(line)

        val sb = StringBuilder(line.length)
        var cursor = 0
        for (m in hits) {
            val s = m.value
            sb.append(line, cursor, m.range.first)
            cursor = m.range.last + 1

            val kind = kindOf(s)                       // md5 / sha1 / sha256 / hex
            val hasContext = CONTEXT.containsMatchIn(window(line, m.range))
            val pointer = isPointer(line, m.range.first)
            val tooFlat = entropy(s) < MIN_ENTROPY

            // 关键：长度对上哈希也只算「更像」，真正要不要动还是看上下文。
            // 无上下文的 32/64 位 hex 多半是文件校验和、表项、dump，脱掉只会让排查更难。
            val replace = !frame && !pointer && !tooFlat && hasContext && !(dump && !hasContext)
            if (replace) sb.append('<').append(kind).append(':').append(fingerprint(s)).append('>')
            else sb.append(s)
        }
        sb.append(line, cursor, line.length)
        return sb.toString()
    }

    private fun kindOf(s: String): String = when (s.length) {
        32 -> "md5"
        40 -> "sha1"
        64 -> "sha256"
        else -> "hex"
    }

    private fun isPointer(line: String, start: Int): Boolean {
        if (start < 2) return false
        val x = line[start - 1]
        return (x == 'x' || x == 'X') && line[start - 2] == '0'
    }

    private fun window(line: String, r: IntRange): String {
        val from = (r.first - WINDOW).coerceAtLeast(0)
        val to = (r.last + WINDOW).coerceAtMost(line.length - 1)
        return line.substring(from, to + 1)
    }

    /** Shannon 熵（bits/char）：hex 的理论上限是 4，全是同一个字符时为 0 */
    private fun entropy(s: String): Double {
        if (s.isEmpty()) return 0.0
        val counts = HashMap<Char, Int>()
        for (c in s) counts[c] = (counts[c] ?: 0) + 1
        var h = 0.0
        for (v in counts.values) {
            val p = v.toDouble() / s.length
            h -= p * (Math.log(p) / LN2)
        }
        return h
    }

    /**
     * 短指纹：同一原值永远同一个码，不同原值基本不同码。
     * 用 SHA-256 前两字节即可——这段只在发送前对几十行跑，一次几十微秒。
     */
    private fun fingerprint(s: String): String {
        val d = runCatching {
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return "????"
        return "%02x%02x".format(d[0], d[1])
    }

    private const val LN2 = 0.6931471805599453
}
