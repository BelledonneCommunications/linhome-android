/*
 * Copyright (c) 2010-2020 Belledonne Communications SARL.
 *
 * This file is part of linhome-android
 * (see https://www.linhome.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package org.linhome.store

import android.os.Handler
import android.os.Looper
import org.linhome.entities.HistoryEvent
import org.linhome.store.StorageManager.historyEventsXml
import org.linphone.core.Config
import org.linphone.core.Factory
import org.linphone.core.tools.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean


object HistoryEventStore {

    private val lock = Any()

    private val historyEventsConfig: Config

    private val historyEvents: HashMap<String, HistoryEvent>

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HistoryEventStoreWriter").apply { isDaemon = true }
    }

    private val syncPending = AtomicBoolean(false)

    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        if (!historyEventsXml.exists())
            historyEventsXml.createNewFile()
        historyEventsConfig = Factory.instance().createConfig(null)
        historyEventsConfig.loadFromXmlFile(historyEventsXml.absolutePath)
        historyEvents = readFromXml()
    }

    private fun readFromXml(): HashMap<String, HistoryEvent> {
        val result = HashMap<String, HistoryEvent>()
        historyEventsConfig.sectionsNamesList.forEach {
            val callId = historyEventsConfig.getString(it, "call_id", null)
            val mediaFileName = historyEventsConfig.getString(it, "media_file_name", null)
            val mediaThumbnailFileName =
                historyEventsConfig.getString(it, "media_thumbnail_file_name", null)
            if (callId == null || mediaFileName == null || mediaThumbnailFileName == null) {
                Log.w("[HistoryEventStore] Skipping incomplete history event section $it")
                return@forEach
            }
            result[callId] = HistoryEvent(
                it,
                callId,
                historyEventsConfig.getBool(it, "viewed_by_user", false),
                mediaFileName,
                mediaThumbnailFileName,
                historyEventsConfig.getBool(it, "has_video", false)
            )
        }
        return result
    }

    private fun scheduleSync() {
        if (!syncPending.compareAndSet(false, true))
            return
        mainHandler.post {
            syncPending.set(false)
            dumpAndWrite()
        }
    }

    private fun dumpAndWrite() {
        val xml = try {
            synchronized(lock) {
                historyEventsConfig.sectionsNamesList.forEach {
                    historyEventsConfig.cleanSection(it)
                }
                historyEvents.values.forEach { event ->
                    historyEventsConfig.setBool(event.id, "viewed_by_user", event.viewedByUser)
                    historyEventsConfig.setString(event.id, "media_file_name", event.mediaFileName)
                    historyEventsConfig.setString(
                        event.id,
                        "media_thumbnail_file_name",
                        event.mediaThumbnailFileName
                    )
                    historyEventsConfig.setString(event.id, "call_id", event.callId)
                    historyEventsConfig.setBool(event.id, "has_video", event.hasVideo)
                }
                historyEventsConfig.dumpAsXml()
            }
        } catch (exception: Exception) {
            Log.e("[HistoryEventStore] Failed to dump history events: $exception")
            return
        }
        try {
            writeExecutor.execute {
                writeToDisk(xml)
            }
        } catch (exception: RejectedExecutionException) {
            Log.e("[HistoryEventStore] Unable to schedule history events write: $exception")
        }
    }

    private fun writeToDisk(xml: String) {
        try {
            val tmp = File(historyEventsXml.parentFile, "${historyEventsXml.name}.tmp")
            tmp.writeText(xml)
            if (!tmp.renameTo(historyEventsXml)) {
                historyEventsXml.writeText(xml)
                tmp.delete()
            }
        } catch (exception: Exception) {
            Log.e("[HistoryEventStore] Failed to write history events: $exception")
        }
    }

    fun persistHistoryEvent(entry: HistoryEvent) {
        val callId = entry.callId ?: return
        synchronized(lock) {
            historyEvents[callId] = entry
        }
        scheduleSync()
    }

    fun removeHistoryEvent(entry: HistoryEvent) {
        entry.media.also {
            if (it.exists())
                it.delete()
        }
        entry.mediaThumbnail.also {
            if (it.exists())
                it.delete()
        }
        synchronized(lock) {
            historyEvents.remove(entry.callId)
        }
        scheduleSync()
    }

    fun removeHistoryEventByCallId(callId: String) {
        findHistoryEventByCallId(callId)?.also {
            removeHistoryEvent(it)
        }
    }

    fun findHistoryEventByCallId(callId: String): HistoryEvent? {
        return synchronized(lock) {
            historyEvents[callId]
        }
    }

    fun markAsRead(historyEventId: String) {
        val changed = synchronized(lock) {
            var updated = false
            historyEvents.values.filter { it.id == historyEventId }.forEach { event ->
                if (!event.viewedByUser) {
                    event.viewedByUser = true
                    updated = true
                }
            }
            updated
        }
        if (changed)
            scheduleSync()
    }

}
