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
package com.embabel.chat.store.autoconfigure

import com.embabel.chat.DurableAsset
import com.embabel.chat.MaterializableAsset
import com.embabel.chat.spi.AssetStore
import com.embabel.chat.store.event.SessionDeletedEvent
import com.embabel.chat.store.model.AssetData
import com.embabel.chat.store.model.AttachmentData
import com.embabel.chat.store.repository.ChatSessionRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.io.InputStream
import java.time.Instant

/**
 * The auto-configured listener that deletes a deleted session's asset content through the
 * application's [AssetStore] (embabel/embabel-chat-store#60).
 */
class DeletedSessionAssetCleanerTest {

    /** Records what it is asked to delete, and refuses the storage URIs in [failing]. */
    private class RecordingAssetStore(private val failing: Set<String> = emptySet()) : AssetStore {
        val deleted = mutableListOf<DurableAsset>()

        override fun store(asset: MaterializableAsset): DurableAsset = throw UnsupportedOperationException()

        override fun open(asset: DurableAsset): InputStream = throw UnsupportedOperationException()

        override fun delete(asset: DurableAsset) {
            if (asset.storageUri in failing) throw IllegalStateException("cannot delete ${asset.storageUri}")
            deleted += asset
        }
    }

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ChatStoreAutoConfiguration::class.java))
        .withBean(ChatSessionRepository::class.java, { mock<ChatSessionRepository>() })

    @Test
    fun `deletes the content of every asset of a deleted session, through the AssetStore`() {
        val store = RecordingAssetStore()
        runner.withBean(AssetStore::class.java, { store }).run { context ->
            assertThat(context).hasSingleBean(DeletedSessionAssetCleaner::class.java)

            context.publishEvent(
                SessionDeletedEvent(
                    sessionId = "thread",
                    assets = listOf(asset("thread-picture"), asset("side-picture")),
                    attachments = listOf(attachment("upload")),
                    partSessionIds = listOf("side"),
                )
            )

            assertThat(store.deleted.map { it.storageUri }).containsExactly("asset://thread-picture", "asset://side-picture")
            assertThat(store.deleted.first()).isEqualTo(asset("thread-picture").toAsset())
        }
    }

    @Test
    fun `a delete that fails is logged, and the others still go ahead`() {
        val store = RecordingAssetStore(failing = setOf("asset://first"))
        runner.withBean(AssetStore::class.java, { store }).run { context ->
            context.publishEvent(SessionDeletedEvent(sessionId = "s", assets = listOf(asset("first"), asset("second"))))

            assertThat(store.deleted.map { it.storageUri }).containsExactly("asset://second")
        }
    }

    @Test
    fun `is not created without an AssetStore`() {
        runner.run { context ->
            assertThat(context).doesNotHaveBean(DeletedSessionAssetCleaner::class.java)
        }
    }

    @Test
    fun `is not created when switched off`() {
        runner.withBean(AssetStore::class.java, { RecordingAssetStore() })
            .withPropertyValues("embabel.chat.store.delete-asset-content=false")
            .run { context ->
                assertThat(context).doesNotHaveBean(DeletedSessionAssetCleaner::class.java)
            }
    }

    @Test
    fun `backs off for an application's own cleaner`() {
        val own = DeletedSessionAssetCleaner(RecordingAssetStore())
        runner.withBean(AssetStore::class.java, { RecordingAssetStore() })
            .withBean(DeletedSessionAssetCleaner::class.java, { own })
            .run { context ->
                assertThat(context.getBean(DeletedSessionAssetCleaner::class.java)).isSameAs(own)
            }
    }

    private fun asset(name: String) = AssetData(
        storedAssetId = "message:$name",
        assetId = name,
        name = "$name.png",
        mimeType = "image/png",
        sizeBytes = 1,
        contentHash = "a".repeat(64),
        storageUri = "asset://$name",
        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
    )

    private fun attachment(name: String) = AttachmentData.of(
        filename = "$name.txt",
        mimeType = "text/plain",
        sizeBytes = 1,
        contentHash = "b".repeat(64),
        storageUri = "file://$name",
    )
}
