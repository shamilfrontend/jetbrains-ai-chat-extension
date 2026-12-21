package ru.transitcard.aichat.ui

import com.intellij.ui.JBColor
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.UIUtil
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.Color

object ThemeColors {
    fun toJson(): JsonObject {
        val background = UIUtil.getPanelBackground()
        val foreground = UIUtil.getLabelForeground()
        val muted = runCatching { UIUtil.getContextHelpForeground() }.getOrDefault(Color.GRAY)
        val border = JBColor.border()
        val isBright = JBColor.isBright()
        val accent = if (isBright) Color(0x2563EB) else Color(0x60A5FA)
        val accentFg = if (isBright) Color.WHITE else Color(0x0B1220)
        val codeBg = if (isBright) ColorUtil.darker(background, 2) else ColorUtil.brighter(background, 2)
        val elevated = if (isBright) ColorUtil.darker(background, 1) else ColorUtil.brighter(background, 1)

        return buildJsonObject {
            put("bg", hex(background))
            put("elevated", hex(elevated))
            put("fg", hex(foreground))
            put("muted", hex(muted))
            put("border", hex(border))
            put("accent", hex(accent))
            put("accentFg", hex(accentFg))
            put("codeBg", hex(codeBg))
            put("isDark", !isBright)
        }
    }

    private fun hex(color: Color): String =
        "#%02x%02x%02x".format(color.red, color.green, color.blue)
}
