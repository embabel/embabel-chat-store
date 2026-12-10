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

import org.drivine.migration.Declaration
import org.drivine.migration.StoreLayoutMigration

/**
 * What Drivine's [StoreLayoutMigration] needs to be told about a chat store written by a Drivine
 * before 0.8.0 (store layout 1) on Postgres or Oracle: the chat store's times, embeddings and other
 * values layout 1 could not tell from text and whole numbers. See "Upgrading a store written with an
 * earlier Drivine" in the README.
 *
 * Kept next to the model, so a persisted fragment added to it is added here.
 */
object StoreLayoutDeclarations {

    /** The chat store's own fragments. */
    private val fragments: List<Class<*>> = listOf(
        SessionData::class.java, MessageData::class.java, AttachmentData::class.java,
        AssetData::class.java, DataAttachmentData::class.java, SimpleStoredUser::class.java,
    )

    /**
     * The declarations for the chat store's fragments and [storedUserTypes], the application's own
     * [StoredUser] classes if it registered any (a `SimpleStoredUser` is covered already).
     */
    @JvmStatic
    fun all(vararg storedUserTypes: Class<out StoredUser>): List<Declaration> =
        (fragments + storedUserTypes).flatMap { StoreLayoutMigration.declarationsOf(it) }
}
