package me.snowmii.lumina.setting

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import net.minecraft.locale.Language
import net.minecraft.network.chat.Component
import org.slf4j.LoggerFactory
import java.util.*
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

sealed class PanelRow(val label: Component, val hint: Component?) {
    var visible: () -> Boolean = { true }

    class Section(label: Component) : PanelRow(label, null)
    class Toggle(label: Component, hint: Component?, val get: () -> Boolean, val set: (Boolean) -> Unit) : PanelRow(label, hint)
    class Cycle(label: Component, hint: Component?, val value: () -> String, val step: (Int) -> Unit) : PanelRow(label, hint)
    class Slider(
        label: Component,
        hint: Component?,
        val position: () -> Double,
        val setPosition: (Double) -> Unit,
        val value: () -> String,
    ) : PanelRow(label, hint)
}

private fun hintOf(key: String) = "$key.tooltip".takeIf(Language.getInstance()::has)?.let(Component::translatable)

abstract class Settings {
    private val declared = LinkedHashMap<String, Setting<*>>()
    private val layout = mutableListOf<() -> PanelRow>()

    fun rows(): List<PanelRow> = layout.map { it() }

    @Suppress("UNCHECKED_CAST")
    fun doubleRange(property: KProperty<Double>) = declared.getValue(property.name).range as ClosedFloatingPointRange<Double>

    protected fun section(name: String) {
        layout += { PanelRow.Section(Component.translatable("options.lumina.section.$name")) }
    }

    protected fun setting(default: Boolean, visible: () -> Boolean = { true }, onChange: () -> Unit = {}) =
        declare(
            Setting(default, { it }, { if (it.isBoolean) it.asBoolean else null }, ::JsonPrimitive, onChange),
            visible,
        ) { key, s ->
            PanelRow.Toggle(Component.translatable(key), hintOf(key), { s.value }, { s.value = it })
        }

    protected fun setting(
        default: Int, range: IntRange, unit: String = "", powersOfTwo: Boolean = false,
        visible: () -> Boolean = { true }, onChange: () -> Unit = {},
    ) = declare(
        Setting(
            default,
            { it.coerceIn(range) },
            { if (it.isNumber) it.asInt else null },
            ::JsonPrimitive,
            onChange,
            range,
        ),
        visible,
    ) { key, s ->
        val toTrack: (Int) -> Double = if (powersOfTwo) { v -> log2(v.toDouble()) } else Int::toDouble
        val start = toTrack(range.first)
        val span = toTrack(range.last) - start
        PanelRow.Slider(
            Component.translatable(key),
            hintOf(key),
            { (toTrack(s.value) - start) / span },
            { t -> (start + t * span).let { s.value = if (powersOfTwo) 1 shl it.roundToInt() else it.roundToInt() } },
            { "${s.value}$unit" },
        )
    }

    protected fun setting(
        default: Double, range: ClosedFloatingPointRange<Double>, unit: String = "",
        visible: () -> Boolean = { true }, onChange: () -> Unit = {},
    ): PropertyDelegateProvider<Settings, Setting<Double>> {
        val span = range.endInclusive - range.start
        val fmt = "%${if (range.start < 0) "+" else ""}.${ceil(2 - log10(span)).toInt().coerceAtLeast(0)}f"
        val s = Setting(
            default,
            { if (it.isFinite()) it.coerceIn(range) else default },
            { if (it.isNumber) it.asDouble else null },
            ::JsonPrimitive,
            onChange,
            range,
        )
        return declare(s, visible) { key, _ ->
            PanelRow.Slider(
                Component.translatable(key), hintOf(key), { (s.value - range.start) / span },
                { s.value = range.start + it * span }, { String.format(Locale.ROOT, fmt, s.value) + unit },
            )
        }
    }

    protected fun <E : Enum<E>> setting(
        default: E, visible: () -> Boolean = { true }, onChange: () -> Unit = {},
    ): PropertyDelegateProvider<Settings, Setting<E>> {
        val values = default.declaringJavaClass.enumConstants
        val s = Setting(
            default,
            { it },
            { p -> values.firstOrNull { it.id.equals(p.asString, ignoreCase = true) } },
            { JsonPrimitive(it.id) },
            onChange,
        )
        return declare(s, visible) { key, _ ->
            PanelRow.Cycle(
                Component.translatable(key),
                hintOf(key),
                { Component.translatable("$key.${s.value.id}").string },
            ) { dir ->
                s.value = values[Math.floorMod(s.value.ordinal + dir, values.size)]
            }
        }
    }

    fun read(json: JsonObject) {
        for ((name, s) in declared) {
            val stored = json.get(name) ?: continue
            if (!s.load(stored as? JsonPrimitive)) LoggerFactory.getLogger("lumina-config")
                .warn("Invalid value {} for {}, using {}", stored, name, s.store())
        }
    }

    fun write(): JsonObject = JsonObject().also { json -> declared.forEach { (name, s) -> json.add(name, s.store()) } }

    private fun <T : Any> declare(s: Setting<T>, visible: () -> Boolean, row: (String, Setting<T>) -> PanelRow) =
        PropertyDelegateProvider<Settings, Setting<T>> { _, property ->
            declared[property.name] = s
            layout += { row("options.lumina.${property.name}", s).also { it.visible = visible } }
            s
        }

    protected class Setting<T : Any>(
        private val default: T, private val clean: (T) -> T, private val decode: (JsonPrimitive) -> T?,
        private val encode: (T) -> JsonPrimitive, private val onChange: () -> Unit, val range: ClosedRange<*>? = null,
    ) : ReadWriteProperty<Settings, T> {
        var value: T = default
            set(next) {
                field = clean(next); onChange()
            }

        override fun getValue(thisRef: Settings, property: KProperty<*>): T = value
        override fun setValue(thisRef: Settings, property: KProperty<*>, value: T) {
            this.value = value
        }

        fun load(stored: JsonPrimitive?) =
            stored?.let(decode).let { decoded -> (decoded ?: default).also { value = it } == decoded }

        fun store(): JsonPrimitive = encode(value)
    }
}
