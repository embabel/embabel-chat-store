/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.chat.store.repository

import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AssetInSession
import com.embabel.chat.store.model.AttachmentInSession
import com.embabel.chat.store.model.MessageData
import com.embabel.chat.store.model.SessionData
import com.embabel.chat.store.model.SessionSummary
import com.embabel.chat.store.model.SimpleStoredMessage
import com.embabel.chat.store.model.StoredSession
import com.embabel.chat.store.model.StoredUser
import java.util.Optional
import org.drivine.schema.VectorIndexSpec

/**
 * Repository for chat session persistence operations.
 *
 * This interface provides CRUD operations for chat sessions and their messages.
 * Sessions are owned by users (implementing [StoredUser]) and contain an ordered
 * list of messages.
 */
interface ChatSessionRepository {

    /**
     * Re-embed stored messages with [embed], and leave the message vector index describing what
     * they now hold.
     *
     * A CHANGE OF EMBEDDING MODEL DOES NOT REACH STORED MESSAGES ON ITS OWN. `MessageData` records
     * `embeddingModel` per row precisely so a caller can tell which vectors a model change has
     * orphaned — and until this existed nothing acted on it. Measured on a live appliance after
     * moving from a 1536-wide model to a 3072-wide one: chunks and propositions were rewritten,
     * and the messages were left at 1536, still searchable and made by a model the queries no
     * longer used.
     *
     * Skips messages whose `embeddingModel` already names [modelName], so a second run costs a
     * scan and no embedding calls, and an interrupted run resumes where it stopped.
     *
     * THE INDEX SPEC IS SUPPLIED, not built here: it is described by `ChatStoreProperties` in the
     * autoconfiguration module, which this one cannot see. The caller that owns the spec for the
     * startup catalog passes the same one here, so the index made at boot and the index remade
     * around a re-embed cannot describe different things.
     *
     * A failed `embed` call is retried on halves of its batch, down to single messages, so one
     * message the service refuses costs only itself; the rest are written. The index is remade
     * however the run ends.
     *
     * @param modelName what the current model calls itself — written onto each row it rewrites
     * @param spec the message vector index, at the width the current model produces
     * @param embed turns message content into vectors; called in batches, and must return exactly
     * one vector per text (any other count is treated as a failed call)
     * @return how many messages were rewritten, and whether the index had to be rebuilt
     * @throws MessageReembedIncompleteException once the index is restored, when some messages
     * could not be embedded — naming them, and saying how many were written. Rerun to retry.
     */
    fun reembedMessages(
        modelName: String,
        spec: VectorIndexSpec,
        embed: (List<String>) -> List<List<Double>>,
    ): MessageReembedReport


    // ==================== Session CRUD ====================

    /**
     * Create a new session owned by the specified user.
     *
     * @param sessionId the session ID (should be UUIDv7 for chronological ordering)
     * @param owner the user who owns the session (must implement [StoredUser])
     * @param title optional title for the session
     * @return the created session
     */
    fun createSession(sessionId: String, owner: StoredUser, title: String? = null): StoredSession

    /**
     * Create a new session owned by the specified user, saying what it is: its kind, the session it
     * is part of, and who it is held with.
     *
     * The default delegates to [createSession] for [SessionWrite.DEFAULT] and rejects anything else
     * unless the implementation supports it.
     *
     * @throws IllegalArgumentException when [SessionWrite.partOf] names a session that does not
     * exist, is itself part of another, is owned by someone else, or is this session; or when
     * anything but [SessionWrite.DEFAULT] is given to an implementation that does not support it
     */
    fun createSession(sessionId: String, owner: StoredUser, title: String?, session: SessionWrite): StoredSession {
        require(session == SessionWrite.DEFAULT) {
            "This chat session repository does not support session kinds, PART_OF or WITH"
        }
        return createSession(sessionId, owner, title)
    }

    /**
     * Create a new session with an initial message.
     *
     * This is a convenience method that combines session creation with adding
     * the first message in a single operation.
     *
     * @param sessionId the session ID (should be UUIDv7 for chronological ordering)
     * @param owner the user who owns the session (must implement [StoredUser])
     * @param title optional title for the session
     * @param messageData the initial message data
     * @param messageAuthor optional author of the message (who sent it)
     * @param messageRecipient optional recipient of the message (who should receive it)
     * @return the created session with the message
     */
    fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String? = null,
        messageData: MessageData,
        messageAuthor: StoredUser? = null,
        messageRecipient: StoredUser? = null
    ): StoredSession

    /**
     * Create a new session with an initial message and its durable asset metadata.
     *
     * The default preserves compatibility for repository implementations that do not
     * support assets. Such implementations can still use this method with an empty list.
     *
     * @throws IllegalArgumentException when assets are supplied to an implementation
     * that has not added durable asset support
     */
    fun createSessionWithMessageAndAssets(
        sessionId: String,
        owner: StoredUser,
        title: String? = null,
        messageData: MessageData,
        messageAuthor: StoredUser? = null,
        messageRecipient: StoredUser? = null,
        assets: List<AssetData>,
    ): StoredSession {
        require(assets.isEmpty()) { "This chat session repository does not support durable assets" }
        return createSessionWithMessage(
            sessionId = sessionId,
            owner = owner,
            title = title,
            messageData = messageData,
            messageAuthor = messageAuthor,
            messageRecipient = messageRecipient,
        )
    }

    /**
     * Create a new session with an initial message carrying everything [addMessage] taking a
     * [MessageWrite] records: its author, every recipient, and its file and data attachments and
     * assets.
     *
     * The default delegates to [createSessionWithMessageAndAssets] when there is at most one
     * recipient (a recipient named twice counts once) and no file or data attachment, which that method has no way to carry, and
     * rejects anything more unless the implementation supports it.
     *
     * @throws IllegalArgumentException when several recipients, file attachments or data
     * attachments are supplied to an implementation that has not added support for them
     */
    fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        write: MessageWrite,
    ): StoredSession {
        val recipients = write.distinctRecipients
        require(recipients.size <= 1 && write.attachments.isEmpty() && write.dataAttachments.isEmpty()) {
            "This chat session repository does not support several recipients or attachments on a session's first message"
        }
        return createSessionWithMessageAndAssets(
            sessionId = sessionId,
            owner = owner,
            title = title,
            messageData = write.messageData,
            messageAuthor = write.author,
            messageRecipient = recipients.firstOrNull(),
            assets = write.assets,
        )
    }

    /**
     * Create a new session with an initial message, saying what the session is: see
     * [createSession] taking a [SessionWrite].
     *
     * The default delegates to [createSessionWithMessage] taking a [MessageWrite] alone for
     * [SessionWrite.DEFAULT] and rejects anything else unless the implementation supports it.
     *
     * @throws IllegalArgumentException as [createSession] taking a [SessionWrite] does, and as
     * [createSessionWithMessage] taking a [MessageWrite] does
     */
    fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        write: MessageWrite,
        session: SessionWrite,
    ): StoredSession {
        require(session == SessionWrite.DEFAULT) {
            "This chat session repository does not support session kinds, PART_OF or WITH"
        }
        return createSessionWithMessage(sessionId, owner, title, write)
    }

    /**
     * Find the session that is part of [partOf] and held with the user [withUserId] — an agent's
     * private conversation inside a thread, say.
     *
     * No database can make that pair unique, so two sessions can match when two callers created one
     * at once. The earliest (lowest `sessionId`) is always the one returned, so every caller settles
     * on the same session.
     *
     * The default returns empty: an implementation that does not support `PART_OF` has no such
     * sessions.
     */
    fun findPart(partOf: String, withUserId: String): Optional<StoredSession> = Optional.empty()

    /**
     * List the sessions that are part of a session, newest-created first, as summaries: the agents'
     * private conversations inside a thread, say, each with who it is held with. Owner listings
     * leave these out, so this is how they are reached from the session they belong to.
     *
     * The default returns none: an implementation that does not support `PART_OF` has no parts.
     *
     * @param sessionId the ID of the session they are part of
     * @return its parts; empty when it has none or does not exist
     */
    fun listParts(sessionId: String): List<SessionSummary> = emptyList()

    /**
     * Find the session that is part of [partOf] and held with [heldWith], creating it when there is
     * none. A created session gets a fresh UUIDv7 ID, is owned by the owner of [partOf], and is of
     * [kind]. When two sessions match, the earliest is returned, as [findPart] does.
     *
     * @throws IllegalArgumentException when [partOf] does not exist or is itself part of another
     * @throws UnsupportedOperationException from an implementation that does not support `PART_OF`
     */
    fun findOrCreatePart(
        partOf: String,
        heldWith: StoredUser,
        kind: String = SessionData.DEFAULT_KIND,
        title: String? = null,
    ): StoredSession = throw UnsupportedOperationException(
        "This chat session repository does not support sessions that are part of another"
    )

    /**
     * Write [SessionData.DEFAULT_KIND] onto every session stored before kinds existed, so the graph
     * holds what such a session already reads as. Safe to run again: a second run finds nothing to
     * write. Listings filtered by kind treat a missing kind as the default either way, so running
     * this is not needed for them to be right.
     *
     * The default does nothing, for an implementation with nothing stored without a kind.
     *
     * @return how many sessions were written
     */
    fun backfillSessionKinds(): Int = 0

    /**
     * Find a session by its ID.
     *
     * @param sessionId the session ID
     * @return the session if found, empty otherwise
     */
    fun findBySessionId(sessionId: String): Optional<StoredSession>

    /**
     * List the top-level sessions owned by a user: those that are not part of another. To list
     * those too, or only one kind, pass a [SessionFilter].
     *
     * @param userId the owner's user ID
     * @param order the sort order; defaults to newest-created first
     * @return the top-level sessions owned by the user
     */
    fun listSessionsForUser(
        userId: String,
        order: SessionOrder = SessionOrder.CREATED,
    ): List<StoredSession>

    /**
     * List the sessions owned by a user that pass [filter].
     *
     * The default filters [listSessionsForUser] in memory, which suits an implementation whose
     * listing returns every session; a database-backed implementation should push the filter into
     * the query, as [ChatSessionRepositoryImpl] does.
     */
    fun listSessionsForUser(userId: String, order: SessionOrder, filter: SessionFilter): List<StoredSession> =
        listSessionsForUser(userId, order).filter { filter.matches(it.session, it.partOf?.sessionId) }

    /**
     * List one page of sessions in [SessionPageRequest.order], using an opaque keyset cursor.
     *
     * Under [SessionOrder.CREATED] the keyset is `sessionId` descending, which is creation order
     * for UUIDv7 IDs; under [SessionOrder.LAST_ACTIVITY] it is `(lastActivityAt, sessionId)`
     * descending, with the ID acting only as a unique tie-breaker. A cursor is bound to the order
     * that issued it and is rejected if replayed against the other.
     *
     * There is no snapshot isolation across requests: under [SessionOrder.LAST_ACTIVITY],
     * concurrent activity may move a session ahead of an already-issued cursor, so it can be seen
     * twice or missed. [SessionOrder.CREATED] keys on an immutable value and so is stable.
     *
     * Returns the sessions that pass [SessionPageRequest.filter]: by default, the top-level ones.
     */
    fun listSessionsForUser(userId: String, page: SessionPageRequest): SessionPage<StoredSession> =
        SessionPaging.inMemory(listSessionsForUser(userId, page.order, page.filter), page) { it.session }

    /**
     * List a user's top-level sessions as lightweight summaries — owner plus a message count
     * computed in the query, without loading the messages. Suited to session-list
     * UIs that show a "N messages" badge but not the conversation bodies.
     *
     * @param userId the owner's user ID
     * @param order the sort order; defaults to newest-created first
     * @return one [SessionSummary] per owned top-level session
     */
    fun listSessionSummariesForUser(
        userId: String,
        order: SessionOrder = SessionOrder.CREATED,
    ): List<SessionSummary>

    /**
     * Lightweight equivalent of [listSessionsForUser] taking a [SessionFilter], with the same default.
     */
    fun listSessionSummariesForUser(userId: String, order: SessionOrder, filter: SessionFilter): List<SessionSummary> =
        listSessionSummariesForUser(userId, order).filter { filter.matches(it.session, it.partOf?.sessionId) }

    /**
     * Lightweight equivalent of [listSessionsForUser] with identical ordering, filter and cursor semantics.
     */
    fun listSessionSummariesForUser(userId: String, page: SessionPageRequest): SessionPage<SessionSummary> =
        SessionPaging.inMemory(listSessionSummariesForUser(userId, page.order, page.filter), page) { it.session }

    /**
     * Count the top-level sessions owned by a user, without loading them: as many as
     * [listSessionsForUser] returns.
     *
     * @param userId the owner's user ID
     * @return the number of top-level sessions owned by the user
     */
    fun countSessionsForUser(userId: String): Long

    /**
     * Count the sessions owned by a user that pass [filter]: as many as [listSessionsForUser]
     * taking the same filter returns.
     *
     * The default counts the in-memory listing; a database-backed implementation should count in
     * the query.
     */
    fun countSessionsForUser(userId: String, filter: SessionFilter): Long =
        listSessionSummariesForUser(userId, SessionOrder.CREATED, filter).size.toLong()

    /**
     * Update the title of a session. Only the title is written: a message added to the session,
     * or activity recorded on it, at the same moment is kept.
     *
     * @param sessionId the session ID
     * @param title the new title
     * @throws IllegalArgumentException when there is no session with this ID
     */
    fun updateSessionTitle(sessionId: String, title: String)

    /**
     * Delete a session and all its messages, and the sessions that are part of it with theirs.
     * The users they are owned by, held with, or written by are kept.
     *
     * The asset and attachment metadata of those messages goes with them, but not the content it
     * names. [ChatSessionRepositoryImpl] given an event publisher publishes a
     * [com.embabel.chat.store.event.SessionDeletedEvent] carrying that metadata once the delete
     * has committed, so the content can be deleted too.
     *
     * @param sessionId the session ID
     */
    fun deleteSession(sessionId: String)

    // ==================== Assets and Attachments ====================

    /**
     * Find an asset's metadata by its `storedAssetId`, with the message, session and owner that hold
     * it: what a host checks, before it serves the content, that the caller may read the session.
     *
     * The default finds nothing: an implementation that does not support it has no lookup by asset.
     *
     * @param storedAssetId the asset's [AssetData.storedAssetId]
     * @return the asset where it is held, or null when no session holds an asset of this ID
     */
    fun findAsset(storedAssetId: String): AssetInSession? = null

    /**
     * Find a file attachment's metadata by its `attachmentId`, with the message, session and owner
     * that hold it. See [findAsset].
     *
     * The default finds nothing: an implementation that does not support it has no lookup by
     * attachment.
     *
     * @param attachmentId the attachment's [AttachmentData.attachmentId]
     * @return the attachment where it is held, or null when no session holds an attachment of this ID
     */
    fun findAttachment(attachmentId: String): AttachmentInSession? = null

    /**
     * List a session's asset metadata, in the order of the messages that hold it. Several assets of
     * one message come in no set order. The sessions that are part of this one are not included:
     * list each of those by its own ID.
     *
     * The default reads them from [getMessages], which loads every message; a database-backed
     * implementation should read them in one query, as [ChatSessionRepositoryImpl] does.
     *
     * @param sessionId the session ID
     * @return the session's assets; empty when it has none or does not exist
     */
    fun assets(sessionId: String): List<AssetData> = getMessages(sessionId).flatMap { it.assets }

    /**
     * List a session's file attachment metadata, in the order of the messages that hold it. See
     * [assets].
     *
     * @param sessionId the session ID
     * @return the session's attachments; empty when it has none or does not exist
     */
    fun attachments(sessionId: String): List<AttachmentData> = getMessages(sessionId).flatMap { it.attachments }

    // ==================== Message Operations ====================

    /**
     * Add a message to a session.
     *
     * @param sessionId the session ID
     * @param messageData the message data
     * @param author optional author of the message (who sent it)
     * @param recipient optional recipient of the message (who should receive it)
     * @param attachments files attached to this message; empty for most messages
     * @return the updated session
     */
    fun addMessage(
        sessionId: String,
        messageData: MessageData,
        author: StoredUser? = null,
        recipient: StoredUser? = null,
        attachments: List<AttachmentData> = emptyList()
    ): StoredSession

    /**
     * Add a message and its durable asset metadata to a session.
     *
     * This is separate from [addMessage] to preserve the existing message and attachment
     * write path for callers that do not produce assets.
     * The default delegates to [addMessage] for an empty asset list and rejects non-empty
     * lists unless the implementation supports durable assets.
     *
     * @throws IllegalArgumentException when assets are supplied to an implementation
     * that has not added durable asset support
     */
    fun addMessageWithAssets(
        sessionId: String,
        messageData: MessageData,
        author: StoredUser? = null,
        recipient: StoredUser? = null,
        attachments: List<AttachmentData> = emptyList(),
        assets: List<AssetData>,
    ): StoredSession {
        require(assets.isEmpty()) { "This chat session repository does not support durable assets" }
        return addMessage(
            sessionId = sessionId,
            messageData = messageData,
            author = author,
            recipient = recipient,
            attachments = attachments,
        )
    }

    /**
     * Add a message with everything a multi-party chat records about it: its author, every
     * recipient it addresses, and its file and data attachments and assets.
     *
     * The default delegates to [addMessageWithAssets] when there is at most one recipient (a
     * recipient named twice counts once) and no data attachment, and rejects anything more unless the implementation supports it.
     *
     * @throws IllegalArgumentException when several recipients or data attachments are
     * supplied to an implementation that has not added multi-party support
     */
    fun addMessage(sessionId: String, write: MessageWrite): StoredSession {
        val recipients = write.distinctRecipients
        require(recipients.size <= 1 && write.dataAttachments.isEmpty()) {
            "This chat session repository does not support several recipients or data attachments"
        }
        return addMessageWithAssets(
            sessionId = sessionId,
            messageData = write.messageData,
            author = write.author,
            recipient = recipients.firstOrNull(),
            attachments = write.attachments,
            assets = write.assets,
        )
    }

    /**
     * Get all messages in a session.
     *
     * @param sessionId the session ID
     * @return list of messages in chronological order
     */
    fun getMessages(sessionId: String): List<SimpleStoredMessage>

    /**
     * Get the distinct users who authored a message in a session, skipping the
     * message nodes in between. Returns an empty list if the session does not exist
     * or has no attributed messages.
     *
     * @param sessionId the session ID
     * @return the distinct message authors
     */
    fun getParticipants(sessionId: String): List<StoredUser>

    // ==================== Message Updates ====================

    /**
     * Set the narration text on a specific message.
     *
     * Narration is enrichment, not activity: it deliberately does not advance the session's
     * `lastActivityAt`, so adding narration never reorders a session in a listing ordered by
     * [SessionOrder.LAST_ACTIVITY], and never reorders the message within its thread.
     *
     * @param sessionId the session owning the message
     * @param messageId the message to narrate, as minted when it was added
     * @param narration the TTS-friendly narration text
     * @return true if the message was found and updated, false otherwise
     */
    fun updateMessageNarration(sessionId: String, messageId: String, narration: String): Boolean

    /**
     * Update the narration text for a message.
     * Finds the latest assistant message without narration in the given session.
     *
     * @param conversationId the session/conversation ID
     * @param narration the TTS-friendly narration text
     */
    @Deprecated(
        "Guesses which message to narrate, and races the asynchronous message write: a " +
            "narration arriving before its message is persisted attaches to the previous " +
            "un-narrated assistant message. Use the messageId-keyed overload.",
        ReplaceWith("updateMessageNarration(conversationId, messageId, narration)"),
    )
    fun updateMessageNarration(conversationId: String, narration: String)

    // ==================== Bulk Operations ====================

    /**
     * Delete all sessions (for testing). Publishes no
     * [com.embabel.chat.store.event.SessionDeletedEvent]: content outside the graph is left as it is.
     */
    fun deleteAll()
}
