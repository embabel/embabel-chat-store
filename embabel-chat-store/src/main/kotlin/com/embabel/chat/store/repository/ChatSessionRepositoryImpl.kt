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

import com.embabel.chat.store.event.SessionCreatedEvent
import com.embabel.chat.store.event.SessionDeletedEvent
import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AssetInSession
import com.embabel.chat.store.model.AttachmentInSession
import com.embabel.chat.store.model.AttributedMessage
import com.embabel.chat.store.model.DeletableSession
import com.embabel.chat.store.model.DeletableSessionMedia
import com.embabel.chat.store.model.MessageData
import com.embabel.chat.store.model.MessageInSession
import com.embabel.chat.store.model.NewMessageInSession
import com.embabel.chat.store.model.SessionData
import com.embabel.chat.store.model.SessionDataProperties
import com.embabel.chat.store.model.SessionMedia
import com.embabel.chat.store.model.SessionParticipants
import com.embabel.chat.store.model.SessionRef
import com.embabel.chat.store.model.SessionRefProperties
import com.embabel.chat.store.model.SessionSummary
import com.embabel.chat.store.model.SessionSummaryQueryDsl
import com.embabel.chat.store.model.SimpleStoredMessage
import com.embabel.chat.store.model.StoredSession
import com.embabel.chat.store.model.StoredSessionQueryDsl
import com.embabel.chat.MessageRole
import com.embabel.chat.store.model.StoredUser
import com.embabel.chat.store.model.StoredUserProperties
import com.embabel.chat.store.model.UserRef
import com.embabel.chat.store.model.deleteAll
import com.embabel.chat.store.model.loadAll
import com.embabel.chat.store.model.message
import com.embabel.chat.store.model.owner
import com.embabel.chat.store.model.patch
import com.embabel.chat.store.model.session
import com.embabel.chat.store.util.UUIDv7
import org.drivine.manager.CascadeType
import org.drivine.manager.PersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.manager.delete
import org.drivine.manager.load
import org.drivine.manager.update
import org.drivine.schema.EnsureResult
import org.drivine.schema.VectorIndexSpec
import org.drivine.query.dsl.OrderBuilder
import org.drivine.query.dsl.OrderSpec
import org.drivine.query.dsl.WhereBuilder
import org.drivine.query.dsl.anyOf
import org.drivine.query.dsl.none
import org.drivine.query.dsl.query
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.util.Optional

/** Registers a typed order built outside the block to disambiguate Drivine's binary `asc`/`desc` overloads. */
context(builder: OrderBuilder<*>)
private fun registerOrder(order: OrderSpec) {
    builder(order)
}

/**
 * The conditions every owner listing and count shares, so a count always matches its list.
 *
 * A filter for the default kind also takes a session with no kind stored, which is what such a
 * session reads as, whether or not [ChatSessionRepository.backfillSessionKinds] has run.
 */
context(builder: WhereBuilder<T>)
private fun <T : Any> ownedAndFiltered(
    userId: String,
    filter: SessionFilter,
    owner: StoredUserProperties,
    session: SessionDataProperties,
    partOf: SessionRefProperties,
) {
    owner.id eq userId
    if (!filter.includeParts) {
        partOf.none { }
    }
    filter.kind?.let { kind ->
        if (kind == SessionData.DEFAULT_KIND) {
            anyOf { session.kind eq kind; session.kind.isNull() }
        } else {
            session.kind eq kind
        }
    }
}

/**
 * Drivine-based implementation of ChatSessionRepository.
 *
 * Uses StatelessGraphObjectManager with reified type extensions and generated query DSL
 * for type-safe graph operations.
 *
 * [SessionData] and [MessageData] carry a `@NodeStamp`, so a save of a loaded session or message
 * is refused with `StaleObjectException` when the node's properties changed after the load.
 *
 * Every read and write of the graph here goes through the object manager, so that it runs on a
 * store that does not speak Cypher, such as Oracle, as it does on one that does. A statement
 * written by hand would be Cypher on one and SQL on the other, and would have to mark the stamp
 * of each node it changes itself. [persistenceManager] is here for the vector index alone.
 */
open class ChatSessionRepositoryImpl(
    private val graphObjectManager: StatelessGraphObjectManager,
    private val persistenceManager: PersistenceManager,
    private val eventPublisher: ApplicationEventPublisher? = null,
    private val clock: Clock = Clock.systemUTC(),
) : ChatSessionRepository {

    private val logger = LoggerFactory.getLogger(ChatSessionRepositoryImpl::class.java)

    /**
     * NOT `@Transactional`, deliberately.
     *
     * Neo4j will not take schema work and data work in one transaction: the DDL runs on its own
     * session and waits on the schema locks an open data transaction holds, while that transaction
     * waits to commit. Doing exactly this inside a transactional method deadlocked dice's
     * equivalent — the request never returned and the index was left dropped (embabel/dice#117).
     * So the DDL sits either side of the rewrite.
     *
     * Drop before rewriting rather than remake after: an index left standing through the run
     * spends it describing a width none of the rewritten vectors have. The remake is unconditional
     * once dropped — it runs whether the rewrite succeeded, stopped short, or threw — so no outcome
     * leaves message search without an index.
     *
     * @throws MessageReembedIncompleteException after the index is restored, when some messages
     * could not be embedded; everything else was written
     */
    override fun reembedMessages(
        modelName: String,
        spec: VectorIndexSpec,
        embed: (List<String>) -> List<List<Double>>,
    ): MessageReembedReport {
        // `ensure` is non-destructive and reports Drift against an index of a different shape, so
        // it asks "does the stored index still describe what this model produces?" as well as
        // creating one when absent. Wider or narrower is the same question.
        val shapeChanged = persistenceManager.indexes.ensure(spec) is EnsureResult.Drift
        if (shapeChanged) {
            logger.info("Message embedding shape changed; dropping {} and remaking it after the re-embed", spec.effectiveName)
            persistenceManager.indexes.drop(spec)
        }
        val outcome = runCatching { rewriteMessageEmbeddings(modelName, embed) }
        val failure = outcome.exceptionOrNull()?.let { e ->
            if (e is MessageReembedIncompleteException) e.withIndexRecreated(shapeChanged) else e
        }
        if (shapeChanged) restoreIndex(spec, failure)
        if (failure != null) {
            logger.warn("reembedMessages incomplete: model={} indexRecreated={}: {}", modelName, shapeChanged, failure.message)
            throw failure
        }
        val rewritten = outcome.getOrThrow()
        logger.info("reembedMessages done: messages={} model={} indexRecreated={}", rewritten, modelName, shapeChanged)
        return MessageReembedReport(messages = rewritten, indexRecreated = shapeChanged)
    }

    /**
     * Remake the message index. A failure here while the rewrite already failed is attached to
     * that failure rather than replacing it; alone, it is thrown.
     */
    private fun restoreIndex(spec: VectorIndexSpec, pending: Throwable?) {
        try {
            persistenceManager.indexes.ensure(spec)
        } catch (e: Exception) {
            logger.error("Could not remake message vector index {} after re-embed", spec.effectiveName, e)
            if (pending == null) throw e
            pending.addSuppressed(e)
        }
    }

    private fun MessageReembedIncompleteException.withIndexRecreated(indexRecreated: Boolean) =
        MessageReembedIncompleteException(
            failedMessageIds = failedMessageIds,
            notAttempted = notAttempted,
            report = report.copy(indexRecreated = indexRecreated),
            abandoned = abandoned,
            cause = cause,
        )

    /**
     * Rewrite every message vector not already made by [modelName], in pages; see
     * [MessageReembedRun] for how failed embed calls are isolated and when a run gives up.
     *
     * NOT `@Transactional`. It carried the annotation once, but [reembedMessages] calls it on
     * `this`, so the proxy never saw the call and it never applied. It is removed rather than made
     * to work: one transaction around the whole rewrite would roll back every page before a failure
     * and hold a busy history's writes open at once, and each page committing on its own is what
     * lets a rerun resume where a failed one stopped.
     *
     * @throws MessageReembedIncompleteException when any message was left pending
     */
    protected open fun rewriteMessageEmbeddings(
        modelName: String,
        embed: (List<String>) -> List<List<Double>>,
    ): Int = MessageReembedRun(graphObjectManager, modelName, embed, REEMBED_PAGE_SIZE).execute()

    @Transactional
    override fun createSession(sessionId: String, owner: StoredUser, title: String?): StoredSession =
        createSession(sessionId, owner, title, SessionWrite.DEFAULT)

    @Transactional
    override fun createSession(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        session: SessionWrite,
    ): StoredSession {
        logger.debug("Creating {} session {} for owner {}", session.kind, sessionId, owner.id)
        return newSession(sessionId, owner, title, emptyList(), session)
    }

    @Transactional
    override fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        messageData: MessageData,
        messageAuthor: StoredUser?,
        messageRecipient: StoredUser?
    ): StoredSession = createSessionWithMessage(
        sessionId, owner, title, MessageWrite(messageData, messageAuthor, listOfNotNull(messageRecipient)),
    )

    @Transactional
    override fun createSessionWithMessageAndAssets(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        messageData: MessageData,
        messageAuthor: StoredUser?,
        messageRecipient: StoredUser?,
        assets: List<AssetData>,
    ): StoredSession = createSessionWithMessage(
        sessionId, owner, title, MessageWrite(messageData, messageAuthor, listOfNotNull(messageRecipient), assets = assets),
    )

    @Transactional
    override fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        write: MessageWrite,
    ): StoredSession = createSessionWithMessage(sessionId, owner, title, write, SessionWrite.DEFAULT)

    @Transactional
    override fun createSessionWithMessage(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        write: MessageWrite,
        session: SessionWrite,
    ): StoredSession {
        logger.debug("Creating {} session {} with initial message for owner {}", session.kind, sessionId, owner.id)

        val message = SimpleStoredMessage(
            message = write.messageData,
            author = write.author,
            recipients = write.distinctRecipients,
            attachments = write.attachments,
            assets = write.assets,
            dataAttachments = write.dataAttachments,
        )
        return newSession(sessionId, owner, title, listOf(message), session)
    }

    @Transactional(readOnly = true)
    override fun findPart(partOf: String, withUserId: String): Optional<StoredSession> {
        val earliestFirst = StoredSessionQueryDsl.INSTANCE.session.sessionId.ascending()
        return Optional.ofNullable(
            graphObjectManager.loadAll<StoredSession> {
                where {
                    query.partOf.sessionId eq partOf
                    query.heldWith.id eq withUserId
                }
                orderBy { registerOrder(earliestFirst) }
                limit(1)
            }.firstOrNull()
        )
    }

    @Transactional(readOnly = true)
    override fun listParts(sessionId: String): List<SessionSummary> {
        val orders = sessionSummaryOrders(SessionOrder.CREATED)
        return graphObjectManager.loadAll<SessionSummary> {
            where { query.partOf.sessionId eq sessionId }
            orderBy { orders.forEach { registerOrder(it) } }
        }
    }

    /**
     * Looks again after a create, so a caller that raced another and lost gets the earliest session,
     * the one every later lookup returns, rather than writing into its own. The race is narrowed, not
     * closed: a create the other caller has not yet committed is not seen.
     */
    @Transactional
    override fun findOrCreatePart(partOf: String, heldWith: StoredUser, kind: String, title: String?): StoredSession =
        findPart(partOf, heldWith.id).orElseGet {
            val parent = graphObjectManager.load<SessionSummary>(partOf)
                ?: throw IllegalArgumentException("Session not found: $partOf")
            val created = createSession(UUIDv7.generateString(), parent.owner, title, SessionWrite(kind, partOf, heldWith))
            findPart(partOf, heldWith.id).orElse(created)
        }

    /**
     * Not `@Transactional`: each page is patched in a transaction of its own, so a store of any
     * size is written without one transaction holding every session, and a run that stops resumes
     * where it left off.
     */
    override fun backfillSessionKinds(): Int {
        var written = 0
        var previous = emptySet<String>()
        while (true) {
            // A session with no kind still hydrates as the default kind, which the patch then writes.
            val page = graphObjectManager.loadAll<SessionData> {
                where { query.kind.isNull() }
                limit(BACKFILL_PAGE_SIZE)
            }
            if (page.isEmpty()) return written
            check(page.none { it.sessionId in previous }) {
                "Sessions were written a kind and still read as having none; stopping rather than looping"
            }
            graphObjectManager.patchAll(page, only = setOf(SessionData::kind))
            written += page.size
            previous = page.mapTo(HashSet()) { it.sessionId }
            logger.info("Wrote the default kind onto {} sessions stored before kinds existed", written)
        }
    }

    /**
     * Saves a new session. A session that is part of another is checked first: the other must
     * exist, must be top-level, and must be owned by [owner].
     */
    private fun newSession(
        sessionId: String,
        owner: StoredUser,
        title: String?,
        messages: List<SimpleStoredMessage>,
        write: SessionWrite,
    ): StoredSession {
        write.partOf?.let { requirePartOf(sessionId, owner, it) }
        val now = clock.instant()
        val session = StoredSession(
            session = SessionData(
                sessionId = sessionId,
                title = title,
                createdAt = now,
                lastActivityAt = now,
                kind = write.kind,
            ),
            owner = owner,
            messages = messages,
            partOf = write.partOf?.let(::SessionRef),
            heldWith = write.heldWith,
        )

        return graphObjectManager.save(session).also {
            eventPublisher?.publishEvent(SessionCreatedEvent(it))
        }
    }

    /**
     * One level, so a listing of top-level sessions is a session list, and a delete reaches every
     * part: [DeletableSession] cascades one level deep and refuses a deeper one.
     */
    private fun requirePartOf(sessionId: String, owner: StoredUser, partOf: String) {
        require(partOf != sessionId) { "Session $sessionId cannot be part of itself" }
        val parent = graphObjectManager.load<SessionSummary>(partOf)
            ?: throw IllegalArgumentException("Session not found: $partOf")
        parent.partOf?.let { grandparent ->
            throw IllegalArgumentException(
                "Session $partOf is itself part of ${grandparent.sessionId}: a session can be part of a top-level session only"
            )
        }
        require(parent.owner.id == owner.id) {
            "Session $partOf is owned by ${parent.owner.id}: a session part of it must be owned by the same user, not ${owner.id}"
        }
    }

    @Transactional(readOnly = true)
    override fun findBySessionId(sessionId: String): Optional<StoredSession> {
        return Optional.ofNullable(
            graphObjectManager.load<StoredSession>(sessionId)
        )
    }

    @Transactional(readOnly = true)
    override fun listSessionsForUser(userId: String, order: SessionOrder): List<StoredSession> =
        listSessionsForUser(userId, order, SessionFilter.TOP_LEVEL)

    @Transactional(readOnly = true)
    override fun listSessionsForUser(userId: String, order: SessionOrder, filter: SessionFilter): List<StoredSession> {
        val orders = storedSessionOrders(order)
        return graphObjectManager.loadAll<StoredSession> {
            where {
                ownedAndFiltered(userId, filter, owner, session, query.partOf)
            }
            orderBy {
                orders.forEach { registerOrder(it) }
            }
        }
    }

    @Transactional(readOnly = true)
    override fun listSessionsForUser(userId: String, page: SessionPageRequest): SessionPage<StoredSession> {
        val orders = storedSessionOrders(page.order)
        val cursor = page.cursor?.let { SessionCursorCodec.decode(it, page.order) }
        return loadSessionPage(page, loader = {
            graphObjectManager.loadAll<StoredSession> {
                where { ownedAndFiltered(userId, page.filter, owner, session, query.partOf) }
                orderBy { orders.forEach { registerOrder(it) } }
                when (cursor) {
                    null -> Unit
                    is SessionCursor.Created -> seek {
                        query.session.sessionId after cursor.sessionId
                    }

                    is SessionCursor.LastActivity -> seek {
                        query.session.lastActivityAt after cursor.lastActivityAt
                        query.session.sessionId after cursor.sessionId
                    }
                }
                limit(page.pageSize + 1)
            }
        }, sessionData = { it.session })
    }

    @Transactional(readOnly = true)
    override fun listSessionSummariesForUser(userId: String, order: SessionOrder): List<SessionSummary> =
        listSessionSummariesForUser(userId, order, SessionFilter.TOP_LEVEL)

    @Transactional(readOnly = true)
    override fun listSessionSummariesForUser(
        userId: String,
        order: SessionOrder,
        filter: SessionFilter,
    ): List<SessionSummary> {
        val orders = sessionSummaryOrders(order)
        // SessionSummary folds the message count into the query (via @Count), so this
        // returns one flat row per session — no message bodies cross the wire.
        return graphObjectManager.loadAll<SessionSummary> {
            where {
                ownedAndFiltered(userId, filter, owner, session, query.partOf)
            }
            orderBy {
                orders.forEach { registerOrder(it) }
            }
        }
    }

    @Transactional(readOnly = true)
    override fun listSessionSummariesForUser(
        userId: String,
        page: SessionPageRequest,
    ): SessionPage<SessionSummary> {
        val orders = sessionSummaryOrders(page.order)
        val cursor = page.cursor?.let { SessionCursorCodec.decode(it, page.order) }
        return loadSessionPage(page, loader = {
            graphObjectManager.loadAll<SessionSummary> {
                where { ownedAndFiltered(userId, page.filter, owner, session, query.partOf) }
                orderBy { orders.forEach { registerOrder(it) } }
                when (cursor) {
                    null -> Unit
                    is SessionCursor.Created -> seek {
                        query.session.sessionId after cursor.sessionId
                    }

                    is SessionCursor.LastActivity -> seek {
                        query.session.lastActivityAt after cursor.lastActivityAt
                        query.session.sessionId after cursor.sessionId
                    }
                }
                limit(page.pageSize + 1)
            }
        }, sessionData = { it.session })
    }

    /**
     * Sort keys for [StoredSession] in the requested order. [SessionOrder.CREATED] needs no
     * tie-breaker: the session ID is unique, so it is already a total order.
     */
    private fun storedSessionOrders(order: SessionOrder): List<OrderSpec> {
        val session = StoredSessionQueryDsl.INSTANCE.session
        return when (order) {
            SessionOrder.CREATED -> listOf(session.sessionId.descending())
            SessionOrder.LAST_ACTIVITY -> listOf(session.lastActivityAt.descending(), session.sessionId.descending())
        }
    }

    /** Sort keys for [SessionSummary]; see [storedSessionOrders]. */
    private fun sessionSummaryOrders(order: SessionOrder): List<OrderSpec> {
        val session = SessionSummaryQueryDsl.INSTANCE.session
        return when (order) {
            SessionOrder.CREATED -> listOf(session.sessionId.descending())
            SessionOrder.LAST_ACTIVITY -> listOf(session.lastActivityAt.descending(), session.sessionId.descending())
        }
    }

    @Transactional(readOnly = true)
    override fun countSessionsForUser(userId: String): Long =
        countSessionsForUser(userId, SessionFilter.TOP_LEVEL)

    @Transactional(readOnly = true)
    override fun countSessionsForUser(userId: String, filter: SessionFilter): Long {
        return graphObjectManager.count(StoredSession::class.java, StoredSessionQueryDsl.INSTANCE) {
            where {
                ownedAndFiltered(userId, filter, owner, session, query.partOf)
            }
        }
    }

    /**
     * Updates the session node alone, and not the [StoredSession] view: a title change has no use
     * for the session's messages, and loading the view would fetch every one of them with its
     * embedding vector.
     */
    @Transactional
    override fun updateSessionTitle(sessionId: String, title: String) {
        graphObjectManager.update<SessionData>(sessionId) { it.copy(title = title) }
            ?: throw IllegalArgumentException("Session not found: $sessionId")
    }

    /**
     * With an [eventPublisher], reads first what the cascade will take that names content outside
     * the graph, and publishes it in a [SessionDeletedEvent] once the delete has committed. Without
     * one, the delete is all there is.
     */
    @Transactional
    override fun deleteSession(sessionId: String) {
        // Read before the delete: once the cascade has run, nothing names the content any more. One
        // query, rooted on the session, that walks the messages without loading them.
        val media = eventPublisher?.let { graphObjectManager.load<DeletableSessionMedia>(sessionId) }
        // Cascade through DeletableSession so the session, its messages, and the sessions
        // that are part of it with theirs, are hard-deleted. The view declares only
        // HAS_MESSAGE and PART_OF, so the cascade cannot reach the owner, the WITH user or
        // message authors/recipients — DETACH DELETE drops those edges while leaving every
        // :User intact.
        graphObjectManager.delete<DeletableSession>(sessionId, CascadeType.DELETE_ALL)
        media?.let { publishAfterCommit(it.toDeletedEvent()) }
    }

    @Transactional(readOnly = true)
    override fun findAsset(storedAssetId: String): AssetInSession? =
        graphObjectManager.load<AssetInSession>(storedAssetId)

    @Transactional(readOnly = true)
    override fun findAttachment(attachmentId: String): AttachmentInSession? =
        graphObjectManager.load<AttachmentInSession>(attachmentId)

    @Transactional(readOnly = true)
    override fun assets(sessionId: String): List<AssetData> =
        graphObjectManager.load<SessionMedia>(sessionId)?.assets ?: emptyList()

    @Transactional(readOnly = true)
    override fun attachments(sessionId: String): List<AttachmentData> =
        graphObjectManager.load<SessionMedia>(sessionId)?.attachments ?: emptyList()

    /**
     * Publish [event] once the transaction this runs in commits, so a delete that is rolled back
     * announces nothing; straight away when there is no transaction. The delete has been made by
     * then, so a listener that throws is logged, not passed on to the caller as a failed delete.
     */
    private fun publishAfterCommit(event: SessionDeletedEvent) {
        val publisher = eventPublisher ?: return
        val publish = {
            try {
                publisher.publishEvent(event)
            } catch (e: RuntimeException) {
                logger.error("A listener failed on the deletion of session {}; the session stays deleted", event.sessionId, e)
            }
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = publish()
            })
        } else {
            publish()
        }
    }

    private fun DeletableSessionMedia.toDeletedEvent() = SessionDeletedEvent(
        sessionId = session.sessionId,
        assets = assets + partAssets,
        attachments = attachments + partAttachments,
        partSessionIds = parts.map { it.sessionId },
    )

    @Transactional
    override fun addMessage(
        sessionId: String,
        messageData: MessageData,
        author: StoredUser?,
        recipient: StoredUser?,
        attachments: List<AttachmentData>
    ): StoredSession = addMessage(sessionId, MessageWrite(messageData, author, listOfNotNull(recipient), attachments))

    @Transactional
    override fun addMessageWithAssets(
        sessionId: String,
        messageData: MessageData,
        author: StoredUser?,
        recipient: StoredUser?,
        attachments: List<AttachmentData>,
        assets: List<AssetData>,
    ): StoredSession = addMessage(sessionId, MessageWrite(messageData, author, listOfNotNull(recipient), attachments, assets))

    @Transactional
    override fun addMessage(sessionId: String, write: MessageWrite): StoredSession {
        val messageData = write.messageData
        logger.debug(
            "Adding message {} to session {} ({} recipients, {} attachments, {} assets, {} data attachments)",
            messageData.messageId, sessionId, write.recipients.size, write.attachments.size,
            write.assets.size, write.dataAttachments.size,
        )

        // Verify the session exists and advance its activity in one update — MERGE on SessionRef
        // would silently create a bare node. Both are writes in this transaction, so a failure
        // below rolls the timestamp back along with the message.
        if (!touchSession(sessionId, clock.instant())) {
            throw IllegalArgumentException("Session not found: $sessionId")
        }

        val newMessage = NewMessageInSession(
            session = SessionRef(sessionId = sessionId),
            message = AttributedMessage(
                message = messageData,
                author = write.author?.let { UserRef(it.id) },
                recipients = write.distinctRecipients.map { UserRef(it.id) },
                attachments = write.attachments,
                assets = write.assets,
                dataAttachments = write.dataAttachments,
            )
        )
        graphObjectManager.save(newMessage)

        return findBySessionId(sessionId).orElseThrow {
            IllegalStateException("Session not found after adding message: $sessionId")
        }
    }

    @Transactional(readOnly = true)
    override fun getMessages(sessionId: String): List<SimpleStoredMessage> {
        // Messages are returned in chronological order via @SortedBy on StoredSession.messages
        return findBySessionId(sessionId).orElse(null)?.messages ?: emptyList()
    }

    @Transactional(readOnly = true)
    override fun getParticipants(sessionId: String): List<StoredUser> {
        // SessionParticipants uses @GraphPath (HAS_MESSAGE -> AUTHORED_BY) to map the
        // distinct authors directly, without materialising the message nodes.
        return graphObjectManager.load<SessionParticipants>(sessionId)?.participants ?: emptyList()
    }

    @Transactional
    override fun updateMessageNarration(sessionId: String, messageId: String, narration: String): Boolean {
        // The message alone, and of it the narration alone, in one statement. A message of another
        // session does not meet the predicate, and is not written.
        val result = graphObjectManager.patch<MessageInSession>(messageId) {
            fields { message.narration setTo narration }
            where { session.sessionId eq sessionId }
        }
        if (!result.applied) {
            logger.warn("Cannot update narration: message {} not found in session {}", messageId, sessionId)
            return false
        }
        logger.debug("Updated narration for message {} in session {}", messageId, sessionId)
        return true
    }

    @Deprecated(
        "Guesses which message to narrate; use the messageId-keyed overload",
        ReplaceWith("updateMessageNarration(conversationId, messageId, narration)"),
    )
    @Transactional
    override fun updateMessageNarration(conversationId: String, narration: String) {
        // Client-side filtering required: the DSL WHERE clause filters which sessions match,
        // but still loads all messages within each matched session.
        val session = findBySessionId(conversationId).orElse(null)
        if (session == null) {
            logger.warn("Cannot update narration: session not found for {}", conversationId)
            return
        }
        val latestAssistant = session.messages
            .filter { it.role == MessageRole.ASSISTANT && it.narration == null }
            .maxByOrNull { it.message.createdAt }
        if (latestAssistant == null) {
            logger.debug("No un-narrated assistant message found in session {}", conversationId)
            return
        }
        // The message node alone, and of it the narration alone: the author, the recipient and the
        // attachments are not written. The message carries the stamp it was loaded with, so the
        // save is checked.
        graphObjectManager.save(
            latestAssistant.message.copy(narration = narration),
            only = setOf(MessageData::narration),
        )
        logger.debug("Updated narration for message {} in session {}", latestAssistant.messageId, conversationId)
    }

    @Transactional
    override fun deleteAll() {
        graphObjectManager.deleteAll<StoredSession> { }
    }

    /**
     * Advance the session's activity timestamp, returning whether the session exists.
     *
     * The timestamp only ever moves forward, so clock skew between application instances can
     * leave the ordering slightly stale but can never move a session backwards — which would
     * otherwise let a keyset walk skip or repeat it.
     *
     * One statement, and the store compares: of two writers to one session, the later is compared
     * with what the earlier left. A session from before `lastActivityAt` was stored has none, and
     * is given this one.
     */
    private fun touchSession(sessionId: String, activityAt: Instant): Boolean =
        graphObjectManager.patch<SessionData>(sessionId) {
            fields { query.lastActivityAt setTo activityAt }
            where { anyOf { query.lastActivityAt.isNull(); query.lastActivityAt lt activityAt } }
        }.found

    private fun <T> loadSessionPage(
        page: SessionPageRequest,
        loader: () -> List<T>,
        sessionData: (T) -> SessionData,
    ): SessionPage<T> {
        val loaded = loader()
        val items = loaded.take(page.pageSize)
        val nextCursor = if (loaded.size > page.pageSize) {
            items.lastOrNull()?.let(sessionData)?.let {
                SessionCursorCodec.encode(SessionPaging.cursorFor(page.order, it))
            }
        } else null
        return SessionPage(items, nextCursor)
    }

    private companion object {
        /**
         * Messages per embedding call and per write batch.
         *
         * One page is held in memory and sent as one request, so this bounds both. 200 matches
         * what DrivineStore uses for chunks; nothing here is tuned to a measurement.
         */
        const val REEMBED_PAGE_SIZE = 200

        /** Sessions per backfill page: each is one load and one patch, in a transaction of its own. */
        const val BACKFILL_PAGE_SIZE = 500
    }

}
