package dev.zenithblue.freefall.exec

import java.io.File

/**
 * What the on-device model needs to know about the phone's CPU (docs/09 §3): which cores are
 * the big ones, and whether the CPU has the instructions the native library is built with.
 * Pure functions over what the system files say, so they can be tested without a phone.
 */
object CpuInfo {
    const val MAX_THREADS = 4

    /** Fewer threads than this are not worth it even when only one big core is allowed. */
    const val MIN_THREADS = 2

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
     * What the model's threads should be, given what Android lets this process use.
     *
     * @param threads threads for the model
     * @param pin the cores to pin the model's thread to; empty = no pin (any allowed core)
     * @param allowed the cores this process may run on; null when that could not be read
     * @param big the phone's big cores, allowed or not
     */
    data class Plan(val threads: Int, val pin: List<Int>, val allowed: List<Int>?, val big: List<Int>) {
        /** For the "ready" line: "2 threads pinned to CPUs 5-6 (allowed 0-3,5-6; big cores 4-7)". */
        fun describe(pinned: Boolean = pin.isNotEmpty()): String =
            (if (threads == 1) "1 thread" else "$threads threads") +
                (if (pinned && pin.isNotEmpty()) " pinned to CPUs ${formatCpuList(pin)}" else ", not pinned") +
                " (allowed ${allowed?.let { formatCpuList(it) } ?: "unknown"}" +
                (if (big.isNotEmpty()) "; big cores ${formatCpuList(big)}" else "") + ")"
    }

    /**
     * Android puts a process into a cpuset, and a service that is not on top is usually not
     * allowed every core: a realme X2 Pro allowed the executor CPUs 0-3 and 5-6, so two of its
     * four big cores. Threads beyond the allowed big cores land on little cores and slow every
     * step down, because the fast threads wait for the slow ones. So:
     *
     *  - two or more big cores allowed: one thread per allowed big core (at most [MAX_THREADS]),
     *    pinned to the fastest of them;
     *  - big cores exist but fewer than two are allowed: two threads, not pinned;
     *  - no big cores (all alike, or nothing readable): one thread per allowed core, up to [MAX_THREADS];
     *  - [allowed] unknown: as if every core were allowed.
     *
     * @param allowed from [readAllowed]; cores outside 0 until maxFreqKhz.size are ignored
     */
    fun plan(maxFreqKhz: List<Long?>, allowed: List<Int>?): Plan {
        val cores = maxFreqKhz.size
        val big = bigCores(maxFreqKhz)
        val usable = allowed?.filter { it in 0 until cores }?.distinct()?.sorted()?.takeIf { it.isNotEmpty() }
        if (usable == null) {
            val n = threads(big, cores)
            return Plan(n, if (big.isEmpty()) emptyList() else pinTo(big, maxFreqKhz, n), null, big)
        }
        if (big.isEmpty()) return Plan(usable.size.coerceIn(1, MAX_THREADS), emptyList(), usable, big)
        val allowedBig = big.filter { it in usable }
        if (allowedBig.size < MIN_THREADS) return Plan(usable.size.coerceIn(1, MIN_THREADS), emptyList(), usable, big)
        val n = allowedBig.size.coerceAtMost(MAX_THREADS)
        return Plan(n, pinTo(allowedBig, maxFreqKhz, n), usable, big)
    }

    /** "0-3,5-6" → 0, 1, 2, 3, 5, 6. Null when the text is not such a list. */
    fun parseCpuList(text: String): List<Int>? {
        val out = sortedSetOf<Int>()
        for (part in text.trim().split(',')) {
            val ends = part.trim().split('-')
            val from = ends.getOrNull(0)?.toIntOrNull() ?: return null
            val to = if (ends.size == 1) from else ends.getOrNull(1)?.toIntOrNull() ?: return null
            if (ends.size > 2 || from < 0 || to < from || to - from > 1023) return null
            for (c in from..to) out += c
        }
        return out.toList()
    }

    /** 0, 1, 2, 3, 5, 6 → "0-3,5-6". */
    fun formatCpuList(cpus: List<Int>): String {
        val sorted = cpus.distinct().sorted()
        val parts = mutableListOf<String>()
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] + 1) j++
            parts += if (j == i) "${sorted[i]}" else "${sorted[i]}-${sorted[j]}"
            i = j + 1
        }
        return parts.joinToString(",")
    }

    /** The `Cpus_allowed_list` line of `/proc/<pid>/status`; null when it is missing or unreadable. */
    fun allowedFrom(procStatus: String): List<Int>? {
        val line = procStatus.lineSequence().firstOrNull { it.startsWith("Cpus_allowed_list:") } ?: return null
        return parseCpuList(line.substringAfter(':'))?.takeIf { it.isNotEmpty() }
    }

    /**
     * The cores Android allows this process right now. `/proc/self/status` is about the
     * process's main thread, which nobody pins, so this is the cpuset's list even after the
     * model's own thread was pinned. It changes when Android moves the process to another
     * cpuset, so it is read again before every step.
     */
    fun readAllowed(): List<Int>? = try {
        allowedFrom(File("/proc/self/status").readText())
    } catch (e: Exception) {
        null
    }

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
