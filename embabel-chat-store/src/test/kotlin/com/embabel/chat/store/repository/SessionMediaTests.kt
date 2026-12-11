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

import com.embabel.chat.MessageRole
import com.embabel.chat.store.event.SessionDeletedEvent
import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.model.MessageData
import com.embabel.chat.store.model.TestSessionUser
import com.embabel.chat.store.util.UUIDv7
import org.drivine.manager.PersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A session's assets and attachments: found by ID with the session and owner that hold them, listed
 * by session, and announced when the session is deleted (embabel/embabel-chat-store#60, #61), on
 * every store the repository runs on.
 *
 * Not rolled back: a [SessionDeletedEvent] is published when the delete commits, so these tests
 * commit. Every ID is new, so tests on a shared store do not meet.
 */
abstract class SessionMediaTests {

    @Autowired
    protected lateinit var chatSessionRepository: ChatSessionRepository

    @Autowired
    protected lateinit var graphObjectManager: StatelessGraphObjectManager

    @Autowired
    protected lateinit var persistenceManager: PersistenceManager

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    /** Leaves the store as the test needs it before each test. */
    protected open fun prepare() {}

    private lateinit var owner: TestSessionUser
    private lateinit var agent: TestSessionUser

    /** What a repository given a publisher published, in order. */
    private val published = CopyOnWriteArrayList<Any>()

    /** A repository that publishes to [published]: the configured one has no publisher. */
    private val publishing by lazy {
        ChatSessionRepositoryImpl(graphObjectManager, persistenceManager, ApplicationEventPublisher { published.add(it) })
    }

    private val transactions by lazy { TransactionTemplate(transactionManager) }

    @BeforeEach
    fun setUpUsers() {
        prepare()
        published.clear()
        owner = TestSessionUser(UUID.randomUUID().toString(), "Owner")
        agent = TestSessionUser(UUID.randomUUID().toString(), "Agent")
        graphObjectManager.save(owner)
        graphObjectManager.save(agent)
    }

    @Test
    fun `an asset is found by its ID with its message, session and owner`() {
        val sessionId = UUIDv7.generateString()
        val reply = message(MessageRole.ASSISTANT)
        val picture = asset(reply, "picture")
        chatSessionRepository.createSessionWithMessage(sessionId, owner, "Pictures", MessageWrite(reply, author = agent, assets = listOf(picture)))

        val found = checkNotNull(chatSessionRepository.findAsset(picture.storedAssetId))

        assertEquals(picture.storedAssetId, found.asset.storedAssetId)
        assertEquals(picture.storageUri, found.asset.storageUri)
        assertEquals(reply.messageId, found.messageId)
        assertEquals(sessionId, found.sessionId)
        assertEquals(owner.id, found.ownerId, "the session's owner, not the message's author")
        assertNull(chatSessionRepository.findAsset("no-such-asset"))
    }

    @Test
    fun `an attachment is found by its ID with its message, session and owner`() {
        val sessionId = UUIDv7.generateString()
        chatSessionRepository.createSession(sessionId, owner, "Uploads")
        val upload = message(MessageRole.USER)
        val file = attachment("notes.txt")
        chatSessionRepository.addMessage(sessionId, MessageWrite(upload, author = owner, attachments = listOf(file)))

        val found = checkNotNull(chatSessionRepository.findAttachment(file.attachmentId))

        assertEquals(file.attachmentId, found.attachment.attachmentId)
        assertEquals(file.storageUri, found.attachment.storageUri)
        assertEquals(upload.messageId, found.messageId)
        assertEquals(sessionId, found.sessionId)
        assertEquals(owner.id, found.ownerId)
        assertNull(chatSessionRepository.findAttachment(UUIDv7.generateString()))
    }

    @Test
    fun `an asset or attachment that no session holds is not found`() {
        val stray = asset(message(MessageRole.ASSISTANT), "stray")
        val strayFile = attachment("stray.txt")
        graphObjectManager.save(stray)
        graphObjectManager.save(strayFile)

        assertNull(chatSessionRepository.findAsset(stray.storedAssetId))
        assertNull(chatSessionRepository.findAttachment(strayFile.attachmentId))
    }

    @Test
    fun `media of a session that is part of another names that session, and the owner they share`() {
        val thread = UUIDv7.generateString()
        chatSessionRepository.createSession(thread, owner, "Thread", SessionWrite(kind = "thread"))
        val side = chatSessionRepository.findOrCreatePart(thread, agent).session.sessionId
        val reply = message(MessageRole.ASSISTANT)
        val picture = asset(reply, "side-picture")
        val file = attachment("side.txt")
        chatSessionRepository.addMessage(side, MessageWrite(reply, author = agent, attachments = listOf(file), assets = listOf(picture)))

        val asset = chatSessionRepository.findAsset(picture.storedAssetId)!!
        val attachment = chatSessionRepository.findAttachment(file.attachmentId)!!

        assertEquals(side, asset.sessionId)
        assertEquals(side, attachment.sessionId)
        assertEquals(owner.id, asset.ownerId)
        assertEquals(owner.id, attachment.ownerId)
        assertTrue(chatSessionRepository.assets(thread).isEmpty(), "a session's list leaves out its parts")
        assertEquals(listOf(picture.storedAssetId), chatSessionRepository.assets(side).map { it.storedAssetId })
    }

    @Test
    fun `a session's assets and attachments are listed in message order, not the order they were added`() {
        val sessionId = UUIDv7.generateString()
        chatSessionRepository.createSession(sessionId, owner, "Ordered")
        val first = message(MessageRole.USER)
        val second = message(MessageRole.ASSISTANT)
        val third = message(MessageRole.ASSISTANT)
        val firstFile = attachment("first.txt")
        val secondFile = attachment("second.txt")
        val secondPicture = asset(second, "second")
        val thirdPictures = listOf(asset(third, "third-a"), asset(third, "third-b"))
        // Added out of order: the list follows the messages' IDs.
        chatSessionRepository.addMessage(sessionId, MessageWrite(third, author = agent, assets = thirdPictures))
        chatSessionRepository.addMessage(sessionId, MessageWrite(first, author = owner, attachments = listOf(firstFile)))
        chatSessionRepository.addMessage(sessionId, MessageWrite(second, author = agent, attachments = listOf(secondFile), assets = listOf(secondPicture)))
        val other = UUIDv7.generateString()
        val elsewhere = message(MessageRole.ASSISTANT)
        chatSessionRepository.createSessionWithMessage(other, owner, "Other", MessageWrite(elsewhere, assets = listOf(asset(elsewhere, "elsewhere"))))

        val assets = chatSessionRepository.assets(sessionId).map { it.storedAssetId }
        assertEquals(3, assets.size)
        assertEquals(secondPicture.storedAssetId, assets.first())
        assertEquals(thirdPictures.map { it.storedAssetId }.toSet(), assets.drop(1).toSet(), "several on one message come in no set order")
        assertEquals(listOf(firstFile.attachmentId, secondFile.attachmentId), chatSessionRepository.attachments(sessionId).map { it.attachmentId })
        assertTrue(chatSessionRepository.assets("no-such-session").isEmpty())
        assertTrue(chatSessionRepository.attachments("no-such-session").isEmpty())
    }

    @Test
    fun `a session without media lists none`() {
        val sessionId = UUIDv7.generateString()
        chatSessionRepository.createSessionWithMessage(sessionId, owner, "Plain", MessageWrite(message(MessageRole.USER), author = owner))

        assertTrue(chatSessionRepository.assets(sessionId).isEmpty())
        assertTrue(chatSessionRepository.attachments(sessionId).isEmpty())
    }

    @Test
    fun `deleting a session publishes its media and that of its parts once the delete commits`() {
        val thread = UUIDv7.generateString()
        val question = message(MessageRole.USER)
        val upload = attachment("question.png")
        chatSessionRepository.createSessionWithMessage(
            thread, owner, "Thread", MessageWrite(question, author = owner, attachments = listOf(upload)), SessionWrite(kind = "thread"),
        )
        val answer = message(MessageRole.ASSISTANT)
        val drawn = asset(answer, "drawn")
        chatSessionRepository.addMessage(thread, MessageWrite(answer, author = agent, assets = listOf(drawn)))
        val side = chatSessionRepository.findOrCreatePart(thread, agent).session.sessionId
        val sideAnswer = message(MessageRole.ASSISTANT)
        val sideDrawn = asset(sideAnswer, "side-drawn")
        val sideFile = attachment("side.csv")
        chatSessionRepository.addMessage(side, MessageWrite(sideAnswer, author = agent, attachments = listOf(sideFile), assets = listOf(sideDrawn)))

        transactions.executeWithoutResult {
            publishing.deleteSession(thread)
            assertTrue(published.isEmpty(), "nothing is published before the delete commits")
        }

        val event = published.single() as SessionDeletedEvent
        assertEquals(thread, event.sessionId)
        assertEquals(listOf(side), event.partSessionIds)
        assertEquals(listOf(drawn.storedAssetId, sideDrawn.storedAssetId), event.assets.map { it.storedAssetId })
        assertEquals(listOf(drawn.storageUri, sideDrawn.storageUri), event.assets.map { it.storageUri })
        assertEquals(listOf(upload.attachmentId, sideFile.attachmentId), event.attachments.map { it.attachmentId })
        assertEquals(listOf(upload.storageUri, sideFile.storageUri), event.attachments.map { it.storageUri })
        assertNull(chatSessionRepository.findAsset(drawn.storedAssetId), "the metadata went with the session")
        assertNull(chatSessionRepository.findAttachment(sideFile.attachmentId))
        assertFalse(chatSessionRepository.findBySessionId(side).isPresent)
    }

    @Test
    fun `a delete that is rolled back publishes nothing and deletes nothing`() {
        val sessionId = UUIDv7.generateString()
        val reply = message(MessageRole.ASSISTANT)
        val picture = asset(reply, "kept")
        chatSessionRepository.createSessionWithMessage(sessionId, owner, "Kept", MessageWrite(reply, assets = listOf(picture)))

        transactions.executeWithoutResult { status ->
            publishing.deleteSession(sessionId)
            status.setRollbackOnly()
        }

        assertTrue(published.isEmpty())
        assertTrue(chatSessionRepository.findBySessionId(sessionId).isPresent)
        assertEquals(sessionId, chatSessionRepository.findAsset(picture.storedAssetId)?.sessionId)
    }

    @Test
    fun `a delete outside a transaction publishes straight away`() {
        val sessionId = UUIDv7.generateString()
        val reply = message(MessageRole.ASSISTANT)
        val picture = asset(reply, "now")
        chatSessionRepository.createSessionWithMessage(sessionId, owner, "Now", MessageWrite(reply, assets = listOf(picture)))

        publishing.deleteSession(sessionId)

        val event = published.single() as SessionDeletedEvent
        assertEquals(listOf(picture.storedAssetId), event.assets.map { it.storedAssetId })
        assertTrue(event.attachments.isEmpty())
        assertTrue(event.partSessionIds.isEmpty())
        assertFalse(chatSessionRepository.findBySessionId(sessionId).isPresent)
    }

    @Test
    fun `deleting a session that does not exist publishes nothing`() {
        publishing.deleteSession(UUIDv7.generateString())

        assertTrue(published.isEmpty())
    }

    @Test
    fun `a listener that throws does not fail the delete, which stays committed`() {
        val sessionId = UUIDv7.generateString()
        chatSessionRepository.createSession(sessionId, owner, "Gone")
        val failing = ChatSessionRepositoryImpl(graphObjectManager, persistenceManager, ApplicationEventPublisher {
            throw IllegalStateException("listener failed")
        })

        transactions.executeWithoutResult { failing.deleteSession(sessionId) }

        assertFalse(chatSessionRepository.findBySessionId(sessionId).isPresent)
    }

    private fun message(role: MessageRole) =
        MessageData(UUIDv7.generateString(), role, "content", Instant.now())

    private fun asset(message: MessageData, name: String) = AssetData(
        storedAssetId = "${message.messageId}:$name",
        assetId = name,
        name = "$name.png",
        mimeType = "image/png",
        sizeBytes = 1024,
        contentHash = "a".repeat(64),
        storageUri = "asset://$name-${UUID.randomUUID()}",
        createdAt = Instant.now(),
    )

    private fun attachment(filename: String) = AttachmentData.of(
        filename = filename,
        mimeType = "text/plain",
        sizeBytes = 12,
        contentHash = "b".repeat(64),
        storageUri = "file://$filename-${UUID.randomUUID()}",
    )
}
