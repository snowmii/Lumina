/** human blessed **/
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
        label: Component, hint: Component?,
        val position: () -> Double, val setPosition: (Double) -> Unit, val value: () -> String,
    ) : PanelRow(label, hint)
}

internal fun sectionRow(key: String) = PanelRow.Section(Component.translatable(key))

internal fun toggleRow(key: String, get: () -> Boolean, set: (Boolean) -> Unit) =
    PanelRow.Toggle(Component.translatable(key), hintOf(key), get, set)

internal fun cycleRow(key: String, value: () -> String, step: (Int) -> Unit) =
    PanelRow.Cycle(Component.translatable(key), hintOf(key), value, step)

private fun sliderRow(key: String, position: () -> Double, setPosition: (Double) -> Unit, value: () -> String) =
    PanelRow.Slider(Component.translatable(key), hintOf(key), position, setPosition, value)

private fun hintOf(key: String): Component? =
    "$key.tooltip".takeIf(Language.getInstance()::has)?.let(Component::translatable)

/**
 * Each declared property is stored in JSON under its own name and shown in the panel under
 * `options.lumina.<name>` in declaration order. Change actions run on assignment, not on load.
 */
abstract class Settings {
    private val declared = LinkedHashMap<String, Setting<*>>()
    private val layout = mutableListOf<() -> PanelRow>()

    fun rows(): List<PanelRow> = layout.map { it() }

    fun intRange(property: KProperty<Int>) = declared.getValue(property.name).range as IntRange

    @Suppress("UNCHECKED_CAST")
    fun doubleRange(property: KProperty<Double>) = declared.getValue(property.name).range as ClosedFloatingPointRange<Double>

    protected fun section(name: String) {
        layout += { sectionRow("options.lumina.section.$name") }
    }

    protected fun setting(default: Boolean, visible: () -> Boolean = { true }, onChange: () -> Unit = {}) = declare(
        Setting(default, { it }, { if (it.isBoolean) it.asBoolean else null }, ::JsonPrimitive, onChange),
        visible,
    ) { key, setting -> toggleRow(key, { setting.value }, { setting.value = it }) }

    protected fun setting(
        default: Int,
        range: IntRange,
        unit: String = "",
        powersOfTwo: Boolean = false,
        visible: () -> Boolean = { true },
        onChange: () -> Unit = {},
    ) = declare(
        Setting(
            default,
            { it.coerceIn(range) },
            { if (it.isNumber) it.asInt else null },
            { JsonPrimitive(it) },
            onChange,
            range,
        ),
        visible,
    ) { key, setting ->
        val toTrack: (Int) -> Double = if (powersOfTwo) { value -> log2(value.toDouble()) } else Int::toDouble
        val start = toTrack(range.first)
        val span = toTrack(range.last) - start
        sliderRow(
            key,
            { (toTrack(setting.value) - start) / span },
            {
                val track = start + it * span
                setting.value = if (powersOfTwo) 1 shl track.roundToInt() else track.roundToInt()
            },
            { "${setting.value}$unit" },
        )
    }

    protected fun setting(
        default: Double,
        range: ClosedFloatingPointRange<Double>,
        unit: String = "",
        visible: () -> Boolean = { true },
        onChange: () -> Unit = {},
    ): PropertyDelegateProvider<Settings, Setting<Double>> {
        val span = range.endInclusive - range.start
        val decimals = ceil(2 - log10(span)).toInt().coerceAtLeast(0)
        val format = "%${if (range.start < 0) "+" else ""}.${decimals}f"
        val setting = Setting(
            default,
            { if (it.isFinite()) it.coerceIn(range) else default },
            { if (it.isNumber) it.asDouble else null },
            { JsonPrimitive(it) },
            onChange,
            range,
        )
        return declare(setting, visible) { key, _ ->
            sliderRow(
                key,
                { (setting.value - range.start) / span },
                { setting.value = range.start + it * span },
                { String.format(Locale.ROOT, format, setting.value) + unit },
            )
        }
    }

    protected fun <E : Enum<E>> setting(
        default: E,
        visible: () -> Boolean = { true },
        onChange: () -> Unit = {},
    ): PropertyDelegateProvider<Settings, Setting<E>> {
        val values = default.declaringJavaClass.enumConstants
        val setting = Setting(
            default,
            { it },
            { stored -> values.firstOrNull { it.id.equals(stored.asString, ignoreCase = true) } },
            { JsonPrimitive(it.id) },
            onChange,
        )
        return declare(setting, visible) { key, _ ->
            cycleRow(key, { Component.translatable("$key.${setting.value.id}").string }) { direction ->
                setting.value = values[Math.floorMod(setting.value.ordinal + direction, values.size)]
            }
        }
    }

    fun read(json: JsonObject) {
        for ((name, setting) in declared) {
            val stored = json.get(name) ?: continue
            if (!setting.load(stored as? JsonPrimitive)) {
                LoggerFactory.getLogger("lumina-config").warn("Invalid value {} for {}, using {}", stored, name, setting.store())
            }
        }
    }

    fun write(): JsonObject = JsonObject().also { json ->
        declared.forEach { (name, setting) -> json.add(name, setting.store()) }
    }

    private fun <T : Any> declare(setting: Setting<T>, visible: () -> Boolean, row: (String, Setting<T>) -> PanelRow) =
        PropertyDelegateProvider<Settings, Setting<T>> { _, property ->
            declared[property.name] = setting
            layout += { row("options.lumina.${property.name}", setting).also { it.visible = visible } }
            setting
        }

    protected class Setting<T : Any>(
        private val default: T,
        private val clean: (T) -> T,
        private val decode: (JsonPrimitive) -> T?,
        private val encode: (T) -> JsonPrimitive,
        private val onChange: () -> Unit,
        val range: ClosedRange<*>? = null,
    ) : ReadWriteProperty<Settings, T> {
        private var current = default
        var value: T
            get() = current
            set(next) {
                current = clean(next)
                onChange()
            }

        override fun getValue(thisRef: Settings, property: KProperty<*>): T = value

        override fun setValue(thisRef: Settings, property: KProperty<*>, value: T) {
            this.value = value
        }

        fun load(stored: JsonPrimitive?): Boolean {
            val decoded = stored?.let(decode)
            current = clean(decoded ?: default)
            return current == decoded
        }

        fun store(): JsonPrimitive = encode(value)
    }
}
