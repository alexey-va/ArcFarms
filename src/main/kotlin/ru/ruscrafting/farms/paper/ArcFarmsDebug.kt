package ru.ruscrafting.farms.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.farm.FarmComponentGraph
import ru.ruscrafting.farms.persistence.ArcFarmsPersistenceHealth

internal data class ArcFarmsAdminStatus(
    val ready: Boolean,
    val farms: Int,
    val mines: Int,
    val storage: ArcFarmsPersistenceHealth,
) {
    fun storageDiagnostics(suspended: Boolean): String {
        val measured = storage.completedRequests > 0 || storage.failedRequests > 0
        return "storage_pending=${storage.pendingRequests} storage_failures=${storage.failedRequests} " +
            "storage_completed=${storage.completedRequests} storage_suspended=$suspended " +
            "storage_last_ms=${if (measured) storage.lastDurationMillis else "unavailable"} " +
            "storage_max_ms=${if (measured) storage.maxDurationMillis else "unavailable"}"
    }
}

class ArcFarmsDebug(
    private val enabled: () -> Boolean,
    private val sink: (String) -> Unit,
) {
    private val plain = PlainTextComponentSerializer.plainText()

    fun event(name: String, vararg fields: Pair<String, Any?>) {
        if (!enabled()) return
        val suffix = fields.joinToString(" ") { (key, value) -> "${token(key)}=${encoded(value)}" }
        sink("ARCFARMS_DEBUG event=${token(name)}${if (suffix.isEmpty()) "" else " $suffix"}")
    }

    fun message(
        surface: String,
        scope: String,
        key: String,
        player: Player,
        component: Component,
    ) = event(
        "message",
        "surface" to surface,
        "scope" to scope,
        "key" to key,
        "player" to player.name,
        "text" to plain.serialize(component),
    )

    private fun encoded(value: Any?): String {
        val raw = value?.toString().orEmpty()
            .replace('\n', ' ')
            .replace('\r', ' ')
            .take(MAX_VALUE_CHARS)
        if (raw.matches(SAFE_VALUE)) return raw.ifEmpty { "-" }
        return "\"${raw.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    }

    private fun token(value: String): String = value.lowercase().replace(TOKEN_INVALID, "_").take(MAX_TOKEN_CHARS)

    companion object {
        private val SAFE_VALUE = Regex("[A-Za-z0-9_.:/@+-]{1,240}")
        private val TOKEN_INVALID = Regex("[^a-z0-9_.-]")
        private const val MAX_VALUE_CHARS = 240
        private const val MAX_TOKEN_CHARS = 64
    }
}

internal fun FarmComponentGraph.debugZones(zone: String?): List<String> = buildList {
    val zones = runtimes
    val selected = if (zone == null) zones.snapshot().take(3) else listOfNotNull(zones.byId(zone))
    if (zone != null && selected.isEmpty()) add("farm=unknown")
    if (zone == null && zones.size > selected.size) add("farms_omitted=${zones.size - selected.size}")
    for (runtime in selected) {
        val state = runtime.state
        val stage = state.seederStage()
        add("farm=${runtime.settings.id} world=${runtime.settings.reference.world} protect_world=${runtime.settings.protectWorld} " +
            "shift=${state.sequence} phase=${state.phase} incident=${state.incidentType ?: "none"} " +
            "stage=${stage ?: "none"} tilled=${state.preparationProgress}/${state.preparationRequired} " +
            "planted=${state.plantingProgress}/${state.preparationRequired}")
        if (stage != null) add(seederDiagnostics(runtime))
        if (runtime.settings.harvestWorkers) add("harvest_workers=" + workerDiagnostics(runtime))
        if (state.incidentType == FarmIncidentType.BOAR_BREAKOUT) add(boarDiagnostics(runtime))
    }
}
