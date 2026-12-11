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

import com.embabel.chat.spi.AssetStore
import com.embabel.chat.store.event.SessionDeletedEvent
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener

/**
 * Deletes the content of a deleted session's assets through the [AssetStore] that holds it.
 *
 * Listens for [SessionDeletedEvent], which the repository publishes once the session's delete has
 * committed, and calls [AssetStore.delete] for each of [SessionDeletedEvent.assets], those of the
 * sessions that were part of it included. A delete that fails is logged and the rest go on: the
 * session stays deleted, and the content is left where it was.
 *
 * File attachments are not touched: [AssetStore] holds `DurableAsset`s only, so the content of
 * [SessionDeletedEvent.attachments] is the host's to delete, from a listener of its own.
 */
open class DeletedSessionAssetCleaner(private val assetStore: AssetStore) {

    private val logger = LoggerFactory.getLogger(DeletedSessionAssetCleaner::class.java)

    @EventListener
    open fun onSessionDeleted(event: SessionDeletedEvent) {
        var deleted = 0
        event.assets.forEach { asset ->
            try {
                assetStore.delete(asset.toAsset())
                deleted++
            } catch (e: Exception) {
                logger.warn(
                    "Could not delete the content of asset {} ({}) of deleted session {}; it is left in the asset store",
                    asset.storedAssetId, asset.storageUri, event.sessionId, e,
                )
            }
        }
        if (deleted > 0) {
            logger.debug("Deleted the content of {} assets of session {}", deleted, event.sessionId)
        }
    }
}
