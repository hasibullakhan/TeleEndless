package com.awd.teledrive.data.repository

import com.awd.teledrive.core.TdErrors
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class TelegramSendGateTest {

    @Test
    fun destinationClassifier_handlesOwnPrivatePublicAndFailSafeUnknown() {
        assertEquals(
            DestinationTier.OWN_PRIVATE,
            TelegramSendGate.classifyDestination(
                destChatId = 100L,
                savedMessagesChatId = 100L,
                isPrivateChat = null,
                hasPublicUsername = null
            )
        )
        assertEquals(
            DestinationTier.OWN_PRIVATE,
            TelegramSendGate.classifyDestination(
                destChatId = 200L,
                savedMessagesChatId = 100L,
                isPrivateChat = true,
                hasPublicUsername = null
            )
        )
        assertEquals(
            DestinationTier.OWN_PRIVATE,
            TelegramSendGate.classifyDestination(
                destChatId = -1001L,
                savedMessagesChatId = 100L,
                isPrivateChat = false,
                hasPublicUsername = false
            )
        )
        assertEquals(
            DestinationTier.PUBLIC,
            TelegramSendGate.classifyDestination(
                destChatId = -1002L,
                savedMessagesChatId = 100L,
                isPrivateChat = false,
                hasPublicUsername = true
            )
        )
        // Unknown / unresolvable metadata MUST fail-safe to stricter PUBLIC tier
        assertEquals(
            DestinationTier.PUBLIC,
            TelegramSendGate.classifyDestination(
                destChatId = -1003L,
                savedMessagesChatId = 100L,
                isPrivateChat = false,
                hasPublicUsername = null
            )
        )
        assertEquals(
            DestinationTier.PUBLIC,
            TelegramSendGate.classifyDestination(
                destChatId = -1004L,
                savedMessagesChatId = 100L,
                isPrivateChat = null,
                hasPublicUsername = null
            )
        )
    }

    @Test
    fun floodPauseFormula_neverClampsLongWaitsAndAddsSafetyMargin() {
        // Short wait (10s): 10 + max(30, 1) + 2 = 42s
        assertEquals(42, TelegramSendGate.computeFloodPauseSec(10, jitterSec = 2))
        // 798s wait (owner beta.5 log!): 798 + ceil(79.8=80) + 3 = 881s
        assertEquals(881, TelegramSendGate.computeFloodPauseSec(798, jitterSec = 3))
        // 1200s wait (must NEVER clamp to 900s!): 1200 + 120 + 2 = 1322s
        assertEquals(1322, TelegramSendGate.computeFloodPauseSec(1200, jitterSec = 2))
        // 3600s wait: 3600 + 360 + 5 = 3965s
        assertEquals(3965, TelegramSendGate.computeFloodPauseSec(3600, jitterSec = 5))
    }

    @Test
    fun formatWaitCountdown_formatsSecondsMinutesAndHoursCleanly() {
        assertEquals("0s", TelegramSendGate.formatWaitCountdown(0))
        assertEquals("45s", TelegramSendGate.formatWaitCountdown(45))
        assertEquals("13m 18s", TelegramSendGate.formatWaitCountdown(798))
        assertEquals("1h 0m 5s", TelegramSendGate.formatWaitCountdown(3605))
    }

    @Test
    fun adaptiveBurstRampsUpOnClean30s_andLatencyBrakeCutsSpeedBeforeFlood() {
        var now = 1_000_000L
        val gate = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { now }, jitterSecProvider = { 2 })
        val ctx = JobPacingContext("job_1", DestinationTier.OWN_PRIVATE)

        // Starts at 2.0/s
        val r0 = gate.reserveForItems("slot1", -1001L, 10, ctx, nowMs = now)
        assertTrue(r0.burstMode)
        assertEquals(2.0, r0.effectiveRatePerSec, 0.01)
        assertEquals(2, r0.maxConcurrencyAllowed)
        assertEquals(20, r0.maxBatchAllowed)

        // After 30 clean seconds -> +0.25/s = 2.25/s
        now += 30_000L
        val r1 = gate.reserveForItems("slot1", -1001L, 10, ctx, nowMs = now)
        assertEquals(2.25, r1.effectiveRatePerSec, 0.01)

        // After 120 more clean seconds -> capped at max 3.0/s (never exceeds 3.0/s!)
        now += 120_000L
        val r2 = gate.reserveForItems("slot1", -1001L, 10, ctx, nowMs = now)
        assertEquals(3.0, r2.effectiveRatePerSec, 0.01)

        // Confirm latency rises (>= 2.5s soft brake, then >= 5.0s hard brake) -> cuts speed BEFORE any 429 flood!
        repeat(6) {
            now += 1_000L
            gate.recordConfirmedItem("slot1", ctx, confirmLatencyMs = 3_500L, nowMs = now)
        }
        assertTrue("Soft latency brake should engage", ctx.latencyBrakeActive)
        assertTrue("Burst rate must drop below 3.0/s under latency rise", ctx.adaptiveBurstRatePerSec < 3.0)

        repeat(8) {
            now += 1_000L
            gate.recordConfirmedItem("slot1", ctx, confirmLatencyMs = 7_000L, nowMs = now)
        }
        assertTrue("Severe latency brake should engage", ctx.latencyBrakeSevere)
        val (batchCap, concCap) = gate.currentPlanLimits("slot1", -1001L, ctx, nowMs = now)
        assertEquals("Severe brake must drop concurrency to 1", 1, concCap)
        assertTrue("Severe brake must shrink batch size", batchCap <= 5)
    }

    @Test
    fun floodWaitPersistsAcrossRestart_enforcesAutoResumeCap30m_andResumesHalfSpeedWithTrialBatch1() {
        val persistence = InMemorySlotGatePersistence()
        var now = 2_000_000L
        val gate1 = TelegramSendGate(persistence, clockMs = { now }, jitterSecProvider = { 2 })
        val ctx = JobPacingContext("job_flood", DestinationTier.OWN_PRIVATE)

        // Flood #1: 798s (<= 30m -> wait & auto-resume)
        val v1 = gate1.recordFloodWait("slot1", -1001L, serverRetryAfterSec = 798, jobCtx = ctx, nowMs = now)
        assertFalse("880s <= 1800s should auto-resume (Q2=A)", v1.shouldPauseJob)
        assertEquals(880, v1.totalWaitSec) // 798 + 80 + 2 = 880s
        assertTrue(ctx.burstDisabledForJob)
        assertEquals(1, ctx.postFloodBatchCap) // 1-item trial batch
        assertEquals(0.50, ctx.postFloodRefillFactor, 0.001)

        // Simulate app kill & restart: brand-new TelegramSendGate reading the same persistence!
        now += 100_000L // 100s elapsed during restart
        val gate2 = TelegramSendGate(persistence, clockMs = { now }, jitterSecProvider = { 2 })
        val waitAfterRestart = gate2.activeWaitStatus("slot1", nowMs = now)
        assertNotNull("Persisted flood wait MUST survive restart", waitAfterRestart)
        assertEquals(780, waitAfterRestart!!.remainingSec)
        assertEquals("persisted_restart", waitAfterRestart.source)
        // Tokens MUST stay empty during wait (zero sends/probes allowed!)
        val blockedRes = gate2.reserveForItems("slot1", -9999L, 1, JobPacingContext("other_job", DestinationTier.OWN_PRIVATE), nowMs = now)
        assertNotNull("Account-global gate must block ALL other destinations during flood wait", blockedRes.floodWaitStatus)
        assertEquals(0.0, blockedRes.effectiveRatePerSec, 0.0001)

        // Advance past floodUntil -> resumes at half refill (30/min = 0.5/s), burst disabled, concurrency 1, trial batch 1
        now = v1.floodUntilMs + 1_000L
        assertNull(gate2.activeWaitStatus("slot1", nowMs = now))
        val afterResume = gate2.reserveForItems("slot1", -1001L, 1, ctx, nowMs = now)
        assertNull(afterResume.floodWaitStatus)
        assertFalse("Burst must remain disabled after flood", afterResume.burstMode)
        assertEquals(1, afterResume.maxBatchAllowed)
        assertEquals(1, afterResume.maxConcurrencyAllowed)
        assertEquals(0.5, afterResume.effectiveRatePerSec, 0.02)

        // Flood #2: 60s -> quarter refill (0.25x), still <= 30m
        val v2 = gate2.recordFloodWait("slot1", -1001L, serverRetryAfterSec = 60, jobCtx = ctx, nowMs = now)
        assertFalse(v2.shouldPauseJob)
        assertEquals(0.25, ctx.postFloodRefillFactor, 0.001)

        // Flood #3 in same job -> exceeds MAX_AUTO_FLOOD_RESUMES_PER_JOB (3) -> pauses job cleanly!
        now = v2.floodUntilMs + 5_000L
        val v3 = gate2.recordFloodWait("slot1", -1001L, serverRetryAfterSec = 30, jobCtx = ctx, nowMs = now)
        assertTrue("3rd flood in same job must pause cleanly", v3.shouldPauseJob)
        assertTrue(v3.exceededMaxResumes)
        assertTrue(ctx.floodLimitExceeded)

        // Long flood > 30 min (e.g. 2,000s -> 2,202s > 1,800s) pauses on 1st occurrence (Q2=A)
        val freshCtx = JobPacingContext("job_long_flood", DestinationTier.OWN_PRIVATE)
        now += 500_000L
        val vLong = gate2.recordFloodWait("slot1", -1001L, serverRetryAfterSec = 2_000, jobCtx = freshCtx, nowMs = now)
        assertTrue("Wait > 30 min must pause cleanly instead of keeping foreground loop blocked", vLong.shouldPauseJob)
        assertFalse(vLong.exceededMaxResumes)
        assertEquals(2_202, vLong.totalWaitSec)
    }

    @Test
    fun peerFloodHardStops_andPremiumFloodDoesNotPoisonSendGate() {
        var now = 3_000_000L
        val gate = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { now })
        val ctx = JobPacingContext("job_peer", DestinationTier.OWN_PRIVATE)

        // FLOOD_PREMIUM_WAIT_X is NOT a send flood wait!
        assertTrue(TdErrors.isPremiumFloodWait("FLOOD_PREMIUM_WAIT_30"))
        assertNull(TdErrors.retryAfterSec(429, "FLOOD_PREMIUM_WAIT_30"))
        assertEquals(30, TdErrors.premiumFloodRetryAfterSec("FLOOD_PREMIUM_WAIT_30"))
        val classifiedPrem = MoveCopyEngine.classifyTdError(429, "FLOOD_PREMIUM_WAIT_30")
        assertTrue("Premium flood must NOT classify as send FLOOD_WAIT", classifiedPrem.kind != MoveCopyErrorKind.FLOOD_WAIT)
        assertNull("Send gate must remain open on premium flood", gate.activeWaitStatus("slot1", nowMs = now))

        // PEER_FLOOD is classified separately and hard-stops with @SpamBot notice
        assertTrue(TdErrors.isPeerFlood("PEER_FLOOD"))
        assertNull(TdErrors.retryAfterSec(400, "PEER_FLOOD"))
        val classifiedPeer = MoveCopyEngine.classifyTdError(400, "PEER_FLOOD")
        assertEquals(MoveCopyErrorKind.PEER_FLOOD, classifiedPeer.kind)
        assertFalse(classifiedPeer.retryable)

        val reason = gate.recordPeerFlood("slot1", ctx, nowMs = now)
        assertTrue(ctx.peerFloodHit)
        assertTrue(reason.contains("@SpamBot"))
    }

    @Test
    fun withSendPermit_enforcesStrictMax2Concurrency() = runBlocking {
        val gate = TelegramSendGate(InMemorySlotGatePersistence())
        val ctx = JobPacingContext("job_conc", DestinationTier.OWN_PRIVATE)
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)

        (1..20).map {
            async {
                gate.withSendPermit("slot1", ctx) {
                    val cur = inFlight.incrementAndGet()
                    peak.updateAndGet { old -> maxOf(old, cur) }
                    delay(10)
                    inFlight.decrementAndGet()
                }
            }
        }.awaitAll()

        assertTrue("Peak concurrency ${peak.get()} must never exceed 2", peak.get() <= 2)
        assertEquals(peak.get(), ctx.observedPeakConcurrency)
    }
}
