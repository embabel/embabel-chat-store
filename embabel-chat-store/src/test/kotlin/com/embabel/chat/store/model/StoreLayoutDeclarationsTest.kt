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

import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.migration.Kind
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class StoreLayoutDeclarationsTest {

    @NodeFragment(labels = ["User", "DatedUser"])
    data class DatedUser(
        @NodeId override val id: String,
        override val displayName: String,
        override val username: String = displayName,
        override val email: String? = null,
        val joinedAt: Instant? = null,
    ) : StoredUser

    @Test
    fun `the chat store's own times are declared`() {
        val declared = StoreLayoutDeclarations.all().map { "${it.label}.${it.property}" }.toSet()

        assertTrue(declared.containsAll(listOf("StoredMessage.createdAt", "ChatSession.lastActivityAt")), "Declared $declared")
    }

    @Test
    fun `an application's own user type with a time is declared when passed, and not otherwise`() {
        val without = StoreLayoutDeclarations.all().filter { it.property == "joinedAt" }
        val with = StoreLayoutDeclarations.all(DatedUser::class.java).filter { it.property == "joinedAt" }

        assertTrue(without.isEmpty())
        assertTrue(with.isNotEmpty(), "No declaration for DatedUser.joinedAt")
        assertTrue(with.all { it.kind == Kind.DATE_TIME }, "Declared $with")
    }
}
