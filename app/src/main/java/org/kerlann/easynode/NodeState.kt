package org.kerlann.easynode

import androidx.annotation.StringRes
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class NodeStatus { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

data class NodeInfo(
    val height: Long,
    val targetHeight: Long,
    val incoming: Int,
    val outgoing: Int,
    val synchronized: Boolean,
    val databaseSize: Long,
    val version: String,
) {
    val progress: Float
        get() {
            val target = maxOf(targetHeight, height)
            return if (target <= 0) 0f else (height.toFloat() / target).coerceIn(0f, 1f)
        }
}

/** Raison pour laquelle le minage est en pause. */
enum class MiningPause(@StringRes val text: Int) {
    BAD_ADDRESS(R.string.mine_pause_address),
    NOT_SYNCED(R.string.mine_pause_sync),
    NOT_CHARGING(R.string.mine_pause_charging),
    TOO_HOT(R.string.mine_pause_hot),               // batterie à 60 °C
    SYSTEM_HOT(R.string.mine_pause_system_hot),     // Android signale une surchauffe
}

data class MiningInfo(
    val active: Boolean,
    val speed: Long,       // H/s
    val threads: Int,
    val difficulty: Long,  // difficulté du réseau
    val pause: MiningPause?,
    val tempC: Float = 0f, // température de la batterie (°C, 0 si inconnue)
    val thermal: Int = -1, // niveau de chauffe donné par Android (0 = normal … 6), -1 si inconnu
)

/** État partagé entre le service (qui fait tourner monerod) et l'interface. */
object NodeState {
    private const val MAX_LOG_LINES = 3000

    private val _status = MutableStateFlow(NodeStatus.STOPPED)
    val status: StateFlow<NodeStatus> = _status

    private val _info = MutableStateFlow<NodeInfo?>(null)
    val info: StateFlow<NodeInfo?> = _info

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    private val _mining = MutableStateFlow<MiningInfo?>(null)
    val mining: StateFlow<MiningInfo?> = _mining

    /** Réveille tout de suite la boucle du service après un changement de réglage du minage. */
    private val _miningWake = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val miningWake: SharedFlow<Unit> = _miningWake

    fun setStatus(s: NodeStatus) {
        _status.value = s
        if (s == NodeStatus.STARTING) _error.value = null
        if (s == NodeStatus.STOPPED || s == NodeStatus.ERROR) {
            _info.value = null
            _mining.value = null
            _fastModeStarted.value = null
        }
    }

    fun setMining(m: MiningInfo?) { _mining.value = m }

    /** Mode du minage choisi au démarrage de monerod (true = rapide) ; null = nœud arrêté. */
    private val _fastModeStarted = MutableStateFlow<Boolean?>(null)
    val fastModeStarted: StateFlow<Boolean?> = _fastModeStarted

    fun setFastModeStarted(v: Boolean?) { _fastModeStarted.value = v }

    fun wakeMining() { _miningWake.tryEmit(Unit) }

    fun setInfo(i: NodeInfo?) { _info.value = i }

    fun fail(message: String) {
        _error.value = message
        appendLog("!! $message")
        setStatus(NodeStatus.ERROR)
    }

    fun setError(message: String?) { _error.value = message }

    fun appendLog(line: String) {
        _log.update { (it + line).takeLast(MAX_LOG_LINES) }
        writeToFile(line)
    }

    // ── Journal enregistré dans un fichier : il survit aux redémarrages et aux plantages de l'app ──

    /** Taille max du fichier ; au-delà il devient journal.old.log (on garde donc 2 fichiers). */
    private const val MAX_FILE_BYTES = 2_000_000L
    private var logFile: File? = null
    private var writer: BufferedWriter? = null

    /**
     * À appeler au démarrage de l'activité et du service (une seule fois par lancement de l'app) :
     * recharge les dernières lignes du fichier, ajoute une ligne de séparation
     * et enregistre les plantages de l'app dans le journal.
     */
    @Synchronized
    fun init(ctx: Context) {
        if (logFile != null) return
        val f = File(ctx.applicationContext.filesDir, "journal.log")
        logFile = f
        if (f.exists()) {
            val old = try { f.readLines() } catch (_: Exception) { emptyList() }
            _log.value = old.takeLast(MAX_LOG_LINES)
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        appendLog("===== $stamp · app started =====")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                Log.getStackTraceString(e).lines().filter { it.isNotBlank() }.take(40).forEachIndexed { i, l ->
                    appendLog(if (i == 0) "!! CRASH [${t.name}] $l" else "!!   $l")
                }
            } catch (_: Exception) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    /**
     * Efface le journal : l'écran, journal.log et l'ancien journal.old.log.
     * Le nœud et le minage ne sont pas touchés ; une ligne datée indique l'effacement.
     */
    @Synchronized
    fun clearLog() {
        try { writer?.close() } catch (_: Exception) {}
        writer = null
        logFile?.let { f ->
            f.delete()
            File(f.parentFile, "journal.old.log").delete()
        }
        _log.value = emptyList()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        appendLog("===== $stamp · log cleared =====")
    }

    @Synchronized
    private fun writeToFile(line: String) {
        val f = logFile ?: return
        try {
            if (writer == null) writer = BufferedWriter(FileWriter(f, true))
            writer?.apply { write(line); newLine(); flush() }
            if (f.length() > MAX_FILE_BYTES) {
                writer?.close(); writer = null
                f.renameTo(File(f.parentFile, "journal.old.log"))
            }
        } catch (_: Exception) {
            writer = null
        }
    }
}
