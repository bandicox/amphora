package build.amphora.sdk.settings

import build.amphora.core.SettingsFileStore
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.AmphoraPaths
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The user's two layers on disk: `settings/global.json` and one file per game,
 * persisted atomically via `amphora-core::SettingsFileStore` with corrupt-file
 * quarantine (quarantining parse failures only, never transient read errors).
 */
internal class SettingsStore(
    private val paths: AmphoraPaths,
    private val io: CoroutineContext,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val coreStore = SettingsFileStore(paths.settings.path)
    private val mutex = Mutex()
    private val globalFlow = MutableStateFlow<Map<String, String>?>(null)
    private val gameFlows = ConcurrentHashMap<String, MutableStateFlow<Map<String, String>>>()

    fun global(): Flow<Map<String, String>> = flow { emitAll(globalState()) }

    fun game(gameId: String): Flow<Map<String, String>> = flow { emitAll(gameState(gameId)) }

    suspend fun globalNow(): Map<String, String> = globalState().value

    suspend fun gameNow(gameId: String): Map<String, String> = gameState(gameId).value

    suspend fun updateGlobal(transform: (Map<String, String>) -> Map<String, String>) {
        val state = globalState()
        mutex.withLock {
            val next = transform(state.value)
            if (next == state.value) return
            // M6: keep disk write and in-memory StateFlow atomic even if caller scope cancels.
            withContext(io + NonCancellable) {
                coreStore.writeGlobal(next)
                state.value = next
            }
        }
    }

    suspend fun updateGame(gameId: String, transform: (Map<String, String>) -> Map<String, String>) {
        val state = gameState(gameId)
        mutex.withLock {
            val next = transform(state.value)
            if (next == state.value) return
            withContext(io + NonCancellable) {
                coreStore.writeGame(gameId, next)
                state.value = next
            }
        }
    }

    suspend fun deleteGame(gameId: String) {
        mutex.withLock {
            withContext(io + NonCancellable) {
                coreStore.deleteGame(gameId)
                gameFlows[gameId]?.value = emptyMap()
            }
        }
    }

    private suspend fun globalState(): MutableStateFlow<Map<String, String>> {
        val existing = globalFlow.value
        if (existing != null) return globalFlowHolder
        // M5: propagate read errors instead of caching emptyMap() (which would let a later write overwrite intact files).
        val loaded = withContext(io) {
            val res = coreStore.readGlobal(nowMs())
            res.quarantinedPath?.let { AmphoraLog.w("quarantined corrupt global settings to $it") }
            res.values
        }
        mutex.withLock {
            if (globalFlow.value == null) {
                globalFlowHolder.value = loaded
                globalFlow.value = loaded
            }
        }
        return globalFlowHolder
    }

    private val globalFlowHolder = MutableStateFlow<Map<String, String>>(emptyMap())

    private suspend fun gameState(gameId: String): MutableStateFlow<Map<String, String>> {
        gameFlows[gameId]?.let { return it }
        val loaded = withContext(io) {
            val res = coreStore.readGame(gameId, nowMs())
            res.quarantinedPath?.let { AmphoraLog.w("quarantined corrupt game settings ($gameId) to $it") }
            res.values
        }
        return gameFlows.getOrPut(gameId) { MutableStateFlow(loaded) }
    }
}
