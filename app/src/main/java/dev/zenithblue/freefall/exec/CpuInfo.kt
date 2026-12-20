package dev.zenithblue.freefall.exec

import java.io.File

/**
 * What the on-device model needs to know about the phone's CPU (docs/09 §3): which cores are
 * the big ones, and whether the CPU has the instructions the native library is built with.
 * Pure functions over what the system files say, so they can be tested without a phone.
 */
object CpuInfo {
    const val MAX_THREADS = 4

    /**
     * The big cores: every core whose top frequency is above the slowest cluster's. A Snapdragon
     * 855 reports 4 × 1.78 GHz, 3 × 2.42 GHz and 1 × 2.84 GHz, which gives cores 4 to 7. When
     * all cores are alike, or nothing can be read, there is no "big" and the list is empty.
     *
     * @param maxFreqKhz `cpuinfo_max_freq` of core 0, 1, 2…; null where it could not be read
     */
    fun bigCores(maxFreqKhz: List<Long?>): List<Int> {
        val known = maxFreqKhz.withIndex().filter { (it.value ?: 0L) > 0L }
        if (known.size < maxFreqKhz.size || known.isEmpty()) return emptyList()
        val slowest = known.minOf { it.value!! }
        val big = known.filter { it.value!! > slowest }.map { it.index }
        return if (big.isEmpty() || big.size == known.size) emptyList() else big
    }

    /** Threads for the model: one per big core, at most [MAX_THREADS]; without big cores, up to that many cores. */
    fun threads(big: List<Int>, cores: Int): Int =
        if (big.isNotEmpty()) big.size.coerceAtMost(MAX_THREADS) else cores.coerceIn(1, MAX_THREADS)

    /** The cores to pin to: the fastest [threads] of the big ones (a ninth "prime" core included). */
    fun pinTo(big: List<Int>, maxFreqKhz: List<Long?>, threads: Int): List<Int> =
        big.sortedWith(compareByDescending<Int> { maxFreqKhz.getOrNull(it) ?: 0L }.thenBy { it }).take(threads).sorted()

    /**
     * The arm64 library is built for ARMv8.2 with dot product and half-precision floats.
     * `/proc/cpuinfo` lists those as `asimddp` and `asimdhp` (with `fphp`).
     */
    fun hasArm82(procCpuinfo: String): Boolean {
        val line = procCpuinfo.lineSequence().firstOrNull { it.startsWith("Features") } ?: return false
        val features = line.substringAfter(':').trim().split(Regex("\\s+")).toSet()
        return "asimddp" in features && "asimdhp" in features && "fphp" in features
    }

    fun readMaxFreqs(cores: Int = Runtime.getRuntime().availableProcessors()): List<Long?> = (0 until cores).map { i ->
        try {
            File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
        } catch (e: Exception) {
            null
        }
    }

    fun readProcCpuinfo(): String = try {
        File("/proc/cpuinfo").readText()
    } catch (e: Exception) {
        ""
    }
}
