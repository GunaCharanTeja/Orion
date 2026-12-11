package com.orion.emu.library

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A game's files on their way between storage locations. */
data class GameMove(
    val name: String,
    val back: Boolean,
    val done: Long = 0,
    val total: Long = 0,
    /** Bytes a second; 0 while not known. */
    val speed: Long = 0,
    /** The copy is complete; the old one is being given up, which is not stopped half way. */
    val switching: Boolean = false,
    val targetLabel: String? = null,
)

/** Moves one game at a time, whatever screen is open. */
object GameMoves {
    private const val TAG = "GameMoves"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val current = MutableStateFlow<GameMove?>(null)
    val state: StateFlow<GameMove?> = current.asStateFlow()

    private val ends = MutableStateFlow(0)
    /** Rises when a move has ended, however it ended. */
    val ended: StateFlow<Int> = ends.asStateFlow()

    private val words = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 4)
    val said = words.asSharedFlow()

    @Synchronized
    fun start(context: Context, plan: MovePlan.Ready) {
        if (current.value != null) return
        val app = context.applicationContext
        current.value = GameMove(plan.name, plan.back, total = plan.bytes, targetLabel = plan.targetLabel)
        DriveMoveService.start(app)
        val moving = scope.launch {
            val running = this
            var told = System.nanoTime()
            var done = 0L
            var marked = 0L
            try {
                val left = DriveC(app).carryOut(
                    plan,
                    copied = { n ->
                        done += n
                        val now = System.nanoTime()
                        if (now - told >= 400_000_000L) {
                            val speed = ((done - marked) * 1_000_000_000.0 / (now - told)).toLong()
                            told = now
                            marked = done
                            current.update { it?.copy(done = done, speed = speed) }
                        }
                    },
                    check = { running.ensureActive() },
                    switching = { enterSwitch() },
                )
                words.tryEmit(
                    left ?: when {
                        plan.back -> "${plan.name} is back where it was"
                        plan.toDriveC -> "${plan.name} is on drive C now"
                        plan.targetLabel != null -> "${plan.name} moved to ${plan.targetLabel}"
                        else -> "${plan.name} was moved"
                    },
                )
            } catch (e: CancellationException) {
                words.tryEmit("The move was stopped. ${plan.name} is where it was.")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not move ${plan.name}", e)
                words.tryEmit("Could not move ${plan.name}: ${e.message ?: "that did not work"}")
            }
        }
        job = moving
        // also when it was stopped before it had begun
        moving.invokeOnCompletion {
            synchronized(GameMoves) {
                current.value = null
                job = null
            }
            ends.update { it + 1 }
        }
    }

    /** The last moment a stop is still heeded. */
    @Synchronized
    private fun enterSwitch() {
        if (job?.isCancelled == true) throw CancellationException("stopped")
        current.update { it?.copy(done = it.total, switching = true) }
    }

    @Synchronized
    fun cancel() {
        if (current.value?.switching == false) job?.cancel()
    }
}
