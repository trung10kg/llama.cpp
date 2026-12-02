package com.example.llama

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * Minimal markdown renderer for streamed model output.
 * Supports code fences, headings, bullet lists, **bold**, *italic* and `inline code`.
 * Unclosed fences (still streaming) render the rest as code.
 */
object Markdown {
    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
    private val BULLET = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val INLINE = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`|(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])")

    fun render(md: String, codeBg: Int): CharSequence {
        val out = SpannableStringBuilder()
        var inCode = false
        var codeStart = 0
        val lines = md.split('\n')
        for ((i, line) in lines.withIndex()) {
            val last = i == lines.lastIndex
            if (line.trimStart().startsWith("```")) {
                if (!inCode) {
                    inCode = true
                    codeStart = out.length
                } else {
                    inCode = false
                    styleCode(out, codeStart, out.length, codeBg)
                }
                continue
            }
            if (inCode) {
                out.append(line)
                if (!last) out.append('\n')
                continue
            }
            val heading = HEADING.find(line)
            val bullet = BULLET.find(line)
            when {
                heading != null -> {
                    val start = out.length
                    appendInline(out, heading.groupValues[2], codeBg)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.12f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                bullet != null -> {
                    out.append(bullet.groupValues[1]).append("•  ")
                    appendInline(out, bullet.groupValues[2], codeBg)
                }
                line.trim() == "---" -> out.append("────────")
                else -> appendInline(out, line, codeBg)
            }
            if (!last) out.append('\n')
        }
        if (inCode) styleCode(out, codeStart, out.length, codeBg)
        return out
    }

    private fun appendInline(out: SpannableStringBuilder, text: String, codeBg: Int) {
        var pos = 0
        for (m in INLINE.findAll(text)) {
            out.append(text, pos, m.range.first)
            val start = out.length
            when {
                m.groups[1] != null -> {
                    out.append(m.groupValues[1])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                m.groups[2] != null -> {
                    out.append(m.groupValues[2])
                    styleCode(out, start, out.length, codeBg)
                }
                else -> {
                    out.append(m.groupValues[3])
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            pos = m.range.last + 1
        }
        out.append(text, pos, text.length)
    }

    private fun styleCode(out: SpannableStringBuilder, start: Int, end: Int, codeBg: Int) {
        if (end <= start) return
        out.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(BackgroundColorSpan(codeBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
