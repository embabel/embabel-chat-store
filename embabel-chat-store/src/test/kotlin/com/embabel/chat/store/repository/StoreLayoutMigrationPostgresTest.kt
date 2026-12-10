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
import com.embabel.chat.store.TestApplication
import com.embabel.chat.store.model.MessageData
import com.embabel.chat.store.model.StoreLayoutDeclarations
import com.embabel.chat.store.model.TestSessionUser
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.connection.DatabaseType
import org.drivine.migration.MigrationReport
import org.drivine.migration.StoreLayoutMigration
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.time.Duration
import java.time.Instant

/**
 * A Postgres chat store written by the chat store on Drivine 0.5.0, in store layout 1, which Drivine 10
 * refuses until it is migrated. The fixture is that store as `pg_dump` wrote it. It is migrated with the
 * declarations the README gives, and the repository then reads and writes it as it does a new store.
 *
 * The store is in a container of its own, so the migration runs before the application connects, as it
 * must: `test.postgres.use-local` keeps the shared test container out, and the datasource is pointed here.
 */
@SpringBootTest(classes = [TestApplication::class])
@ActiveProfiles("postgres")
@TestPropertySource(properties = ["test.postgres.use-local=true"])
class StoreLayoutMigrationPostgresTest {

    @Autowired
    private lateinit var chatSessionRepository: ChatSessionRepository

    @Test
    fun `a layout 1 store, once migrated, reads as it was written and takes new messages`() {
        val stored = chatSessionRepository.findBySessionId("layout1-session").orElseThrow()
        assertEquals("Before Drivine 10", stored.session.title)
        assertEquals("layout1-user", stored.owner.id)
        assertEquals(Instant.parse("2026-10-01T10:00:00.123Z"), stored.session.createdAt)
        assertEquals(Instant.parse("2026-10-01T10:00:05Z"), stored.session.lastActivityAt)

        val (question, answer) = chatSessionRepository.getMessages("layout1-session")
        assertEquals("hello from layout 1", question.content)
        assertEquals(Instant.parse("2026-10-01T10:00:00.123Z"), question.timestamp)
        assertArrayEquals(floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f), question.embedding)
        assertEquals("the answer", answer.content)
        assertEquals("layout1-m1", answer.inReplyTo)
        assertEquals(listOf("layout1-user"), answer.recipients.map { it.id })
        assertEquals(listOf("""{"id":"c-1"}"""), answer.dataAttachments.map { it.json })

        chatSessionRepository.addMessage(
            "layout1-session",
            MessageData("layout1-m3", MessageRole.USER, "after the migration", Instant.now()),
        )
        assertEquals(
            listOf("hello from layout 1", "the answer", "after the migration"),
            chatSessionRepository.getMessages("layout1-session").map { it.content },
        )
    }

    companion object {

        private val postgres = GenericContainer(DockerImageName.parse("pgvector/pgvector:pg17"))
            .withExposedPorts(5432)
            .withEnv("POSTGRES_DB", "drivine")
            .withEnv("POSTGRES_USER", "drivine")
            .withEnv("POSTGRES_PASSWORD", "drivine")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))
            .withStartupTimeout(Duration.ofMinutes(1))

        /** The README's declarations, with the test's own [TestSessionUser] as the registered user type. */
        private val declarations = StoreLayoutDeclarations.all(TestSessionUser::class.java)

        @JvmStatic
        @DynamicPropertySource
        fun migratedStore(registry: DynamicPropertyRegistry) {
            postgres.start()
            postgres.copyFileToContainer(MountableFile.forClasspathResource("layout1/chat-store-postgres.sql"), "/tmp/layout1.sql")
            val restore = postgres.execInContainer("psql", "-v", "ON_ERROR_STOP=1", "-U", "drivine", "-d", "drivine", "-f", "/tmp/layout1.sql")
            check(restore.exitCode == 0) { "Restoring the layout 1 fixture failed: ${restore.stderr}" }

            val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/drivine"
            val provider = JdbcConnectionProvider.pooled("layout1", DatabaseType.POSTGRES, url, "drivine", "drivine")
            try {
                val migration = StoreLayoutMigration(provider)
                val dryRun = migration.migrate(declarations, dryRun = true)
                check(dryRun.status == MigrationReport.Status.DRY_RUN) { "Dry run ended ${dryRun.status}: ${dryRun.message}" }
                // The migration matters: layout 1 held these as text and whole numbers, and it rewrites them.
                val rewritten = dryRun.properties.filter { it.changes.isNotEmpty() }.map { "${it.label}.${it.property}" }.toSet()
                check(rewritten.containsAll(listOf("StoredMessage.createdAt", "ChatSession.lastActivityAt", "DataAttachment.createdAt"))) { "Dry run rewrites only $rewritten" }
                // The declarations are complete: no property is left that reads as a time or a float.
                check(dryRun.candidates.isEmpty()) { "Undeclared properties that read as times or floats: ${dryRun.candidates}" }
                val report = migration.migrate(declarations)
                check(report.status == MigrationReport.Status.MIGRATED) { "Migration ended ${report.status}: ${report.message}" }
            } finally {
                provider.end()
            }

            registry.add("database.datasources.neo.host") { postgres.host }
            registry.add("database.datasources.neo.port") { postgres.getMappedPort(5432) }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            postgres.stop()
        }
    }
}
