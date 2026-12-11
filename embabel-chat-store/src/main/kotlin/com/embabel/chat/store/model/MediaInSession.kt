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
package com.embabel.chat.store.model

import org.drivine.annotation.Direction
import org.drivine.annotation.GraphPath
import org.drivine.annotation.GraphRelationship
import org.drivine.annotation.GraphView
import org.drivine.annotation.Hop
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.ReadOnly
import org.drivine.annotation.Root

/**
 * Lightweight message reference: the message ID alone, so a view that names a message reads none of
 * its content or embedding.
 */
@NodeFragment(labels = ["StoredMessage"])
data class MessageRef(
    @NodeId val messageId: String,
)

/**
 * An asset's metadata with where it is held: the message that holds it, that message's session, and
 * the session's owner. What a host checks before it serves the asset's content: that the caller may
 * read [sessionId].
 *
 * Rooted on the asset, so it is loaded by `storedAssetId`, through the asset's uniqueness
 * constraint. Each of [message], [session] and [owner] is required: an asset no session holds does
 * not load.
 *
 * An ID written on two messages is one node, held by both (`AssetData.from` makes an ID of the
 * message's, so the repository's own writes never do this). Each of the three fields is then read
 * from one of them, not necessarily the same one.
 *
 * ```
 * (asset:StoredAsset)<-[:HAS_ASSET]-(:StoredMessage)<-[:HAS_MESSAGE]-(:ChatSession)-[:OWNED_BY]->(:User)
 * ```
 */
@GraphView
data class AssetInSession(
    @Root val asset: AssetData,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ASSET", direction = Direction.INCOMING, label = "StoredMessage"),
    ])
    val message: MessageRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ASSET", direction = Direction.INCOMING, label = "StoredMessage"),
        Hop(type = "HAS_MESSAGE", direction = Direction.INCOMING, label = "ChatSession"),
    ])
    val session: SessionRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ASSET", direction = Direction.INCOMING, label = "StoredMessage"),
        Hop(type = "HAS_MESSAGE", direction = Direction.INCOMING, label = "ChatSession"),
        Hop(type = "OWNED_BY", direction = Direction.OUTGOING, label = "User"),
    ])
    val owner: UserRef,
) {
    /** The ID of the message that holds the asset. */
    val messageId: String get() = message.messageId

    /** The ID of the session that holds the asset: a session that is part of another names itself. */
    val sessionId: String get() = session.sessionId

    /** The ID of the user who owns that session ([StoredUser.id]). */
    val ownerId: String get() = owner.id
}

/**
 * A file attachment's metadata with where it is held: the message, its session and the session's
 * owner. See [AssetInSession]; this is the same for a `:Attachment`, loaded by `attachmentId`, and
 * the same holds of an ID written on two messages (`AttachmentData.of` makes a new one each time).
 *
 * ```
 * (att:Attachment)<-[:HAS_ATTACHMENT]-(:StoredMessage)<-[:HAS_MESSAGE]-(:ChatSession)-[:OWNED_BY]->(:User)
 * ```
 */
@GraphView
data class AttachmentInSession(
    @Root val attachment: AttachmentData,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ATTACHMENT", direction = Direction.INCOMING, label = "StoredMessage"),
    ])
    val message: MessageRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ATTACHMENT", direction = Direction.INCOMING, label = "StoredMessage"),
        Hop(type = "HAS_MESSAGE", direction = Direction.INCOMING, label = "ChatSession"),
    ])
    val session: SessionRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_ATTACHMENT", direction = Direction.INCOMING, label = "StoredMessage"),
        Hop(type = "HAS_MESSAGE", direction = Direction.INCOMING, label = "ChatSession"),
        Hop(type = "OWNED_BY", direction = Direction.OUTGOING, label = "User"),
    ])
    val owner: UserRef,
) {
    /** The ID of the message that holds the attachment. */
    val messageId: String get() = message.messageId

    /** The ID of the session that holds the attachment. */
    val sessionId: String get() = session.sessionId

    /** The ID of the user who owns that session ([StoredUser.id]). */
    val ownerId: String get() = owner.id
}

/**
 * A session's asset and attachment metadata, read past its messages without loading them.
 *
 * Rooted on the session, so it is loaded by `sessionId`, through the session's uniqueness
 * constraint, in one query. The messages are walked, not read: each list maps only the far node, in
 * the order of the messages that hold them (`messageId`, the order a session's messages are read
 * in). Several on one message come in no set order.
 *
 * ```
 * (session:ChatSession)-[:HAS_MESSAGE]->(:StoredMessage)-[:HAS_ASSET]->(asset:StoredAsset)
 * (session:ChatSession)-[:HAS_MESSAGE]->(:StoredMessage)-[:HAS_ATTACHMENT]->(att:Attachment)
 * ```
 */
@GraphView
data class SessionMedia(
    @Root val session: SessionRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ASSET", direction = Direction.OUTGOING, label = "StoredAsset"),
    ])
    val assets: List<AssetData> = emptyList(),

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ATTACHMENT", direction = Direction.OUTGOING, label = "Attachment"),
    ])
    val attachments: List<AttachmentData> = emptyList(),
)

/**
 * What a delete of a session takes with it that names content outside the graph: the session's
 * assets and attachments, and those of the sessions that are part of it. The same cascade as
 * [DeletableSession], which also reaches one level, read in one query before the delete, walking
 * the messages without loading them.
 *
 * Each list is in the order of the messages that hold its entries. The parts' are read as one list
 * across every part, not one per part: a path is read from the root alone.
 *
 * ```
 * (session:ChatSession)-[:HAS_MESSAGE]->(:StoredMessage)-[:HAS_ASSET|HAS_ATTACHMENT]->(…)
 * (session:ChatSession)<-[:PART_OF]-(part:ChatSession)-[:HAS_MESSAGE]->(:StoredMessage)-[…]->(…)
 * ```
 */
@GraphView
data class DeletableSessionMedia(
    @Root val session: SessionRef,

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ASSET", direction = Direction.OUTGOING, label = "StoredAsset"),
    ])
    val assets: List<AssetData> = emptyList(),

    @ReadOnly
    @GraphPath([
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ATTACHMENT", direction = Direction.OUTGOING, label = "Attachment"),
    ])
    val attachments: List<AttachmentData> = emptyList(),

    /** The sessions that are part of this one. */
    @ReadOnly
    @GraphRelationship(type = "PART_OF", direction = Direction.INCOMING)
    val parts: List<SessionRef> = emptyList(),

    /** The assets of the sessions that are part of this one. */
    @ReadOnly
    @GraphPath([
        Hop(type = "PART_OF", direction = Direction.INCOMING, label = "ChatSession"),
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ASSET", direction = Direction.OUTGOING, label = "StoredAsset"),
    ])
    val partAssets: List<AssetData> = emptyList(),

    /** The file attachments of the sessions that are part of this one. */
    @ReadOnly
    @GraphPath([
        Hop(type = "PART_OF", direction = Direction.INCOMING, label = "ChatSession"),
        Hop(type = "HAS_MESSAGE", direction = Direction.OUTGOING, label = "StoredMessage", orderBy = "messageId"),
        Hop(type = "HAS_ATTACHMENT", direction = Direction.OUTGOING, label = "Attachment"),
    ])
    val partAttachments: List<AttachmentData> = emptyList(),
)
