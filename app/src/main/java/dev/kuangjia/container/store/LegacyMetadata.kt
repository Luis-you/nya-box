package dev.kuangjia.container.store

import android.content.res.Resources
import org.xmlpull.v1.XmlPullParser

/** Read the typed manifest attribute, not Bundle's ambiguous integer/resource representation. */
object LegacyMetadata {
    const val LEVEL = 93
    fun minimum(packageName: String, resources: Resources): Int =
        resources.assets.openXmlResourceParser("AndroidManifest.xml").use { read(packageName,resources,it) }
    fun read(packageName: String, resources: Resources, xml: android.content.res.XmlResourceParser): Int {
        var declaration = "missing (default 1)"
        try {
            var inApplication = false
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.START_TAG && xml.name == "application") inApplication = true
                if (xml.eventType == XmlPullParser.END_TAG && xml.name == "application") inApplication = false
                if (inApplication && xml.depth == 3 && xml.eventType == XmlPullParser.START_TAG && xml.name == "meta-data" &&
                    xml.getAttributeValue(ANDROID, "name") == "xposedminversion") {
                    val attribute = if (xml.getAttributeValue(ANDROID, "resource") != null) "resource" else "value"
                    declaration = xml.getAttributeValue(ANDROID, attribute) ?: "null"
                    val ref = xml.getAttributeResourceValue(ANDROID, attribute, 0)
                    val value = if (ref != 0) {
                        val typed = android.util.TypedValue()
                        resources.getValue(ref, typed, true)
                        when (typed.type) {
                            android.util.TypedValue.TYPE_STRING -> typed.string.toString()
                            android.util.TypedValue.TYPE_INT_DEC, android.util.TypedValue.TYPE_INT_HEX -> typed.data.toString()
                            else -> error("资源不是整数或数字字符串")
                        }
                    } else {
                        val integer = xml.getAttributeIntValue(ANDROID, attribute, -1)
                        if (integer >= 0) integer.toString() else declaration
                    }
                    return validate(packageName, declaration, value)
                }
            }
            return 1
        } catch (e: Exception) {
            throw IllegalArgumentException("Legacy 模块 $packageName xposedminversion=$declaration：${e.message}", e)
        }
    }
    fun validate(packageName: String, declaration: String, value: String): Int {
        val minimum = value.trim().takeIf { it.matches(Regex("[0-9]+")) }?.toIntOrNull()
            ?: throw IllegalArgumentException("$packageName 声明 $declaration 不是有效版本")
        require(minimum in 1..LEVEL) { "$packageName 声明 $declaration；缺少 Legacy $minimum 接口等级支持，当前基础等级 $LEVEL（非完整系统框架）" }
        return minimum
    }
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
}
