package com.tiku.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
// NOTE: the Robolectric @Config annotation is referenced fully
// qualified below — importing it would shadow this app's own
// com.tiku.app.Config (the class under test) in this file.

/**
 * ROUND 94 — OWNER-ASYMMETRIC DELETE-FOR-EVERYONE (owner order
 * 2026-12-08): the retention decision, pinned as pure functions.
 *
 *  - [DeleteRetention.retained]: an owner-sent delete never retains
 *    on the receiver's side (real tombstone, no content); a
 *    non-owner sender keeps the Round-77 watermark — the owner's
 *    side still shows the full original with the "Deleted" marker;
 *    the sender's own side and call/game kinds never retain;
 *    content-less docs never retain.
 *  - [DeleteRetention.destructiveWrite]: owner deleter → destructive
 *    write, anyone else → watermark only.
 *  - [DeleteRetention.reDeleteAllowed]: only the owner may re-delete
 *    his own already-tombstoned message (builds 144–180 watermark
 *    deletes, whose bytes still sit on the server).
 *  - [DeleteRetention.reDeleteHasSurvivingContent]: the targeted doc
 *    get's verdict — any surviving ct/eCt or media chunk means bytes
 *    remain to destroy; nothing surviving means already destroyed
 *    (silent no-op), for every kind including call/game.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class DeleteRetentionR94Test {

    private val owner = Config.OWNER_UID
    private val atikaLike = "7f3kQ9xLmZ2hVbN8sPdR4wTyU1" // any non-owner uid shape

    // ---------- retained: the owner-asymmetric gate ----------

    @Test
    fun retained_ownerSenderNeverRetains_evenWithContent() {
        for (kind in listOf("text", "image", "video", "voice", "audio", "call", "game")) {
            assertFalse(
                "an owner-sent $kind delete must tombstone on the receiver, never retain",
                DeleteRetention.retained(
                    delAll = true, isOwnMessage = false, senderUid = owner, receiverIsOwner = true,
                    kindRaw = kind, hasTextContent = true, mediaSurvived = true,
                ),
            )
        }
    }

    @Test
    fun retained_nonOwnerSenderKeepsRound77Watermark() {
        assertTrue(
            "a partner's deleted text still shows on the owner's side",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "text", hasTextContent = true, mediaSurvived = false,
            ),
        )
        // (An edit's eCt counts as text content too — that OR lives in
        // decryptDoc's hasTextContent argument, not in this gate.)
        for (kind in listOf("image", "video", "voice", "audio")) {
            assertTrue(
                "a partner's deleted $kind still shows on the owner's side",
                DeleteRetention.retained(
                    delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                    kindRaw = kind, hasTextContent = false, mediaSurvived = true,
                ),
            )
        }
    }

    @Test
    fun retained_callAndGameNeverRetain_evenFromNonOwner() {
        for (kind in listOf("call", "game")) {
            assertFalse(
                "a $kind delete keeps the tombstone even from a non-owner sender",
                DeleteRetention.retained(
                    delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                    kindRaw = kind, hasTextContent = true, mediaSurvived = true,
                ),
            )
        }
    }

    @Test
    fun retained_ownSideAndNoDeleteAndNoContentNeverRetain() {
        assertFalse(
            "the sender's own side always keeps the tombstone",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = true, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "text", hasTextContent = true, mediaSurvived = false,
            ),
        )
        assertFalse(
            "a doc without the delAll flag never counts as retained",
            DeleteRetention.retained(
                delAll = false, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "text", hasTextContent = true, mediaSurvived = false,
            ),
        )
        assertFalse(
            "a text delete with no surviving ciphertext keeps the tombstone",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "text", hasTextContent = false, mediaSurvived = false,
            ),
        )
        assertFalse(
            "a media delete with no surviving chunks keeps the tombstone",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "image", hasTextContent = false, mediaSurvived = false,
            ),
        )
        assertFalse(
            "an unknown kind never retains",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = true,
                kindRaw = "sticker", hasTextContent = true, mediaSurvived = true,
            ),
        )
        assertFalse(
            "ROUND 95: a non-owner receiver never retains a non-owner delete",
            DeleteRetention.retained(
                delAll = true, isOwnMessage = false, senderUid = atikaLike, receiverIsOwner = false,
                kindRaw = "text", hasTextContent = true, mediaSurvived = false,
            ),
        )
    }

    // ---------- destructiveWrite: who wipes ----------

    @Test
    fun destructiveWrite_ownerOnly() {
        assertTrue("the owner's delete must destroy the content", DeleteRetention.destructiveWrite(true))
        assertFalse("a non-owner's delete stays a watermark", DeleteRetention.destructiveWrite(false))
    }

    // ---------- reDeleteAllowed: the 144–180 repair path ----------

    @Test
    fun reDeleteAllowed_ownerOwnTombstoneOnly() {
        assertTrue(
            "the owner may re-delete his own already-tombstoned message",
            DeleteRetention.reDeleteAllowed(isOwner = true, isOwnMessage = true, alreadyDeletedForEveryone = true),
        )
        assertFalse(
            "a non-owner may never re-delete",
            DeleteRetention.reDeleteAllowed(isOwner = false, isOwnMessage = true, alreadyDeletedForEveryone = true),
        )
        assertFalse(
            "nobody re-deletes a partner's message",
            DeleteRetention.reDeleteAllowed(isOwner = true, isOwnMessage = false, alreadyDeletedForEveryone = true),
        )
        assertFalse(
            "a first delete is not a re-delete",
            DeleteRetention.reDeleteAllowed(isOwner = true, isOwnMessage = true, alreadyDeletedForEveryone = false),
        )
    }

    // ---------- reDeleteHasSurvivingContent: the doc-get verdict ----------

    @Test
    fun reDeleteHasSurvivingContent_anySurvivingBytesCount() {
        assertTrue(
            "surviving ciphertext means bytes remain to destroy",
            DeleteRetention.reDeleteHasSurvivingContent(hasTextContent = true, mediaSurvived = false),
        )
        assertTrue(
            "surviving media chunks mean bytes remain to destroy",
            DeleteRetention.reDeleteHasSurvivingContent(hasTextContent = false, mediaSurvived = true),
        )
        assertFalse(
            "nothing surviving means already destroyed — silent no-op",
            DeleteRetention.reDeleteHasSurvivingContent(hasTextContent = false, mediaSurvived = false),
        )
    }

    @Test
    fun ownerUidConstant_stillTheR92VerifiedValue() {
        // The gate keys retention off this uid — pin it against an
        // accidental edit (R92: the Auth-verified live uid).
        assertFalse("the owner uid must not be blank", owner.isBlank())
        assertTrue("the owner uid must be the R92-verified value", owner == "HuUsGhSYL8abzEgo4iscSrxz1oJ3")
    }
}
