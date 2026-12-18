package com.ffindia.panel

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class EngineState(
    val busy: Boolean = false,
    val headshot: Boolean = false,
    val antiBan: Boolean = false,
    val crosshair: Boolean = false,
    val noRecoil: Boolean = false,
    val unlimitedAmmo: Boolean = false,
    val autoFire: Boolean = false,
    val espBox: Boolean = false,
    val espLine: Boolean = false,
    val espHealth: Boolean = false,
    val teleport: Boolean = false,
    val rooted: Boolean = false,
    val pid: Int = -1,
    val patches: Int = 0,
    val progress: Int = -1,
    val message: String = "ENGINE READY"
)

private data class PatchRecord(
    val address: Long,
    val original: ByteArray,
    val label: String
)

object Engine {
    private const val MODULE = "libil2cpp.so"
    private const val MODULE_BUDGET = 350L * 1024 * 1024
    private const val HEAP_BUDGET = 900L * 1024 * 1024
    private const val CODE_BUDGET = 400L * 1024 * 1024
    private const val MAX_LOCKS = 48

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val patches = LinkedHashMap<Long, PatchRecord>()

    private var cachedPid = -1
    private var cachedHead: Map<String, List<MemoryScanner.Match>> = emptyMap()
    private var watchdog: Job? = null
    private var lastProgressTick = 0L

    fun init(context: Context) {
        Config.load(context.applicationContext)
        _state.update { it.copy(message = "AOB ENGINE READY") }
    }

    fun setCrosshair(on: Boolean) {
        _state.update {
            it.copy(
                crosshair = on,
                message = if (on) "CROSSHAIR ON • Works without root"
                else "CROSSHAIR OFF • Works without root"
            )
        }
    }

    fun note(text: String) {
        _state.update { it.copy(message = text) }
    }

    fun toggle(key: String, on: Boolean) {
        _state.update { s ->
            val updated = when (key) {
                "noRecoil" -> s.copy(noRecoil = on)
                "unlimitedAmmo" -> s.copy(unlimitedAmmo = on)
                "autoFire" -> s.copy(autoFire = on)
                "espBox" -> s.copy(espBox = on)
                "espLine" -> s.copy(espLine = on)
                "espHealth" -> s.copy(espHealth = on)
                "teleport" -> s.copy(teleport = on)
                else -> s
            }
            val label = when (key) {
                "noRecoil" -> "NO RECOIL"
                "unlimitedAmmo" -> "UNLIMITED AMMO"
                "autoFire" -> "AUTO-FIRE"
                "espBox" -> "ESP BOX"
                "espLine" -> "ESP LINE"
                "espHealth" -> "ENEMY HEALTH"
                "teleport" -> "TELEPORT TO ENEMY BASE"
                else -> key.uppercase()
            }
            val msg = when {
                !on -> "$label OFF"
                key == "autoFire" ->
                    "AUTO-FIRE ON • Drag FIRE target over the game fire button"
                !s.rooted ->
                    "$label ON • ROOT REQUIRED for real memory effect\nRootless: crosshair + auto-fire + guest reset work."
                else -> "$label ON"
            }
            updated.copy(message = msg)
        }
    }

    suspend fun setHeadshot(on: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (_state.value.busy) return@withContext false
        mutex.withLock {
            if (on && _state.value.headshot) return@withLock true
            if (!Root.hasRoot()) {
                _state.update {
                    it.copy(
                        busy = false,
                        headshot = false,
                        rooted = false,
                        progress = -1,
                        message = "ROOT REQUIRED\nHeadshot patch needs root. Panel + game launch work without root."
                    )
                }
                return@withLock false
            }
            _state.update {
                it.copy(
                    busy = true,
                    progress = if (on) 0 else -1,
                    message = if (on) "SCANNING MEMORY…" else "RESTORING HEADSHOT…"
                )
            }

            try {
                if (!on) {
                    val pid = Root.findGamePid()
                    val restored = restoreLabel(pid, "HEADSHOT")
                    _state.update {
                        it.copy(
                            busy = false,
                            headshot = false,
                            progress = -1,
                            patches = patches.size,
                            message = "HEADSHOT OFF • $restored LOCKS RESTORED"
                        )
                    }
                    return@withLock true
                }

                val pid = Root.findGamePid()
                    ?: throw IllegalStateException("Free Fire India is not running. Open the game first.")
                val regions = Root.readMaps(pid)
                if (regions.isEmpty()) {
                    throw IllegalStateException("Could not read /proc/$pid/maps. Is root granted?")
                }

                val matches = if (cachedPid == pid && cachedHead.isNotEmpty()) {
                    cachedHead
                } else {
                    scanHeadshot(pid, regions).also {
                        cachedPid = pid
                        cachedHead = it
                    }
                }

                if (matches.isEmpty()) {
                    _state.update {
                        it.copy(
                            busy = false,
                            headshot = false,
                            pid = pid,
                            progress = -1,
                            message = "AOB NOT FOUND\nOpen the lobby, then retry."
                        )
                    }
                    return@withLock false
                }

                var applied = 0
                var skipped = 0
                val seen = HashSet<Long>()
                val samples = ArrayList<String>(4)

                for ((patternName, list) in matches) {
                    val pattern = Config.headshots.firstOrNull { it.name == patternName } ?: continue
                    for (match in list) {
                        val headAddress = match.address + pattern.head
                        val hipAddress = match.address + pattern.hip
                        if (!match.region.contains(headAddress, 4) ||
                            !match.region.contains(hipAddress, 4)
                        ) {
                            skipped++
                            continue
                        }
                        if (!seen.add(headAddress)) continue

                        val hipValue = Root.readU32(pid, hipAddress)
                        if (hipValue == null) {
                            skipped++
                            continue
                        }
                        if (hipValue == 0L || hipValue == 0xFFFFFFFFL) {
                            skipped++
                            continue
                        }

                        if (!patches.containsKey(headAddress)) {
                            val original = Root.readMemory(pid, headAddress, 4)
                            if (original == null || original.size != 4) {
                                skipped++
                                continue
                            }
                            patches[headAddress] = PatchRecord(headAddress, original, "HEADSHOT")
                        }

                        if (Root.writeU32(pid, headAddress, hipValue)) {
                            applied++
                            if (samples.size < 3) {
                                samples.add("0x${hipValue.toString(16)}")
                            }
                        } else {
                            skipped++
                        }
                    }
                }

                val summary = matches.entries.joinToString(" • ") {
                    it.key.replace("AIMBOT_", "") + ":" + it.value.size
                }

                if (applied == 0) {
                    _state.update {
                        it.copy(
                            busy = false,
                            headshot = false,
                            pid = pid,
                            progress = -1,
                            patches = patches.size,
                            message = "AOB $summary\n0 WRITES • try lobby / training"
                        )
                    }
                    return@withLock false
                }

                _state.update {
                    it.copy(
                        busy = false,
                        headshot = true,
                        pid = pid,
                        progress = -1,
                        patches = patches.size,
                        message = "HEADSHOT ON • $applied LOCKS\n$summary"
                    )
                }
                true
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        busy = false,
                        headshot = false,
                        progress = -1,
                        patches = patches.size,
                        message = (t.message ?: "HEADSHOT PATCH FAILED").take(180)
                    )
                }
                false
            }
        }
    }

    suspend fun setAntiBan(on: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (_state.value.busy) return@withContext false
        mutex.withLock {
            if (on && _state.value.antiBan) return@withLock true
            if (!Root.hasRoot()) {
                _state.update {
                    it.copy(
                        busy = false,
                        antiBan = false,
                        rooted = false,
                        progress = -1,
                        message = "ROOT REQUIRED\nAnti-ban patch needs root."
                    )
                }
                return@withLock false
            }
            _state.update {
                it.copy(
                    busy = true,
                    progress = if (on) 0 else -1,
                    message = if (on) "SCANNING RESET GUEST…" else "RESTORING ANTI-BAN…"
                )
            }

            try {
                if (!on) {
                    val pid = Root.findGamePid()
                    val restored = restoreLabel(pid, "ANTIBAN")
                    _state.update {
                        it.copy(
                            busy = false,
                            antiBan = false,
                            progress = -1,
                            patches = patches.size,
                            message = "ANTI-BAN OFF • $restored PATCHES RESTORED"
                        )
                    }
                    return@withLock true
                }

                val pid = Root.findGamePid()
                    ?: throw IllegalStateException("Free Fire India is not running. Open the game first.")
                val regions = Root.readMaps(pid)
                val code = regions.filter {
                    it.readable && it.executable && it.path.contains(MODULE)
                }
                if (code.isEmpty()) {
                    throw IllegalStateException("$MODULE is not loaded yet. Enter the lobby first.")
                }

                val found = MemoryScanner.scan(
                    pid = pid,
                    patterns = Config.antiBan.map { it.aob },
                    regions = code,
                    maxMatchesPerPattern = 4,
                    budgetBytes = CODE_BUDGET,
                    onProgress = progressReporter("SCANNING RESET GUEST")
                )

                var applied = 0
                val names = ArrayList<String>()
                for ((patternName, list) in found) {
                    val pattern = Config.antiBan.firstOrNull { it.name == patternName } ?: continue
                    var hit = false
                    for (match in list) {
                        val address = match.address
                        if (!match.region.contains(address, pattern.replacement.size)) continue
                        val current = Root.readMemory(pid, address, pattern.replacement.size) ?: continue
                        if (!patches.containsKey(address)) {
                            patches[address] = PatchRecord(address, current, "ANTIBAN")
                        }
                        if (Root.writeMemory(pid, address, pattern.replacement)) {
                            applied++
                            hit = true
                        }
                    }
                    if (hit) names.add(pattern.name)
                }

                if (applied == 0) {
                    _state.update {
                        it.copy(
                            busy = false,
                            antiBan = false,
                            pid = pid,
                            progress = -1,
                            patches = patches.size,
                            message = "RESET GUEST AOB NOT FOUND\nTry another game version."
                        )
                    }
                    return@withLock false
                }

                _state.update {
                    it.copy(
                        busy = false,
                        antiBan = true,
                        pid = pid,
                        progress = -1,
                        patches = patches.size,
                        message = "ANTI-BAN ON • $applied PATCHES\n${names.joinToString()}"
                    )
                }
                true
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        busy = false,
                        antiBan = false,
                        progress = -1,
                        patches = patches.size,
                        message = (t.message ?: "ANTI-BAN PATCH FAILED").take(180)
                    )
                }
                false
            }
        }
    }

    suspend fun restoreAll(reason: String = "MEMORY RESTORED") = withContext(Dispatchers.IO) {
        mutex.withLock {
            _state.update { it.copy(busy = true, message = "RESTORING ORIGINAL BYTES…") }
            val pid = Root.findGamePid()
            var restored = 0
            val entries = patches.entries.toList().asReversed()
            for ((address, record) in entries) {
                if (pid == null || Root.writeMemory(pid, address, record.original)) {
                    restored++
                }
                patches.remove(address)
            }
            cachedPid = -1
            cachedHead = emptyMap()
            _state.update {
                it.copy(
                    busy = false,
                    headshot = false,
                    antiBan = false,
                    pid = pid ?: -1,
                    patches = 0,
                    progress = -1,
                    message = "$reason • $restored PATCHES"
                )
            }
        }
    }

    suspend fun refreshProcess() = withContext(Dispatchers.IO) {
        if (_state.value.busy) return@withContext
        val rooted = Root.hasRoot()
        val pid = Root.findGamePid() ?: -1
        val old = _state.value.pid
        if (pid == old) {
            if (rooted != _state.value.rooted) {
                _state.update { it.copy(rooted = rooted) }
            }
            return@withContext
        }

        if (old != -1) {
            patches.clear()
            cachedPid = -1
            cachedHead = emptyMap()
            _state.update {
                it.copy(
                    pid = pid,
                    rooted = rooted,
                    headshot = false,
                    antiBan = false,
                    patches = 0,
                    progress = -1,
                    message = when {
                        !rooted && pid == -1 -> "ROOTLESS MODE\nOpen Free Fire. Memory patch needs root."
                        !rooted -> "ROOTLESS MODE • GAME FOUND\nCrosshair works. Headshot/anti-ban need root."
                        pid == -1 -> "GAME CLOSED • PATCHES CLEARED"
                        else -> "GAME RESTARTED • RE-ENABLE"
                    }
                )
            }
        } else {
            _state.update {
                it.copy(
                    pid = pid,
                    rooted = rooted,
                    message = when {
                        !rooted && pid == -1 -> "ROOTLESS MODE\nOpen Free Fire. Memory patch needs root."
                        !rooted -> "ROOTLESS MODE • GAME FOUND\nCrosshair works. Headshot/anti-ban need root."
                        pid == -1 -> "OPEN FREE FIRE INDIA"
                        else -> "GAME FOUND • READY"
                    }
                )
            }
        }
    }

    fun startWatchdog(scope: CoroutineScope) {
        if (watchdog?.isActive == true) return
        watchdog = scope.launch {
            while (isActive) {
                delay(5000)
                try {
                    refreshProcess()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun scanHeadshot(
        pid: Int,
        allRegions: List<Root.MapRegion>
    ): Map<String, List<MemoryScanner.Match>> {
        val module = allRegions.filter { it.readable && it.path.contains(MODULE) }
        val result = HashMap<String, MutableList<MemoryScanner.Match>>()

        if (module.isNotEmpty()) {
            val moduleResult = MemoryScanner.scan(
                pid = pid,
                patterns = Config.headshots.map { it.aob },
                regions = module,
                maxMatchesPerPattern = MAX_LOCKS,
                budgetBytes = MODULE_BUDGET,
                onProgress = progressReporter("MODULE SCAN")
            )
            for ((k, v) in moduleResult) {
                result.getOrPut(k) { ArrayList() }.addAll(v)
            }
        }

        val missing = Config.headshots.filter { (result[it.name]?.size ?: 0) == 0 }
        if (missing.isNotEmpty()) {
            val heap = allRegions
                .filter { region ->
                    region.writable &&
                        !region.executable &&
                        region.size >= 4096 &&
                        !region.path.contains(MODULE) &&
                        !region.path.contains("/dev/") &&
                        region.path != "[vvar]" &&
                        region.path != "[vdso]"
                }
                .sortedWith(compareBy({ heapPriority(it.path) }, { -it.size }))

            if (heap.isNotEmpty()) {
                val heapResult = MemoryScanner.scan(
                    pid = pid,
                    patterns = missing.map { it.aob },
                    regions = heap,
                    maxMatchesPerPattern = MAX_LOCKS,
                    budgetBytes = HEAP_BUDGET,
                    onProgress = progressReporter("HEAP SCAN")
                )
                for ((k, v) in heapResult) {
                    result.getOrPut(k) { ArrayList() }.addAll(v)
                }
            }
        }

        return result.mapValues { it.value.distinctBy { m -> m.address } }
    }

    private fun heapPriority(path: String): Int = when {
        path.contains("libc_malloc") -> 0
        path.contains("scudo") -> 1
        path.contains("dalvik-main space") -> 2
        path.contains("dalvik-large object") -> 3
        path.contains("dalvik") -> 4
        path.contains("[heap]") -> 5
        path.contains("anon") -> 6
        else -> 7
    }

    private fun progressReporter(label: String): (Long, Long) -> Unit = { scanned, total ->
        val percent = if (total > 0) ((scanned * 100L) / total).toInt().coerceIn(0, 99) else 0
        val now = System.currentTimeMillis()
        if (now - lastProgressTick > 300L || percent >= 99) {
            lastProgressTick = now
            _state.update {
                it.copy(
                    progress = percent,
                    message = "$label ${human(scanned)} / ${human(total)}"
                )
            }
        }
    }

    private fun restoreLabel(pid: Int?, label: String): Int {
        var restored = 0
        val entries = patches.entries.filter { it.value.label == label }.toList().asReversed()
        for ((address, record) in entries) {
            if (pid == null || Root.writeMemory(pid, address, record.original)) {
                restored++
            }
            patches.remove(address)
        }
        return restored
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "${bytes / (1024 * 1024)} MB"
        else -> "${bytes / 1024} KB"
    }
}
