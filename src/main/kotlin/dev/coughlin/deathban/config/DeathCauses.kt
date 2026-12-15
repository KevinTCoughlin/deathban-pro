package dev.coughlin.deathban.config

import dev.coughlin.deathban.util.TimeUtil
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.damage.DamageType
import java.lang.reflect.Modifier
import java.time.Duration
import kotlin.math.roundToLong

/** What a death of one cause does. A cause without a rule counts as it always has. */
sealed interface CauseRule {
    /** The death is not recorded, costs no shared life, bans no one and is no offense. */
    data object Ignore : CauseRule

    /** The death counts as usual. Overrides a killed-by-player or environment rule. */
    data object Count : CauseRule

    /** The death counts; a ban it triggers is [factor] times as long. */
    data class Multiply(
        val factor: Double,
    ) : CauseRule

    /** The death counts; a ban it triggers lasts [duration] instead. */
    data class Fixed(
        val duration: Duration,
    ) : CauseRule

    companion object {
        /** The length of a ban triggered by a death under [rule], from the usual [base] length. */
        fun banDuration(
            rule: CauseRule?,
            base: Duration,
        ): Duration =
            when (rule) {
                is Multiply -> Duration.ofMillis((base.toMillis() * rule.factor).roundToLong().coerceAtLeast(MIN_BAN_MILLIS))
                is Fixed -> rule.duration
                Ignore, Count, null -> base
            }

        private const val MIN_BAN_MILLIS = 1_000L
    }
}

/**
 * One death as the rules see it. [legacyCause] is what the plugin has always recorded
 * (the DamageCause name, such as FALL); [damageType] is the damage type key, such as
 * `minecraft:out_of_world`, from Paper's DamageSource.
 */
data class DeathCause(
    val legacyCause: String,
    val damageType: String?,
    val killedByPlayer: Boolean,
)

/**
 * The `death-causes` section of config.yml. A rule for the death's damage type wins;
 * without one, the killed-by-player or environment rule applies; without that, the death
 * counts as usual. [NONE], the default, changes nothing.
 */
class DeathCauseRules(
    val byType: Map<String, CauseRule> = emptyMap(),
    val killedByPlayer: CauseRule? = null,
    val environment: CauseRule? = null,
) {
    val isEmpty: Boolean get() = byType.isEmpty() && killedByPlayer == null && environment == null

    fun ruleFor(cause: DeathCause): CauseRule? =
        cause.damageType?.let { byType[it] }
            ?: if (cause.killedByPlayer) killedByPlayer else environment

    fun isIgnored(cause: DeathCause): Boolean = ruleFor(cause) == CauseRule.Ignore

    companion object {
        val NONE = DeathCauseRules()

        private const val MAX_MULTIPLIER = 100.0
        private val SECTION_KEYS = setOf("types", "killed-by-player", "environment")

        /**
         * Parses [section] (`death-causes`), sending each problem to [reject]. [damageTypes]
         * are the known damage type keys, such as `minecraft:fall`.
         */
        fun parse(
            section: ConfigurationSection?,
            damageTypes: Set<String>,
            reject: (String) -> Unit,
        ): DeathCauseRules {
            if (section == null) return NONE
            for (key in section.getKeys(false) - SECTION_KEYS) {
                val hint =
                    if (DamageTypes.normalize(key) in damageTypes || DamageTypes.legacyHint(key) != null) {
                        "; damage types go under death-causes.types"
                    } else {
                        ""
                    }
                reject("death-causes.$key is not a setting: use types, killed-by-player or environment$hint")
            }
            val byType = linkedMapOf<String, CauseRule>()
            if (section.contains("types") && !section.isConfigurationSection("types")) {
                reject("death-causes.types must be a list of damage type: rule")
            }
            section.getConfigurationSection("types")?.let { types ->
                for (key in types.getKeys(false)) {
                    val path = "death-causes.types.$key"
                    val type = DamageTypes.normalize(key)
                    val rule = parseRule(path, types.get(key), reject)
                    if (type !in damageTypes) {
                        reject(unknownType(path, key))
                        continue
                    }
                    if (rule != null && byType.put(type, rule) != null) reject("$path: $type has more than one rule")
                }
            }
            return DeathCauseRules(
                byType,
                section.get("killed-by-player")?.let { parseRule("death-causes.killed-by-player", it, reject) },
                section.get("environment")?.let { parseRule("death-causes.environment", it, reject) },
            )
        }

        private fun unknownType(
            path: String,
            key: String,
        ): String {
            val legacy = DamageTypes.legacyHint(key)?.let { " ('$key' is a DamageCause name; use $it)" }.orEmpty()
            return "$path: unknown damage type '$key'$legacy. Use Minecraft's damage types, such as " +
                "out_of_world, player_attack, fall or generic_kill"
        }

        private fun parseRule(
            path: String,
            value: Any?,
            reject: (String) -> Unit,
        ): CauseRule? {
            val expected = "$path must be ignore, count, or a section with multiplier or ban-duration"
            return when (value) {
                is String ->
                    when (value.trim().lowercase()) {
                        "ignore" -> CauseRule.Ignore
                        "count" -> CauseRule.Count
                        else -> null.also { reject("$expected, not '$value'") }
                    }
                is ConfigurationSection -> parseSection(path, value, reject)
                else -> null.also { reject(expected) }
            }
        }

        private fun parseSection(
            path: String,
            section: ConfigurationSection,
            reject: (String) -> Unit,
        ): CauseRule? {
            val keys = section.getKeys(false)
            val unknown = keys - setOf("multiplier", "ban-duration")
            if (unknown.isNotEmpty()) {
                reject("$path: unknown setting ${unknown.joinToString()}; use multiplier or ban-duration")
                return null
            }
            if (keys.size != 1) {
                reject("$path must have exactly one of multiplier or ban-duration")
                return null
            }
            if ("multiplier" in keys) {
                val raw = section.get("multiplier")
                val factor = (raw as? Number)?.toDouble() ?: raw?.toString()?.trim()?.toDoubleOrNull()
                if (factor == null || !factor.isFinite() || factor <= 0.0 || factor > MAX_MULTIPLIER) {
                    reject("$path.multiplier must be a number above 0 and at most ${MAX_MULTIPLIER.toInt()}, not '$raw'")
                    return null
                }
                return CauseRule.Multiply(factor)
            }
            val raw = section.get("ban-duration")?.toString().orEmpty()
            return try {
                CauseRule.Fixed(TimeUtil.parseDuration(raw))
            } catch (e: IllegalArgumentException) {
                reject("$path.ban-duration: ${e.message}")
                null
            }
        }
    }
}

/** Damage type keys, for validating `death-causes` and the cause names in messages.yml. */
object DamageTypes {
    /**
     * The vanilla damage types the Paper API names, as `minecraft:<name>`. Read from the
     * constants' names without touching them, so no server registry is needed.
     */
    val API: Set<String> by lazy {
        DamageType::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == DamageType::class.java }
            .map { "minecraft:${it.name.lowercase()}" }
            .toSortedSet()
    }

    /** Every damage type the running server knows, datapack types included. Needs the server. */
    fun fromRegistry(): Set<String> =
        RegistryAccess
            .registryAccess()
            .getRegistry(RegistryKey.DAMAGE_TYPE)
            .keyStream()
            .map { it.asString() }
            .toList()
            .toSortedSet()

    /** `out_of_world` and `Minecraft:OUT_OF_WORLD` both become `minecraft:out_of_world`. */
    fun normalize(raw: String): String {
        val key = raw.trim().lowercase()
        return if (':' in key) key else "minecraft:$key"
    }

    /** The damage type to use for an old DamageCause name that is not one itself. */
    fun legacyHint(raw: String): String? = LEGACY[raw.trim().uppercase()]

    private val LEGACY =
        mapOf(
            "VOID" to "out_of_world",
            "KILL" to "generic_kill",
            "SUICIDE" to "generic_kill",
            "ENTITY_ATTACK" to "player_attack or mob_attack",
            "ENTITY_SWEEP_ATTACK" to "player_attack",
            "PROJECTILE" to "arrow, trident or mob_projectile",
            "DROWNING" to "drown",
            "SUFFOCATION" to "in_wall",
            "FIRE" to "in_fire",
            "FIRE_TICK" to "on_fire",
            "BLOCK_EXPLOSION" to "explosion",
            "ENTITY_EXPLOSION" to "explosion or player_explosion",
            "STARVATION" to "starve",
            "POISON" to "magic",
            "LIGHTNING" to "lightning_bolt",
            "CONTACT" to "cactus or sweet_berry_bush",
            "WORLD_BORDER" to "outside_border",
            "MELTING" to "freeze",
        )
}
