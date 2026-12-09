package com.tiku.app

/**
 * ROUND 94 — OWNER-ASYMMETRIC DELETE-FOR-EVERYONE (owner order
 * 2026-12-08): the retention decision, extracted as pure functions
 * so the rule is testable without Firebase or a device.
 *
 * The rule:
 *  - the OWNER deletes for everyone → DESTRUCTIVE: the content is
 *    wiped from the server doc (ciphertext, media fields, chunks),
 *    so the OTHER side sees a real tombstone — "This message was
 *    deleted", no content, nothing to save. Old builds tombstone it
 *    too: their retained check also requires surviving content, and
 *    the destructive write removes it.
 *  - anyone else deletes for everyone → WATERMARK only (Round 77):
 *    the content survives, and the OWNER's side still shows the full
 *    original with the small "Deleted" marker. Owner retention is
 *    absolute.
 *  - the sender's own side always keeps the tombstone, and "Delete
 *    for me" is untouched.
 *
 * The deleter of a delete-for-everyone is always the message's
 * sender (deleteForEveryone guards `!m.me`), so the receiver can
 * decide from the doc's sender: `sender == Config.OWNER_UID`.
 * No schema change.
 */
object DeleteRetention {

    /**
     * The decryptDoc retained gate: true when a delAll doc's content
     * survives on THIS receiver's side (the receiver falls through
     * to the normal decryption and renders the original, flagged
     * deletedForEveryone). Owner-sent deletes never retain — the
     * sender is the owner, so the tombstone wins on every receiver.
     * CALL and GAME kinds never retain (the owner's order enumerates
     * text / audio / photo / video only), exactly as Round 77.
     */
    fun retained(
        delAll: Boolean,
        isOwnMessage: Boolean,
        senderUid: String,
        // ROUND 95: retention is the OWNER's privilege only. A
        // non-owner receiver of a non-owner delete gets the normal
        // tombstone (before this, every receiver retained).
        receiverIsOwner: Boolean,
        kindRaw: String,
        hasTextContent: Boolean,
        mediaSurvived: Boolean,
    ): Boolean {
        if (!delAll || isOwnMessage || !receiverIsOwner) return false
        // ROUND 94: an owner-sent delete destroys the content on the
        // other side — never retained, whatever the doc still holds.
        if (senderUid == Config.OWNER_UID) return false
        return when (kindRaw) {
            "text" -> hasTextContent
            "image", "video", "voice", "audio" -> mediaSurvived
            else -> false
        }
    }

    /** Owner deleter → destructive write; anyone else → watermark only. */
    fun destructiveWrite(isOwnerDeleter: Boolean): Boolean = isOwnerDeleter

    /**
     * RE-DELETE gate: owner-deletes made on builds 144–180 were
     * watermark-only, so their bytes still sit on the server and the
     * other side still sees them. Only the owner may re-delete his
     * own already-tombstoned message (a non-owner's re-delete would
     * just rewrite the same watermark — pointless, refused).
     */
    fun reDeleteAllowed(
        isOwner: Boolean,
        isOwnMessage: Boolean,
        alreadyDeletedForEveryone: Boolean,
    ): Boolean = isOwner && isOwnMessage && alreadyDeletedForEveryone

    /**
     * From the ONE targeted doc get inside the re-delete path: does
     * surviving content remain to destroy? Kind-agnostic on purpose —
     * a call/game payload is ct too, and any surviving ct/eCt or
     * media chunk is bytes still on the server. False means the doc
     * is already destroyed and the re-delete is a silent no-op.
     */
    fun reDeleteHasSurvivingContent(
        hasTextContent: Boolean,
        mediaSurvived: Boolean,
    ): Boolean = hasTextContent || mediaSurvived
}
