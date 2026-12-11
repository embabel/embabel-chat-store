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
package com.embabel.chat.store.event

import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.model.StoredSession
import com.embabel.common.core.types.Timestamped
import java.time.Instant

/**
 * Base interface for chat store session events.
 *
 * Note: Message events are defined in embabel-agent-api at [com.embabel.chat.event.MessageEvent].
 * These session events are specific to the chat store persistence layer.
 */
sealed interface ChatStoreEvent : Timestamped

/**
 * Event published when a new chat session is created.
 *
 * @param session the created session
 * @param timestamp when the event occurred
 */
data class SessionCreatedEvent(
    val session: StoredSession,
    override val timestamp: Instant = Instant.now()
) : ChatStoreEvent

/**
 * Event published when a session is deleted, once the delete has committed.
 *
 * The graph no longer holds what [assets] and [attachments] describe, but the content their
 * `storageUri`s name is still where it was: this event is how it is deleted with the session. With
 * an `AssetStore` bean, the chat store's auto-configuration deletes each asset's content through
 * it. Attachments are left to the host: `AssetStore` holds `DurableAsset`s only, and an
 * attachment's `storageUri` is resolved by the host that stored it.
 *
 * Published by `ChatSessionRepositoryImpl.deleteSession` when it was given an
 * `ApplicationEventPublisher` and the session existed: after the transaction commits when the
 * delete runs in one, so a delete rolled back publishes nothing, or straight after the delete
 * when there is none.
 *
 * @param sessionId the ID of the deleted session
 * @param timestamp when the event occurred
 * @param assets the asset metadata the delete removed: the session's, then those of the sessions
 * that were part of it, each in the order of the messages that held them
 * @param attachments the file attachment metadata the delete removed, likewise
 * @param partSessionIds the sessions that were part of this one, deleted with it
 */
data class SessionDeletedEvent @JvmOverloads constructor(
    val sessionId: String,
    override val timestamp: Instant = Instant.now(),
    val assets: List<AssetData> = emptyList(),
    val attachments: List<AttachmentData> = emptyList(),
    val partSessionIds: List<String> = emptyList(),
) : ChatStoreEvent

/**
 * Event published when a session title is updated.
 *
 * @param sessionId the session ID
 * @param newTitle the new title
 * @param timestamp when the event occurred
 */
data class SessionTitleUpdatedEvent(
    val sessionId: String,
    val newTitle: String,
    override val timestamp: Instant = Instant.now()
) : ChatStoreEvent
