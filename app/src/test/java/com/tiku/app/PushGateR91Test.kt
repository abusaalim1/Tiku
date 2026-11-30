package com.tiku.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
// NOTE: the Robolectric @Config annotation is referenced fully
// qualified below — importing it would shadow this app's own
// com.tiku.app.Config (the class under test) in this file.

/**
 * ROUND 91 — THE PUSH-RECIPIENT GATE (owner order 2026-11-30:
 * pushes go to the owner account ONLY, calls included).
 *
 * Pinned:
 *  - [PushGate.mayPushTo] is true for exactly one uid — the
 *    owner's ([Config.OWNER_UID]) — and false for every other
 *    uid, including blank and near-miss shapes;
 *  - [PushGate.owedAction] maps the owner to SEND and every
 *    other receiver to DROP, so a parked owed entry for a
 *    non-owner is dropped at the drain, never delivered;
 *  - over a mixed parked queue, the gate partitions entries
 *    exactly into (owner → SEND) and (everyone else → DROP).
 *
 * Robolectric runner like the R80 owed tests, so the OutboxStore
 * data shapes behave as they do on device. The gate itself is a
 * pure comparison — no Firebase, no network.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class PushGateR91Test {

    private val owner = Config.OWNER_UID
    private val atikaLike = "7f3kQ9xLmZ2hVbN8sPdR4wTyU1" // any non-owner uid shape
    private val randomUid = "zzzzzzzzzzzzzzzzzzzzzzzzzzzz"

    @Test
    fun mayPushTo_ownerOnly() {
        assertTrue("the owner must receive pushes", PushGate.mayPushTo(owner))
        assertFalse("a partner account must never be pushed", PushGate.mayPushTo(atikaLike))
        assertFalse("a random account must never be pushed", PushGate.mayPushTo(randomUid))
        assertFalse("blank receiver is never pushed", PushGate.mayPushTo(""))
        assertFalse(
            "a near-miss uid (owner uid + suffix) is not the owner",
            PushGate.mayPushTo(owner + "x"),
        )
        assertFalse(
            "a near-miss uid (owner uid truncated) is not the owner",
            PushGate.mayPushTo(owner.dropLast(1)),
        )
    }

    @Test
    fun owedAction_ownerSends_everyoneElseDrops() {
        assertEquals(PushGate.OwedAction.SEND, PushGate.owedAction(owner))
        assertEquals(PushGate.OwedAction.DROP, PushGate.owedAction(atikaLike))
        assertEquals(PushGate.OwedAction.DROP, PushGate.owedAction(randomUid))
        assertEquals(PushGate.OwedAction.DROP, PushGate.owedAction(""))
    }

    @Test
    fun owedPartition_mixedQueue() {
        fun entry(msgId: String, peerUid: String) = OutboxStore.OwedNotify(
            msgId = msgId, chatId = "chatX", peerUid = peerUid,
            type = "text", ct = "CT==", iv = "IV==", queuedAtMs = 1_000L,
        )
        val parked = listOf(
            entry("m-owner", owner),
            entry("m-partner", atikaLike),
            entry("m-random", randomUid),
        )
        val sends = parked.filter { PushGate.owedAction(it.peerUid) == PushGate.OwedAction.SEND }
        val drops = parked.filter { PushGate.owedAction(it.peerUid) == PushGate.OwedAction.DROP }
        assertEquals(listOf("m-owner"), sends.map { it.msgId })
        assertEquals(listOf("m-partner", "m-random"), drops.map { it.msgId })
    }

    @Test
    fun ownerUidConstant_pairsWithOwnerEmail() {
        // The gate's uid must be the uid of the OWNER_EMAIL account
        // (settled identity — see Config). This pins the constant
        // against an accidental edit of either side of the pair.
        // ROUND 92: the pinned value is the Auth-verified live uid
        // (R91 pinned a stale, deleted registration's uid, which is
        // what blocked the owner's own pushes).
        assertEquals("HuUsGhSYL8abzEgo4iscSrxz1oJ3", Config.OWNER_UID)
        assertEquals("taiwanserverforff123@gmail.com", Config.OWNER_EMAIL)
    }
}
