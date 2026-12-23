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
package com.embabel.chat.store.adapter

import com.embabel.chat.MessageRole
import com.embabel.chat.UserMessage
import com.embabel.chat.AssistantMessage
import com.embabel.chat.DurableAsset
import com.embabel.chat.SystemMessage
import com.embabel.chat.event.MessageEvent
import com.embabel.chat.event.MessageStatus
import com.embabel.chat.store.embedding.EmbeddingResult
import com.embabel.chat.store.embedding.MessageEmbedder
import com.embabel.chat.store.event.MessageEmbeddingFailedEvent
import com.embabel.chat.store.event.MessagePersistedEvent
import com.embabel.chat.store.event.SessionEventAwaiter
import com.embabel.chat.store.model.MessageData
import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.model.DataAttachmentData
import com.embabel.chat.store.model.SessionData
import com.embabel.chat.store.model.SimpleStoredMessage
import com.embabel.chat.store.model.StoredSession
import com.embabel.chat.store.model.StoredUser
import com.embabel.chat.store.repository.ChatSessionRepository
import com.embabel.chat.store.repository.MessageWrite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.context.ApplicationEventPublisher
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StoredConversationTest {

    private lateinit var repository: ChatSessionRepository
    private lateinit var eventPublisher: ApplicationEventPublisher
    private lateinit var sessionEventAwaiter: SessionEventAwaiter
    private lateinit var messageEmbedder: MessageEmbedder
    private lateinit var scope: CoroutineScope

    private val sessionId = "session-1"
    private val user = TestUser("user-1", "Alice")
    private val agent = TestUser("agent-1", "Bot")

    @BeforeEach
    fun setUp() {
        repository = mock()
        eventPublisher = mock()
        sessionEventAwaiter = mock()
        messageEmbedder = mock()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        whenever(sessionEventAwaiter.register(any())).thenReturn(CompletableDeferred())
        runBlocking { whenever(messageEmbedder.embed(any())).thenReturn(null) }
    }

    private fun createConversation(
        title: String? = null,
        titleGenerator: TitleGenerator? = null,
        embedder: MessageEmbedder = messageEmbedder,
    ) = StoredConversation(
        id = sessionId,
        repository = repository,
        sessionEventAwaiter = sessionEventAwaiter,
        messageEmbedder = embedder,
        eventPublisher = eventPublisher,
        user = user,
        agent = agent,
        title = title,
        titleGenerator = titleGenerator,
        scope = scope
    )

    private fun stubAddMessage(vararg messages: SimpleStoredMessage): StoredSession {
        val session = StoredSession(
            session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
            owner = user,
            messages = messages.toList()
        )
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenReturn(session)
        return session
    }

    // ==================== Reply ownership ====================

    @Test
    fun `a reply records the message it answers, while pending and once persisted`() {
        val release = CountDownLatch(1)
        val bothPersisted = CountDownLatch(2)
        val persisted = CopyOnWriteArrayList<SimpleStoredMessage>()
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer { call ->
            release.await(5, TimeUnit.SECONDS)
            persisted += SimpleStoredMessage(call.getArgument<MessageData>(1))
            bothPersisted.countDown()
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = persisted.toList(),
            )
        }
        whenever(repository.getMessages(sessionId)).thenAnswer { persisted.toList() }
        val conversation = createConversation(title = "Test")

        val question = conversation.addMessageWithId(UserMessage(content = "Q"))
        val reply = conversation.addMessageWithId(AssistantMessage(content = "A"), inReplyTo = question)

        val pending = conversation.entries
        assertEquals(mapOf(question to null, reply to question), pending.associate { it.messageId to it.inReplyTo })
        assertEquals(listOf("Q", "A"), pending.map { it.message.content })

        release.countDown()
        assertTrue(bothPersisted.await(5, TimeUnit.SECONDS))
        assertEquals(mapOf(question to null, reply to question), conversation.entries.associate { it.messageId to it.inReplyTo })
    }

    @Test
    fun `entries name each message's author, recipients and data attachments, while pending and once persisted`() {
        val triage = TestUser("agent-2", "Triage")
        val record = DataAttachmentData.of(type = "entity", title = "Customer Northwind", json = """{"id":"c-1"}""")
        val release = CountDownLatch(1)
        val persistedLatch = CountDownLatch(1)
        val persisted = CopyOnWriteArrayList<SimpleStoredMessage>()
        whenever(repository.addMessage(eq(sessionId), any<MessageWrite>())).thenAnswer { call ->
            release.await(5, TimeUnit.SECONDS)
            val write = call.getArgument<MessageWrite>(1)
            persisted += SimpleStoredMessage(
                write.messageData,
                author = write.author,
                recipients = write.recipients,
                dataAttachments = write.dataAttachments,
            )
            persistedLatch.countDown()
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = persisted.toList(),
            )
        }
        whenever(repository.getMessages(sessionId)).thenAnswer { persisted.toList() }
        val conversation = createConversation(title = "Test")

        conversation.addAttributedMessage(
            UserMessage(content = "@Bot @Triage look at this"),
            from = user,
            recipients = listOf(agent, triage),
            dataAttachments = listOf(record),
        )

        fun describe(entry: ConversationEntry) =
            Triple(entry.author?.id, entry.recipients.map { it.id }, entry.dataAttachments.map { it.dataAttachmentId })
        val expected = Triple(user.id, listOf(agent.id, triage.id), listOf(record.dataAttachmentId))
        assertEquals(expected, describe(conversation.entries.single()), "while pending")

        release.countDown()
        assertTrue(persistedLatch.await(5, TimeUnit.SECONDS))
        verify(repository, timeout(2000)).addMessage(eq(sessionId), any<MessageWrite>())
        assertEquals(expected, describe(conversation.entries.single()), "once persisted")
    }

    @Test
    fun `entries carry the files attached to a message of any role, while pending and once persisted`() {
        val upload = AttachmentData.of("invoice.pdf", "application/pdf", 1024, "hash-1", "world://files/invoice.pdf")
        val report = AttachmentData.of("report.csv", "text/csv", 64, "hash-2", "world://files/report.csv")
        val release = CountDownLatch(1)
        val bothPersisted = CountDownLatch(2)
        val persisted = CopyOnWriteArrayList<SimpleStoredMessage>()
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer { call ->
            release.await(5, TimeUnit.SECONDS)
            persisted += SimpleStoredMessage(call.getArgument<MessageData>(1), attachments = call.getArgument(4))
            bothPersisted.countDown()
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = persisted.toList(),
            )
        }
        whenever(repository.getMessages(sessionId)).thenAnswer { persisted.toList() }
        val conversation = createConversation(title = "Test")

        val question = conversation.addMessageWithId(UserMessage(content = "Check this"), listOf(upload))
        val reply = conversation.addMessageWithId(AssistantMessage(content = "Done"), listOf(report))

        val expected = mapOf(question to listOf(upload), reply to listOf(report))
        assertEquals(expected, conversation.entries.associate { it.messageId to it.attachments }, "while pending")

        release.countDown()
        assertTrue(bothPersisted.await(5, TimeUnit.SECONDS))
        assertEquals(expected, conversation.entries.associate { it.messageId to it.attachments }, "once persisted")
    }

    @Test
    fun `a message to several recipients names the first on its MessageEvents and all of them once persisted`() {
        val triage = TestUser("agent-2", "Triage")
        whenever(repository.addMessage(eq(sessionId), any<MessageWrite>())).thenReturn(
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = listOf(SimpleStoredMessage(MessageData("m-1", MessageRole.USER, "hi", Instant.now()))),
            )
        )
        val conversation = createConversation(title = "Test")

        val messageId = conversation.addAttributedMessage(
            UserMessage(content = "@Bot @Triage look"),
            from = user,
            recipients = listOf(agent, triage),
        )

        verify(eventPublisher, timeout(5000)).publishEvent(any<MessagePersistedEvent>())
        val events = argumentCaptor<Any>()
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture())
        val persisted = events.allValues.filterIsInstance<MessagePersistedEvent>().single()
        assertEquals(messageId, persisted.messageId)
        assertEquals(user.id, persisted.authorId)
        assertEquals(listOf(agent.id, triage.id), persisted.recipientIds)
        assertEquals(
            setOf(MessageStatus.ADDED to agent.id, MessageStatus.PERSISTED to agent.id),
            events.allValues.filterIsInstance<MessageEvent>().map { it.status to it.toUserId }.toSet(),
        )
    }

    @Test
    fun `a 1-1 message names its author and its one recipient once persisted`() {
        stubAddMessage(SimpleStoredMessage(MessageData("m-1", MessageRole.USER, "hi", Instant.now())))
        val conversation = createConversation(title = "Test")

        conversation.addMessage(UserMessage(content = "hi"))

        verify(eventPublisher, timeout(5000)).publishEvent(any<MessagePersistedEvent>())
        val events = argumentCaptor<Any>()
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture())
        val persisted = events.allValues.filterIsInstance<MessagePersistedEvent>().single()
        assertEquals(user.id, persisted.authorId)
        assertEquals(listOf(agent.id), persisted.recipientIds)
    }

    @Test
    fun `a recipient named twice is sent the message once`() {
        whenever(repository.addMessage(eq(sessionId), any<MessageWrite>())).thenThrow(RuntimeException("held pending"))
        val conversation = createConversation(title = "Test")

        conversation.addAttributedMessage(UserMessage(content = "hi"), from = user, recipients = listOf(agent, agent, user))

        assertEquals(listOf(agent.id, user.id), conversation.entries.single().recipients.map { it.id })
        val write = argumentCaptor<MessageWrite>()
        verify(repository, timeout(2000)).addMessage(eq(sessionId), write.capture())
        assertEquals(listOf(agent.id, user.id), write.firstValue.recipients.map { it.id })
    }

    @Test
    fun `a message with one recipient and no data stays on the repository's original write`() {
        stubAddMessage()
        val conversation = createConversation(title = "Test")

        conversation.addAttributedMessage(UserMessage(content = "hi"), from = user, recipients = listOf(agent))

        verify(repository, timeout(2000)).addMessage(eq(sessionId), any(), eq(user), eq(agent), eq(emptyList()))
        verify(repository, never()).addMessage(any(), any<MessageWrite>())
    }

    @Test
    fun `a message with one recipient and data goes through the multi-party write`() {
        whenever(repository.addMessage(eq(sessionId), any<MessageWrite>())).thenThrow(RuntimeException("held pending"))
        val record = DataAttachmentData.of(type = "view", title = "v", json = "{}")
        val conversation = createConversation(title = "Test")

        conversation.addAttributedMessage(UserMessage(content = "hi"), from = user, recipients = listOf(agent), dataAttachments = listOf(record))

        val write = argumentCaptor<MessageWrite>()
        verify(repository, timeout(2000)).addMessage(eq(sessionId), write.capture())
        assertEquals(listOf(record), write.firstValue.dataAttachments)
        verify(repository, never()).addMessage(any(), any(), any(), any(), any())
    }

    @Test
    fun `a multi-party message to a repository without multi-party support fails and stays pending`() {
        val triage = TestUser("agent-2", "Triage")
        whenever(repository.addMessage(eq(sessionId), any<MessageWrite>())).thenCallRealMethod()
        whenever(repository.getMessages(sessionId)).thenReturn(emptyList())
        val conversation = createConversation(title = "Test")

        val messageId = conversation.addAttributedMessage(
            UserMessage(content = "@Bot @Triage look"),
            from = user,
            recipients = listOf(agent, triage),
        )

        val events = argumentCaptor<Any>()
        verify(eventPublisher, timeout(5000).times(2)).publishEvent(events.capture())
        val failed = events.allValues.filterIsInstance<MessageEvent>().single { it.status == MessageStatus.PERSISTENCE_FAILED }
        assertEquals(agent.id, failed.toUserId)
        assertTrue(failed.error is IllegalArgumentException)
        assertTrue(events.allValues.none { it is MessagePersistedEvent })
        val pending = conversation.entries.single()
        assertEquals(messageId, pending.messageId)
        assertEquals(listOf(agent.id, triage.id), pending.recipients.map { it.id })
    }

    // ==================== Pending buffer tests ====================

    @Test
    fun `addMessage returns immediately and message is visible in messages via pending buffer`() {
        // Repository addMessage will block on a latch — simulating slow DB
        val dbLatch = CountDownLatch(1)
        val session = StoredSession(
            session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
            owner = user,
            messages = listOf(
                SimpleStoredMessage(MessageData("msg-1", MessageRole.USER, "Hello", Instant.now()))
            )
        )
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer {
            dbLatch.await(5, TimeUnit.SECONDS)
            session
        }
        whenever(repository.getMessages(sessionId)).thenReturn(emptyList())

        val conversation = createConversation()
        val msg = UserMessage(content = "Hello")

        // addMessage should return immediately (not block on DB)
        conversation.addMessage(msg)

        // Message should be visible via pending buffer even though DB hasn't completed
        val messages = conversation.messages
        assertEquals(1, messages.size)
        assertEquals("Hello", messages[0].content)
        assertEquals(MessageRole.USER, messages[0].role)

        dbLatch.countDown()
    }

    @Test
    fun `messages deduplicates pending and DB results after persistence completes`() {
        val persistedLatch = CountDownLatch(1)

        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer { invocation ->
            val messageData = invocation.getArgument<MessageData>(1)
            val resultSession = StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = listOf(SimpleStoredMessage(messageData))
            )
            persistedLatch.countDown()
            resultSession
        }

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        // Wait for async persistence
        assertTrue(persistedLatch.await(5, TimeUnit.SECONDS))
        Thread.sleep(50) // Let coroutine finish removing from buffer

        // Capture the messageId that was generated
        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        val persistedData = captor.firstValue

        // Now getMessages returns the persisted message
        whenever(repository.getMessages(sessionId)).thenReturn(
            listOf(SimpleStoredMessage(persistedData))
        )

        // Should see exactly 1 message — no duplicates
        val messages = conversation.messages
        assertEquals(1, messages.size)
        assertEquals("Hello", messages[0].content)
    }

    @Test
    fun `message stays in pending buffer on persistence failure`() {
        val failureLatch = CountDownLatch(1)
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any()))
            .thenAnswer {
                failureLatch.countDown()
                throw RuntimeException("DB unavailable")
            }
        whenever(repository.getMessages(sessionId)).thenReturn(emptyList())

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        assertTrue(failureLatch.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)

        // Message should still be visible from the pending buffer
        val messages = conversation.messages
        assertEquals(1, messages.size)
        assertEquals("Hello", messages[0].content)
    }

    @Test
    fun `multiple messages maintain order in pending buffer`() {
        val latch = CountDownLatch(1)
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer {
            latch.await(5, TimeUnit.SECONDS)
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = emptyList()
            )
        }
        whenever(repository.getMessages(sessionId)).thenReturn(emptyList())

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "First"))
        conversation.addMessage(AssistantMessage(content = "Second"))
        conversation.addMessage(UserMessage(content = "Third"))

        val messages = conversation.messages
        assertEquals(3, messages.size)
        assertEquals("First", messages[0].content)
        assertEquals("Second", messages[1].content)
        assertEquals("Third", messages[2].content)

        latch.countDown()
    }

    @Test
    fun `message persisted while messages is reading the DB is still returned`() {
        // Persistence starts only once the read is inside the DB call, and the DB call returns
        // only once persistence has removed the message from the pending buffer. The DB result
        // therefore predates the write, and the pending buffer is empty after it.
        val dbReadStarted = CountDownLatch(1)
        val persisted = CountDownLatch(1)
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any())).thenAnswer {
            dbReadStarted.await(5, TimeUnit.SECONDS)
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = listOf(SimpleStoredMessage(it.getArgument(1))),
            )
        }
        doAnswer {
            if (it.getArgument<Any>(0) is MessagePersistedEvent) persisted.countDown()
        }.whenever(eventPublisher).publishEvent(any<Any>())
        whenever(repository.getMessages(sessionId)).thenAnswer {
            dbReadStarted.countDown()
            assertTrue(persisted.await(5, TimeUnit.SECONDS))
            emptyList<SimpleStoredMessage>()
        }
        val conversation = createConversation()

        conversation.addMessage(UserMessage(content = "What was the last email we sent them?"))

        assertEquals(listOf("What was the last email we sent them?"), conversation.messages.map { it.content })
    }

    @Test
    fun `assistant durable assets are visible while pending and persisted with the message`() {
        val persistenceLatch = CountDownLatch(1)
        // Persistence waits until the test has read the pending message: once it completes, the
        // message leaves the pending buffer and the mocked repository returns no messages.
        val pendingRead = CountDownLatch(1)
        whenever(repository.addMessageWithAssets(eq(sessionId), any(), any(), any(), any(), any())).thenAnswer {
            pendingRead.await(5, TimeUnit.SECONDS)
            val messageData = it.getArgument<MessageData>(1)
            val assets = it.getArgument<List<AssetData>>(5)
            persistenceLatch.countDown()
            StoredSession(
                session = SessionData(sessionId = sessionId, title = "Test", createdAt = Instant.now()),
                owner = user,
                messages = listOf(SimpleStoredMessage(messageData, assets = assets)),
            )
        }
        whenever(repository.getMessages(sessionId)).thenReturn(emptyList())
        val asset = DurableAsset(
            id = "asset-1",
            name = "report.pdf",
            mimeType = "application/pdf",
            sizeBytes = 42,
            contentHash = "abc123",
            storageUri = "asset://reports/asset-1",
        )
        val conversation = createConversation()

        conversation.addMessage(AssistantMessage("Here is the report", assets = listOf(asset)))

        val pending = conversation.messages.single() as AssistantMessage
        assertEquals(listOf(asset), pending.assets)
        pendingRead.countDown()
        assertTrue(persistenceLatch.await(5, TimeUnit.SECONDS))
        val assetsCaptor = argumentCaptor<List<AssetData>>()
        verify(repository, timeout(5000)).addMessageWithAssets(
            eq(sessionId),
            any(),
            any(),
            any(),
            any(),
            assetsCaptor.capture(),
        )
        assertEquals(asset.id, assetsCaptor.firstValue.single().assetId)
        assertTrue(assetsCaptor.firstValue.single().storedAssetId.endsWith(":${asset.id}"))
    }

    // ==================== Event tests ====================

    @Test
    fun `ADDED event is published synchronously on addMessage`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        // ADDED event should fire synchronously — verifiable immediately
        val captor = ArgumentCaptor.forClass(MessageEvent::class.java)
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture())

        val addedEvent = captor.allValues.filterIsInstance<MessageEvent>()
            .first { it.status == MessageStatus.ADDED }
        assertEquals(sessionId, addedEvent.conversationId)
        assertEquals("Hello", addedEvent.content)
        assertEquals(MessageRole.USER, addedEvent.role)
        assertEquals("user-1", addedEvent.fromUserId)
        assertEquals("agent-1", addedEvent.toUserId)
    }

    @Test
    fun `PERSISTED event is published after async DB write`() {
        val msgData = MessageData("msg-1", MessageRole.USER, "Hello", Instant.now())
        stubAddMessage(SimpleStoredMessage(msgData))

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        // Wait for async persistence + event
        val captor = ArgumentCaptor.forClass(Any::class.java)
        verify(eventPublisher, timeout(5000).atLeast(2)).publishEvent(captor.capture())

        val events = captor.allValues.filterIsInstance<MessageEvent>()
        assertTrue(events.any { it.status == MessageStatus.PERSISTED })
    }

    @Test
    fun `PERSISTENCE_FAILED event is published on DB failure`() {
        whenever(repository.addMessage(eq(sessionId), any(), any(), any(), any()))
            .thenThrow(RuntimeException("Connection refused"))

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        val captor = ArgumentCaptor.forClass(Any::class.java)
        verify(eventPublisher, timeout(5000).atLeast(2)).publishEvent(captor.capture())

        val events = captor.allValues.filterIsInstance<MessageEvent>()
        val failedEvent = events.first { it.status == MessageStatus.PERSISTENCE_FAILED }
        assertEquals(sessionId, failedEvent.conversationId)
        assertEquals("Hello", failedEvent.content)
        assertNotNull(failedEvent.error)
        assertEquals("Connection refused", failedEvent.error!!.message)
    }

    // ==================== Attribution tests ====================

    @Test
    fun `USER message is attributed from user to agent`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hi"))

        val captor = ArgumentCaptor.forClass(MessageEvent::class.java)
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture())

        val added = captor.allValues.filterIsInstance<MessageEvent>()
            .first { it.status == MessageStatus.ADDED }
        assertEquals("user-1", added.fromUserId)
        assertEquals("agent-1", added.toUserId)
    }

    @Test
    fun `ASSISTANT message is attributed from agent to user`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(AssistantMessage(content = "Hello!"))

        val captor = ArgumentCaptor.forClass(MessageEvent::class.java)
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture())

        val added = captor.allValues.filterIsInstance<MessageEvent>()
            .first { it.status == MessageStatus.ADDED }
        assertEquals("agent-1", added.fromUserId)
        assertEquals("user-1", added.toUserId)
    }

    @Test
    fun `SYSTEM message is attributed from null to user`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(SystemMessage(content = "Welcome"))

        val captor = ArgumentCaptor.forClass(MessageEvent::class.java)
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture())

        val added = captor.allValues.filterIsInstance<MessageEvent>()
            .first { it.status == MessageStatus.ADDED }
        assertNull(added.fromUserId)
        assertEquals("user-1", added.toUserId)
    }

    // ==================== Title tests ====================

    @Test
    fun `interim title is set from first user message`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "What is the weather today?"))

        verify(repository).updateSessionTitle(sessionId, "What is the weather today?")
    }

    @Test
    fun `interim title is not set for assistant messages`() {
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(AssistantMessage(content = "Hello there"))

        verify(repository, never()).updateSessionTitle(any(), any())
    }

    @Test
    fun `interim title is truncated for long messages`() {
        stubAddMessage()

        val longContent = "A".repeat(200)
        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = longContent))

        val captor = argumentCaptor<String>()
        verify(repository).updateSessionTitle(eq(sessionId), captor.capture())
        assertTrue(captor.firstValue.length <= TitleGenerator.DEFAULT_MAX_LENGTH)
        assertTrue(captor.firstValue.endsWith("..."))
    }

    // ==================== Misc tests ====================

    @Test
    fun `persistent returns true`() {
        val conversation = createConversation()
        assertTrue(conversation.persistent())
    }

    @Test
    fun `last returns read-only snapshot`() {
        whenever(repository.getMessages(sessionId)).thenReturn(
            listOf(
                SimpleStoredMessage(MessageData("m1", MessageRole.USER, "One", Instant.now())),
                SimpleStoredMessage(MessageData("m2", MessageRole.ASSISTANT, "Two", Instant.now())),
                SimpleStoredMessage(MessageData("m3", MessageRole.USER, "Three", Instant.now()))
            )
        )

        val conversation = createConversation()
        val snapshot = conversation.last(2)

        assertEquals(2, snapshot.messages.size)
        assertEquals("Two", snapshot.messages[0].content)
        assertEquals("Three", snapshot.messages[1].content)
        assertFalse(snapshot.persistent())
        assertThrows(UnsupportedOperationException::class.java) {
            snapshot.addMessage(UserMessage(content = "fail"))
        }
    }

    @Test
    fun `truncateForTitle handles multiline and extra whitespace`() {
        val result = StoredConversation.truncateForTitle("  Hello\n  World  \n\n  Foo  ", 50)
        assertEquals("Hello World Foo", result)
    }

    // ==================== Embedding tests ====================

    @Test
    fun `embedder is invoked and embedding is included in persisted MessageData`() {
        val vector = floatArrayOf(0.1f, 0.2f, 0.3f)
        runBlocking {
            whenever(messageEmbedder.embed(any()))
                .thenReturn(EmbeddingResult(vector, "test-model"))
        }
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        assertArrayEquals(vector, captor.firstValue.embedding)
        assertEquals("test-model", captor.firstValue.embeddingModel)
    }

    @Test
    fun `null embedding result still persists the message with null embedding`() {
        runBlocking { whenever(messageEmbedder.embed(any())).thenReturn(null) }
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        assertNull(captor.firstValue.embedding)
        assertNull(captor.firstValue.embeddingModel)
    }

    @Test
    fun `no embedder configured persists message with null embedding`() {
        stubAddMessage()

        val conversation = StoredConversation(
            id = sessionId,
            repository = repository,
            sessionEventAwaiter = sessionEventAwaiter,
            messageEmbedder = null,
            eventPublisher = eventPublisher,
            user = user,
            agent = agent,
            scope = scope,
        )
        conversation.addMessage(UserMessage(content = "Hello"))

        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        assertNull(captor.firstValue.embedding)
        assertNull(captor.firstValue.embeddingModel)
    }

    @Test
    fun `embedder failure does not block persistence`() {
        runBlocking {
            whenever(messageEmbedder.embed(any()))
                .thenThrow(RuntimeException("embedding endpoint unreachable"))
        }
        stubAddMessage()

        val conversation = createConversation()
        conversation.addMessage(UserMessage(content = "Hello"))

        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        assertEquals("Hello", captor.firstValue.content)
        assertNull(captor.firstValue.embedding)
        assertNull(captor.firstValue.embeddingModel)
    }

    @Test
    fun `embedder failure saves the message pending re-embed and publishes a failure event naming it`() {
        val failure = RuntimeException("embedding endpoint unreachable")
        runBlocking { whenever(messageEmbedder.embed(any())).thenThrow(failure) }
        stubAddMessage()

        val conversation = createConversation()
        val messageId = conversation.addMessageWithId(UserMessage(content = "Hello"))

        val captor = argumentCaptor<MessageData>()
        verify(repository, timeout(5000)).addMessage(eq(sessionId), captor.capture(), any(), any(), any())
        // A null model is the marker reembedMessages selects on: coalesce(embeddingModel, '') <> model
        assertNull(captor.firstValue.embeddingModel)
        assertNull(captor.firstValue.embedding)

        val events = argumentCaptor<Any>()
        verify(eventPublisher, timeout(5000).atLeastOnce()).publishEvent(events.capture())
        val failed = events.allValues.filterIsInstance<MessageEmbeddingFailedEvent>().single()
        assertEquals(sessionId, failed.sessionId)
        assertEquals(messageId, failed.messageId)
        assertEquals(MessageRole.USER, failed.role)
        assertSame(failure, failed.error)
    }

    @Test
    fun `no failure event when the embedder succeeds`() {
        runBlocking { whenever(messageEmbedder.embed(any())).thenReturn(EmbeddingResult(floatArrayOf(0.1f), "m")) }
        stubAddMessage(SimpleStoredMessage(MessageData("msg-1", MessageRole.USER, "Hello", Instant.now())))

        createConversation().addMessage(UserMessage(content = "Hello"))

        // MessagePersistedEvent is published after the point a failure event would be.
        verify(eventPublisher, timeout(5000)).publishEvent(any<MessagePersistedEvent>())
        val events = argumentCaptor<Any>()
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture())
        assertTrue(events.allValues.none { it is MessageEmbeddingFailedEvent })
    }
}

private data class TestUser(
    override val id: String,
    override val displayName: String,
    override val username: String = displayName,
    override val email: String? = null
) : StoredUser
