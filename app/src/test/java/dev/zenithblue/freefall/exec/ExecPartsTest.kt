package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.bench.BenchRow
import dev.zenithblue.freefall.bench.LatencyLog
import dev.zenithblue.freefall.net.Inbound
import dev.zenithblue.freefall.net.LocalServer
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The small parts around the on-device executor (docs/09 §3). */
class ExecPartsTest {
    // ---- CPU ---------------------------------------------------------------------------

    /** Snapdragon 855: four small cores, three big ones and a faster "prime" core. */
    private val sd855 = listOf<Long?>(1785600, 1785600, 1785600, 1785600, 2419200, 2419200, 2419200, 2841600)

    @Test
    fun theBigCoresOfASnapdragon855AreFourToSeven() {
        val big = CpuInfo.bigCores(sd855)
        assertEquals(listOf(4, 5, 6, 7), big)
        assertEquals(4, CpuInfo.threads(big, 8))
        assertEquals(listOf(4, 5, 6, 7), CpuInfo.pinTo(big, sd855, 4))
    }

    // What Android allows the process (its cpuset) decides the threads, not the phone's core list.

    @Test
    fun aCpuListIsReadAndWrittenTheWayTheKernelDoes() {
        assertEquals(listOf(0, 1, 2, 3, 5, 6), CpuInfo.parseCpuList("0-3,5-6"))
        assertEquals(listOf(0, 1, 2, 3, 5, 6), CpuInfo.parseCpuList(" 5-6,0-3\n"))
        assertEquals(listOf(7), CpuInfo.parseCpuList("7"))
        assertEquals(listOf(0, 2, 4), CpuInfo.parseCpuList("0,2,4"))
        for (bad in listOf("", "a", "3-1", "1-2-3", "0-", "-1", "0,,1", "0-99999")) assertNull(bad, CpuInfo.parseCpuList(bad))
        assertEquals("0-3,5-6", CpuInfo.formatCpuList(listOf(5, 0, 1, 6, 2, 3, 3)))
        assertEquals("7", CpuInfo.formatCpuList(listOf(7)))
        assertEquals("0,2,4-5", CpuInfo.formatCpuList(listOf(0, 2, 4, 5)))
        assertEquals("", CpuInfo.formatCpuList(emptyList()))
    }

    @Test
    fun theAllowedCoresComeFromTheStatusFileOfTheProcess() {
        val status = "Name:\tfreefall:executor\nThreads:\t23\nCpus_allowed:\t6f\nCpus_allowed_list:\t0-3,5-6\nMems_allowed:\t1\n"
        assertEquals(listOf(0, 1, 2, 3, 5, 6), CpuInfo.allowedFrom(status))
        assertNull(CpuInfo.allowedFrom("Name:\tx\nCpus_allowed:\t6f\n"))
        assertNull(CpuInfo.allowedFrom("Cpus_allowed_list:\tnonsense\n"))
        assertNull(CpuInfo.allowedFrom(""))
    }

    /** The case of the test phone: the executor's process may use CPUs 0-3 and 5-6 only. */
    @Test
    fun onlyTheAllowedBigCoresGetAThread() {
        val plan = CpuInfo.plan(sd855, listOf(0, 1, 2, 3, 5, 6))
        assertEquals(2, plan.threads)
        assertEquals(listOf(5, 6), plan.pin)
        assertEquals(listOf(4, 5, 6, 7), plan.big)
        assertEquals("2 threads pinned to CPUs 5-6 (allowed 0-3,5-6; big cores 4-7)", plan.describe())
        assertEquals("2 threads, not pinned (allowed 0-3,5-6; big cores 4-7)", plan.describe(pinned = false))
    }

    @Test
    fun withEveryCoreAllowedThePlanIsTheOldOne() {
        val plan = CpuInfo.plan(sd855, (0..7).toList())
        assertEquals(4, plan.threads)
        assertEquals(listOf(4, 5, 6, 7), plan.pin)
        // Not readable: as if every core were allowed, and the line says so.
        val unknown = CpuInfo.plan(sd855, null)
        assertEquals(4, unknown.threads)
        assertEquals(listOf(4, 5, 6, 7), unknown.pin)
        assertEquals("4 threads pinned to CPUs 4-7 (allowed unknown; big cores 4-7)", unknown.describe())
        assertEquals(unknown.copy(allowed = null), CpuInfo.plan(sd855, emptyList()))
    }

    @Test
    fun threeAllowedBigCoresGetThreeThreadsAndThePrimeCoreIsAmongThem() {
        val plan = CpuInfo.plan(sd855, listOf(0, 1, 2, 3, 4, 6, 7))
        assertEquals(3, plan.threads)
        assertEquals(listOf(4, 6, 7), plan.pin)
    }

    @Test
    fun withFewerThanTwoBigCoresAllowedThereAreTwoThreadsAndNoPin() {
        val littleOnly = CpuInfo.plan(sd855, listOf(0, 1, 2, 3))
        assertEquals(2, littleOnly.threads)
        assertEquals(emptyList<Int>(), littleOnly.pin)
        assertEquals("2 threads, not pinned (allowed 0-3; big cores 4-7)", littleOnly.describe())
        val oneBig = CpuInfo.plan(sd855, listOf(0, 1, 2, 3, 7))
        assertEquals(2, oneBig.threads)
        assertEquals(emptyList<Int>(), oneBig.pin)
        val oneCore = CpuInfo.plan(sd855, listOf(2))
        assertEquals(1, oneCore.threads)
        assertEquals("1 thread, not pinned (allowed 2; big cores 4-7)", oneCore.describe())
    }

    @Test
    fun withoutBigCoresThereIsOneThreadPerAllowedCoreUpToFour() {
        val alike = listOf<Long?>(2000000, 2000000, 2000000, 2000000, 2000000, 2000000)
        assertEquals(CpuInfo.Plan(4, emptyList(), (0..5).toList(), emptyList()), CpuInfo.plan(alike, (0..5).toList()))
        assertEquals(2, CpuInfo.plan(alike, listOf(1, 4)).threads)
        assertEquals("2 threads, not pinned (allowed 0-1)", CpuInfo.plan(listOf(null, null), listOf(0, 1)).describe())
        // Cores the phone does not have are not counted.
        assertEquals(listOf(0, 1), CpuInfo.plan(listOf(null, null), listOf(0, 1, 9)).allowed)
    }

    @Test
    fun withMoreBigCoresThanThreadsTheFastestArePicked() {
        val freqs = listOf<Long?>(1800000, 1800000, 2400000, 2400000, 2400000, 2400000, 2400000, 3000000)
        val big = CpuInfo.bigCores(freqs)
        assertEquals(6, big.size)
        assertEquals(4, CpuInfo.threads(big, 8))
        assertEquals(listOf(2, 3, 4, 7), CpuInfo.pinTo(big, freqs, 4))
    }

    @Test
    fun coresThatAreAllAlikeOrUnreadableGiveNoPinning() {
        assertEquals(emptyList<Int>(), CpuInfo.bigCores(listOf(2000000, 2000000, 2000000, 2000000)))
        assertEquals(emptyList<Int>(), CpuInfo.bigCores(listOf(1800000, null, 2400000, 2400000)))
        assertEquals(emptyList<Int>(), CpuInfo.bigCores(emptyList()))
        assertEquals(4, CpuInfo.threads(emptyList(), 8))
        assertEquals(2, CpuInfo.threads(emptyList(), 2))
        assertEquals(1, CpuInfo.threads(emptyList(), 0))
    }

    @Test
    fun theLibraryNeedsDotProductAndHalfFloats() {
        val a76 = "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp\nCPU implementer\t: 0x51\n"
        val a53 = "processor\t: 0\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid\n"
        assertTrue(CpuInfo.hasArm82(a76))
        assertFalse(CpuInfo.hasArm82(a53))
        assertFalse(CpuInfo.hasArm82(""))
        // "asimddp" must be a word of its own, not part of another.
        assertFalse(CpuInfo.hasArm82("Features\t: fp asimd fphp asimdhp xasimddpx\n"))
    }

    // ---- the engine's answer ------------------------------------------------------------

    @Test
    fun theEnginesAnswerIsAHeaderLineAndTheText() {
        val r = ExecResult.parse("0 730 726 9 1500 80000 412000 2\n{\"a\":[{\"tap\":\"e3\"}]}".toByteArray())
        assertTrue(r.ok)
        assertEquals(730, r.promptTokens)
        assertEquals(726, r.cachedTokens)
        assertEquals(9, r.generatedTokens)
        assertEquals(80000L, r.prefillUs)
        assertEquals(412000L, r.generateUs)
        assertEquals(2, r.checkpoints)
        assertEquals("{\"a\":[{\"tap\":\"e3\"}]}", r.text)
    }

    @Test
    fun textKeepsItsNewlinesAndNonAsciiCharacters() {
        val r = ExecResult.parse("0 1 0 2 1 1 1 0\nGrüße 🙂\nzweite Zeile".toByteArray(Charsets.UTF_8))
        assertEquals("Grüße 🙂\nzweite Zeile", r.text)
    }

    @Test
    fun aBrokenAnswerIsAFailureNotACrash() {
        assertEquals(ExecResult.FAILED, ExecResult.parse(ByteArray(0)).code)
        assertEquals(ExecResult.FAILED, ExecResult.parse("no header".toByteArray()).code)
        assertEquals(ExecResult.FAILED, ExecResult.parse("0 1 2\ntext".toByteArray()).code)
        assertEquals(ExecResult.FAILED, ExecResult.parse("0 a b c d e f g\ntext".toByteArray()).code)
        // The header of the engine before checkpoints, one field short.
        assertEquals(ExecResult.FAILED, ExecResult.parse("0 730 726 9 1500 80000 412000\ntext".toByteArray()).code)
        val aborted = ExecResult.parse("3 700 650 0 900 120000 0 1\ncancelled".toByteArray())
        assertEquals(ExecResult.ABORTED, aborted.code)
        assertFalse(aborted.ok)
    }

    // ---- state messages ------------------------------------------------------------------

    @Test
    fun aStateMessageReadsBackAsTheSameState() {
        val s = ScreenState(
            41, "com.android.settings", ".Settings\$Sub", true, 90, true, false, true, 123L, 456L,
            listOf(
                UiNode("e3", "edit", "wifi", "Search", "query", 100, 50, 900, 100, "ceF"),
                UiNode("e9", "ime", "keyboard", "", "", 0, 620, 1000, 1000, "", 1),
                UiNode("e17", "btn", "", "Back", "", 0, 50, 100, 100, "c"),
            ),
        )
        assertEquals(s, StateJson.parse(Json.parseToJsonElement(Protocol.state(s)).jsonObject))
    }

    @Test
    fun aMessageThatIsNotAStateGivesNull() {
        assertNull(StateJson.parse(Json.parseToJsonElement("""{"v":1,"type":"diff","seq":3}""").jsonObject))
        assertNull(StateJson.parse(Json.parseToJsonElement("""{"v":1,"type":"state","seq":3,"nodes":[{"id":"e1","r":"btn","b":[1,2,3]}]}""").jsonObject))
    }

    // ---- who may use the local server ---------------------------------------------------

    @Test
    fun theExecutorsTokenAlwaysGetsInAndOthersOnlyWithTheUsersSwitch() {
        // Switch off, executor running: nobody but the executor.
        assertTrue(LocalServer.allows("exec", userSwitch = false, userToken = "", executorToken = "exec"))
        assertFalse(LocalServer.allows(null, userSwitch = false, userToken = "", executorToken = "exec"))
        assertFalse(LocalServer.allows("user", userSwitch = false, userToken = "user", executorToken = "exec"))
        // Switch on, no user token: as before, anyone on the phone.
        assertTrue(LocalServer.allows(null, userSwitch = true, userToken = "", executorToken = ""))
        // Switch on with a token: that token or the executor's.
        assertTrue(LocalServer.allows("user", userSwitch = true, userToken = "user", executorToken = "exec"))
        assertTrue(LocalServer.allows("exec", userSwitch = true, userToken = "user", executorToken = "exec"))
        assertFalse(LocalServer.allows("guess", userSwitch = true, userToken = "user", executorToken = "exec"))
        assertFalse(LocalServer.allows(null, userSwitch = true, userToken = "user", executorToken = "exec"))
        // No executor: an empty token is not a key.
        assertFalse(LocalServer.allows("", userSwitch = false, userToken = "", executorToken = ""))
    }

    // ---- when the executor runs -----------------------------------------------------------

    @Test
    fun onDeviceRunsOrSaysWhatIsMissingAutoStaysQuietCloudNeverRuns() {
        assertTrue(ExecutorHost.plan("device", modelPresent = true).run)
        assertTrue(ExecutorHost.plan("auto", modelPresent = true).run)
        assertFalse(ExecutorHost.plan("cloud", modelPresent = true).run)

        val noModel = ExecutorHost.plan("device", modelPresent = false)
        assertFalse(noModel.run)
        assertTrue(noModel.problem.contains("No model"))

        val auto = ExecutorHost.plan("auto", modelPresent = false)
        assertFalse(auto.run)
        assertEquals("", auto.problem)
    }

    @Test
    fun theModelIsV5() {
        // ff-exec-q35-08b-v5-Q8_0.gguf at the root of jica98/ff-exec-q35-08b-v5, 811,841,152 bytes: the
        // size and the SHA-256 that Hugging Face lists for the file, and that a download here had.
        assertEquals("ff-exec-q35-08b-v5-Q8_0.gguf", ModelStore.MODEL_NAME)
        assertEquals("https://huggingface.co/jica98/ff-exec-q35-08b-v5/resolve/main/ff-exec-q35-08b-v5-Q8_0.gguf", ModelStore.MODEL_URL)
        assertEquals("3bab52f65256cc21fae2dc1bd4dcb5cd3becef310bb0d6a46c68b40b66d3c16e", ModelStore.MODEL_SHA256)
        assertEquals(811_841_152L, ModelStore.MODEL_BYTES)
        assertEquals(ModelStore.MODEL_SHA256, ModelStore.normalizeSha(ModelStore.MODEL_SHA256))
    }

    // ---- protocol and bench.csv --------------------------------------------------------

    private val stepJson =
        """{"v":1,"type":"exec_step","sg":"s3","step":2,"seq":41,"aid":"x2","prompt_tokens":730,"cached_tokens":726,"generated_tokens":9,""" +
            """"prefill_ms":80.25,"generate_ms":412.0,"total_ms":1234.5,"t_ready_ns":1000,"t_decided_ns":2000,"t_dispatch_ns":3000,"ok":true,"out":"{}"}"""

    @Test
    fun theExecutorsMessagesParse() {
        val step = Protocol.parseInbound(stepJson) as Inbound.ExecStep
        assertEquals("s3", step.sg)
        assertEquals(2, step.step)
        assertEquals(730, step.promptTokens)
        assertEquals(726, step.cachedTokens)
        assertEquals(80.25, step.prefillMs, 0.0001)
        assertEquals(1234.5, step.totalMs, 0.0001)
        assertEquals(3000L, step.tDispatchNs)
        assertTrue(step.ok)
        assertEquals(stepJson, step.json)

        val status = Protocol.parseInbound("""{"v":1,"type":"exec_status","state":"ready","detail":"4 threads","model":"ff-exec | 812 MB"}""") as Inbound.ExecStatus
        assertEquals("ready", status.state)
        assertEquals("ff-exec | 812 MB", status.model)

        val sub = Protocol.parseInbound("""{"v":1,"type":"subgoal","sg":"s3","subgoal":" Open Display ","goal":"Dark theme"}""") as Inbound.Subgoal
        assertEquals("Open Display", sub.subgoal)
        assertEquals("Dark theme", sub.goal)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"subgoal","sg":"s3","subgoal":"  "}""") is Inbound.Invalid)

        // Passed on with the goal filled in when the planner sent none.
        val out = Json.parseToJsonElement(Protocol.subgoal("s4", "Open Display", "")).jsonObject
        assertEquals("\"Open Display\"", out["goal"].toString())

        // The mode (docs/04): "model" is kept and passed on; anything else is the default and is left out.
        assertEquals("auto", sub.mode)
        assertEquals("model", (Protocol.parseInbound("""{"v":1,"type":"subgoal","subgoal":"Open Display","mode":"model"}""") as Inbound.Subgoal).mode)
        assertEquals("auto", (Protocol.parseInbound("""{"v":1,"type":"subgoal","subgoal":"Open Display","mode":"fast"}""") as Inbound.Subgoal).mode)
        assertTrue("mode" !in out)
        assertEquals("\"model\"", Json.parseToJsonElement(Protocol.subgoal("s5", "Open Display", "", "model")).jsonObject["mode"].toString())

        // Who decided a step: the model unless the message says "rule".
        assertEquals("model", step.by)
        val ruled = Protocol.parseInbound(stepJson.replace("\"ok\":true", "\"ok\":true,\"by\":\"rule\"")) as Inbound.ExecStep
        assertEquals("rule", ruled.by)
        assertEquals("rule", LatencyLog.HEADER.split(",").zip(LatencyLog.stepLine(ruled).split(",")).toMap()["mode"])
    }

    @Test
    fun stepRowsAndBenchmarkRowsShareOneHeader() {
        val columns = LatencyLog.HEADER.split(",")
        assertTrue(LatencyLog.HEADER.startsWith(BenchRow.CSV_HEADER + ","))
        assertEquals(listOf("prompt_tokens", "cached_tokens", "generated_tokens", "prefill_ms", "generate_ms", "total_ms"), columns.takeLast(6))

        val step = LatencyLog.stepLine(Protocol.parseInbound(stepJson) as Inbound.ExecStep).split(",")
        assertEquals(columns.size, step.size)
        val row = columns.zip(step).toMap()
        assertEquals("exec:s3", row["run_id"])
        assertEquals("executor", row["variant"])
        assertEquals("ondevice", row["mode"])
        assertEquals("2", row["trial"])
        assertEquals("1000", row["t_ready"])
        assertEquals("2000", row["t_recv"])
        assertEquals("3000", row["t_exec_end"])
        assertEquals("1", row["ok"])
        assertEquals("730", row["prompt_tokens"])
        assertEquals("726", row["cached_tokens"])
        assertEquals("80.25", row["prefill_ms"])
        assertEquals("412.0", row["generate_ms"])
        assertEquals("1234.5", row["total_ms"])

        val bench = LatencyLog.benchLine(BenchRow("r1", "native", "local", 3, 100, 1, 2, 3, 4, 5, 6, true)).split(",")
        assertEquals(columns.size, bench.size)
        assertEquals("", columns.zip(bench).toMap()["prompt_tokens"])
    }
}
