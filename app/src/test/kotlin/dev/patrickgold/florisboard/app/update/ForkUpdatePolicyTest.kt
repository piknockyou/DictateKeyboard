/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing:
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.app.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The fork-build update gate: one stored timestamp and one stored skipped build number.
 * These cases pin the edges that are easy to get subtly wrong — a long absence must produce
 * exactly one check (never a catch-up burst), a skipped version must stay skipped while the
 * next higher build is offered, and a manual check must bypass the 48-hour throttle.
 */
class ForkUpdatePolicyTest {

    private val interval = ForkUpdatePolicy.CHECK_INTERVAL_MS
    private val now = 1_800_000_000_000L

    private fun release(versionCode: Int) = ForkUpdatePolicy.LatestForkRelease(
        versionName = "6.5.1",
        versionCode = versionCode,
        apkUrl = "https://example.invalid/dictate.apk",
        releaseName = "Dictate 6.5.1 (fork build)",
    )

    private fun decide(
        lastCheckMs: Long,
        skippedVersionCode: Int = 0,
        installedVersionCode: Int = 100,
        latest: ForkUpdatePolicy.LatestForkRelease? = release(200),
        force: Boolean = false,
        nowMs: Long = now,
    ) = ForkUpdatePolicy.decide(
        nowMs = nowMs,
        installedVersionCode = installedVersionCode,
        lastCheckMs = lastCheckMs,
        skippedVersionCode = skippedVersionCode,
        latest = latest,
        force = force,
    )

    @Test
    fun `a fork release tag parses into name and build number`() {
        assertEquals("6.5.1" to 1440010850, ForkUpdatePolicy.parseForkTag("fork-v6.5.1-1440010850"))
    }

    @Test
    fun `an upstream tag does not parse as a fork release`() {
        assertNull(ForkUpdatePolicy.parseForkTag("v6.5.1"))
    }

    @Test
    fun `a fresh install is due a check on first open`() {
        assertIs<ForkUpdatePolicy.Decision.Offer>(decide(lastCheckMs = 0L))
    }

    @Test
    fun `inside 48 hours an automatic check is not due`() {
        assertEquals(
            ForkUpdatePolicy.Decision.NotDue,
            decide(lastCheckMs = now - interval + 1),
        )
    }

    @Test
    fun `at exactly 48 hours an automatic check is due`() {
        assertIs<ForkUpdatePolicy.Decision.Offer>(decide(lastCheckMs = now - interval))
    }

    /** One comparison decides; a long absence can never queue multiple checks. */
    @Test
    fun `a long absence is still exactly one due check`() {
        assertIs<ForkUpdatePolicy.Decision.Offer>(decide(lastCheckMs = now - 40 * interval))
    }

    @Test
    fun `a manual check bypasses the throttle`() {
        assertIs<ForkUpdatePolicy.Decision.Offer>(
            decide(lastCheckMs = now, force = true),
        )
    }

    @Test
    fun `an equal or lower build is up to date even when forced`() {
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, installedVersionCode = 200, force = true),
        )
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, installedVersionCode = 300, force = true),
        )
    }

    @Test
    fun `no fork release yet is up to date`() {
        assertEquals(
            ForkUpdatePolicy.Decision.UpToDate,
            decide(lastCheckMs = 0L, latest = null, force = true),
        )
    }

    @Test
    fun `the skipped build is flagged while a higher build is offered normally`() {
        val skipped = decide(lastCheckMs = 0L, skippedVersionCode = 200)
        assertIs<ForkUpdatePolicy.Decision.Offer>(skipped)
        assertEquals(true, skipped.skippedByUser)

        val higher = decide(lastCheckMs = 0L, skippedVersionCode = 200, latest = release(201))
        assertIs<ForkUpdatePolicy.Decision.Offer>(higher)
        assertEquals(false, higher.skippedByUser)
    }
}
