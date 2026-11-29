// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal data class EqPoint(val hz: Double, val db: Double)
internal data class JamesProfile(
    val enabled: Boolean, val tone: List<EqPoint>, val graphic: List<EqPoint>,
    val gainDb: Double, val ceilingDb: Double, val releaseMs: Double, val omitted: List<String>
) {
    companion object {
        fun parse(xml: String): JamesProfile {
            require(xml.length <= 524288 && !xml.contains("<!DOCTYPE", ignoreCase = true)) { "Unsupported preset XML" }
            val fields = mutableMapOf<String, String>()
            val handler = object : DefaultHandler() {
                var depth = 0
                var key = ""
                val text = StringBuilder()
                override fun startElement(uri: String?, local: String?, tag: String, attrs: Attributes) {
                    depth++
                    when (depth) {
                        1 -> require(tag == "map") { "Expected a JamesDSP preferences map" }
                        2 -> {
                            key = requireNotNull(attrs.getValue("name"))
                            require(key !in fields) { "Duplicate preset entry" }
                            text.setLength(0)
                            attrs.getValue("value")?.let { text.append(it) }
                        }
                        else -> error("Unexpected nested preset value")
                    }
                }
                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (depth == 2) text.append(ch, start, length)
                }
                override fun endElement(uri: String?, local: String?, tag: String?) {
                    if (depth-- == 2) fields[key] = text.toString()
                }
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = error("External entity")
            }
            SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
            fun enabled(key: String) = fields["dsp.$key.enable"]?.toBooleanStrict() ?: false
            fun number(key: String) = fields["dsp.masterswitch.$key"]?.toDoubleOrNull()?.takeIf { it.isFinite() }
                ?: error("Missing or invalid $key")
            fun curve(points: List<EqPoint>): List<EqPoint> {
                require(points.isNotEmpty() && points.size <= 256 && points.all { it.hz.isFinite() && it.hz >= 0 && it.db.isFinite() } &&
                    points.zipWithNext().all { (a,b) -> a.hz < b.hz }) { "Invalid or unsupported EQ curve" }
                return points
            }
            require("dsp.masterswitch.enable" in fields) { "Choose a JamesDSP output preset XML" }
            val tone = if (enabled("tone")) {
                val v = fields.getValue("dsp.tone.eq.custom").trim().trimEnd(';').split(';').map { it.trim().toDouble() }
                require(v.size >= 2 && v.size % 2 == 0) { "Incomplete tone EQ curve" }
                curve((0 until v.size/2).map { EqPoint(v[it], v[it + v.size/2]) })
            } else emptyList()
            val graphic = if (enabled("streq")) {
                val value = fields.getValue("dsp.streq.stringp").trim()
                require(value.startsWith("GraphicEQ:", true)) { "Unknown graphic EQ format" }
                curve(value.substringAfter(':').split(';').filter { it.isNotBlank() }.map {
                    val pair = it.trim().split(Regex("\\s+"))
                    require(pair.size == 2) { "Invalid graphic EQ point" }
                    EqPoint(pair[0].toDouble(), pair[1].toDouble())
                })
            } else emptyList()
            val omitted = fields.filter { (key,value) -> key.startsWith("dsp.") && key.endsWith(".enable") && value == "true" }
                .keys.map { it.removePrefix("dsp.").removeSuffix(".enable") }
                .filterNot { it in setOf("masterswitch", "tone", "streq") }.sorted()
            val gain = number("postgain")
            val ceiling = number("limthreshold")
            val release = number("limrelease")
            require(ceiling <= 0 && release > 0) { "Unsupported limiter threshold or release" }
            // A corrupt XML must never feed infinities into a live filter or the output limiter.
            val levels = (tone + graphic).map { it.db } + listOf(gain, ceiling)
            require(levels.all { kotlin.math.abs(it) <= 150 }) { "Preset exceeds the renderer's numeric range" }
            return JamesProfile(enabled("masterswitch"), tone, graphic, gain, ceiling, release, omitted)
        }
    }
}
