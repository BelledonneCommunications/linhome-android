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
package org.linhome.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.TaskStackBuilder
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.TextureView
import android.widget.RemoteViews
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.navigation.NavDeepLinkBuilder
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.AppWidgetTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.MainActivity
import org.linhome.R
import org.linhome.compatibility.Compatibility
import org.linhome.customisation.DeviceTypes
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.linphonecore.CoreService
import org.linhome.linphonecore.extensions.extendedAcceptEarlyMedia
import org.linhome.linphonecore.extensions.historyEvent
import org.linhome.linphonecore.extensions.missedCount
import org.linhome.store.DeviceStore
import org.linhome.ui.call.CallInProgressActivity
import org.linhome.ui.call.CallIncomingActivity
import org.linhome.ui.call.CallOutgoingActivity
import org.linhome.utils.extensions.existsAndIsNotEmpty
import org.linphone.core.Call
import org.linphone.core.CallListenerStub
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.tools.Log
import java.util.*


private class Notifiable(val notificationId: Int) {
    val messages: ArrayList<NotifiableMessage> = arrayListOf()

    var isGroup: Boolean = false
    var groupTitle: String? = null
    var localIdentity: String? = null
    var myself: String? = null
}

private class NotifiableMessage(
    var message: String,
    val sender: String,
    val time: Long,
    val senderAvatar: Bitmap? = null,
    var filePath: Uri? = null,
    var fileMime: String? = null
)

class NotificationsManager(private val context: Context) {
    companion object {
        const val INTENT_NOTIF_ID = "NOTIFICATION_ID"
        const val INTENT_HANGUP_CALL_NOTIF_ACTION = "org.linhome.HANGUP_CALL_ACTION"

        private const val SERVICE_NOTIF_ID = 1
        private const val MISSED_CALLS_NOTIF_ID = 2
    }


    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(context)
    }
    private val callNotificationsMap: HashMap<String, Notifiable> = HashMap()

    private var lastNotificationId: Int = 5
    private var currentForegroundServiceNotificationId: Int = 0
    private var serviceNotification: Notification? = null
    var service: CoreService? = null

    private val coreListener: CoreListenerStub = object : CoreListenerStub() {
        @RequiresPermission("android.permission.POST_NOTIFICATIONS")
        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State?,
            message: String
        ) {
            if (call == null) return
            Log.i("[Notifications Manager] Call state changed [$state]")

            when (state) {
                Call.State.IncomingEarlyMedia, Call.State.IncomingReceived -> displayIncomingCallNotification(
                    call
                )
                Call.State.End, Call.State.Error -> {
                    stopSnapShots(call)
                    dismissCallNotification(call)
                }
                Call.State.Released -> {
                    stopSnapShots(call)
                    if (call.callLog?.status == Call.Status.Missed) {
                        displayMissedCallNotification(call)
                    } else if (call.callLog?.status == Call.Status.DeclinedElsewhere) {
                        displayElsewhere(call,true)
                    } else if (call.callLog?.status == Call.Status.AcceptedElsewhere) {
                        displayElsewhere(call,false)
                    }
                }
                else -> displayCallNotification(call)
            }
        }
    }


    var fileLenght = 0L
    private val incomingCallsSnapshotJobs: IdentityHashMap<Call, Job?> = IdentityHashMap()
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private var callListener = object : CallListenerStub() {
        override fun onStateChanged(call: Call, cstate: Call.State?, message: String) {
            if (cstate != Call.State.IncomingEarlyMedia && cstate != Call.State.IncomingReceived)
                stopSnapShots(call)
        }

        @RequiresPermission("android.permission.POST_NOTIFICATIONS")
        override fun onNextVideoFrameDecoded(call: Call) {
            if (call != null && incomingCallsSnapshotJobs.containsKey(call)) {
                call.takeVideoSnapshot(call.callLog.historyEvent().mediaThumbnail.absolutePath)
                GlobalScope.launch(context = Dispatchers.Main) {
                    delay(1000)
                    if (!incomingCallsSnapshotJobs.containsKey(call))
                        return@launch
                    call.callLog.historyEvent().mediaThumbnail.also {
                        if (it.existsAndIsNotEmpty() && it.length() != fileLenght && !LinhomeApplication.someActivityRunning) {
                            fileLenght = it.length()
                            val remoteView =
                                fillIncomingRemoteViewsForCall(call, true)
                            val awt = AppWidgetTarget(
                                context.applicationContext,
                                R.id.caller_picture,
                                remoteView,
                                0
                            )
                            Glide.with(context.applicationContext).asBitmap().load(it).into(awt)
                            notificationBuilder.setCustomBigContentView(remoteView)
                            notificationBuilder.setCustomContentView(remoteView)
                            val notification = notificationBuilder.build()
                            if (!LinhomeApplication.someActivityRunning && call.state == Call.State.IncomingEarlyMedia)
                                notify(getNotifiableForCall(call).notificationId, notification)
                        }
                    }
                }
            }
        }
    }

    init {
        notificationManager.cancelAll()

        Compatibility.createNotificationChannels(context, notificationManager)
    }

    fun onCoreReady() {
        coreContext.core.addListener(coreListener)
    }

    fun destroy() {
        // Don't use cancelAll to keep message notifications !
        // When a message is received by a push, it will create a CoreService
        // but it might be getting killed quite quickly after that
        // causing the notification to be missed by the user...
        Log.i("[Notifications Manager] Getting destroyed, clearing foreground Service & call notifications")

        if (currentForegroundServiceNotificationId > 0) {
            notificationManager.cancel(currentForegroundServiceNotificationId)
        }

        for (notifiable in callNotificationsMap.values) {
            notificationManager.cancel(notifiable.notificationId)
        }

        stopAllSnapShots()
        stopForegroundNotification()
        coreContext.core.removeListener(coreListener)
    }

    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    private fun notify(id: Int, notification: Notification) {
        Log.i("[Notifications Manager] Notifying $id")
        notificationManager.notify(id, notification)
    }

    fun cancel(id: Int) {
        Log.i("[Notifications Manager] Canceling $id")
        notificationManager.cancel(id)
    }

    fun getSipUriForCallNotificationId(notificationId: Int): String? {
        for (address in callNotificationsMap.keys) {
            if (callNotificationsMap[address]?.notificationId == notificationId) {
                return address
            }
        }
        return null
    }

    /* Service related */
    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    fun startForeground() {
        val serviceChannel = Texts.get("notification_channel_service_id")
        if (Compatibility.getChannelImportance(notificationManager, serviceChannel) == NotificationManagerCompat.IMPORTANCE_NONE) {
            Log.w("[Notifications Manager] Service channel is disabled!")
            return
        }

        val coreService = service
        if (coreService != null) {
            startForeground(coreService)
        } else {
            Log.w("[Notifications Manager] Can't start service as foreground without a service, starting it now")
            val intent = Intent()
            intent.setClass(coreContext.context, CoreService::class.java)
            try {
                Compatibility.startForegroundService(coreContext.context, intent)
            } catch (ise: IllegalStateException) {
                Log.e("[Notifications Manager] Failed to start Service: $ise")
            } catch (se: SecurityException) {
                Log.e("[Notifications Manager] Failed to start Service: $se")
            }
        }
    }
    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    fun startCallForeground(coreService: CoreService) {
        service = coreService
        if (service != null) {
            Log.i("[Notifications Manager] Starting service as foreground")
            startForeground(coreService)
        }
        when {
            currentForegroundServiceNotificationId != 0 -> {
                Log.e("[Notifications Manager] There is already a foreground service notification")
            }
            coreContext.core.callsNb > 0 -> {
                // When this method will be called, we won't have any notification yet
                val call = coreContext.core.currentCall ?: coreContext.core.calls[0]
                when (call.state) {
                    Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {
                        //displayIncomingCallNotification(call, true)
                    }
                    else -> displayCallNotification(call, true)
                }
            }
        }
    }

    private fun startForeground(coreService: CoreService) {
        service = coreService

        val notification = serviceNotification ?: createServiceNotification(false)
        if (notification == null) {
            Log.e(
                "[Notifications Manager] Failed to create service notification, aborting foreground service!"
            )
            onForegroundServiceStartFailed(coreService)
            return
        }

        currentForegroundServiceNotificationId = SERVICE_NOTIF_ID
        Log.i(
            "[Notifications Manager] Starting service as foreground [$currentForegroundServiceNotificationId]"
        )

        val core = coreContext.core
        val isActiveCall = if (core.callsNb > 0) {
            val currentCall = core.currentCall ?: core.calls.first()
            when (currentCall.state) {
                Call.State.IncomingReceived, Call.State.IncomingEarlyMedia, Call.State.OutgoingInit, Call.State.OutgoingProgress, Call.State.OutgoingRinging -> false
                else -> true
            }
        } else {
            false
        }

        if (!Compatibility.startKeepAliveForegroundService(
                coreService,
                currentForegroundServiceNotificationId,
                notification,
                isActiveCall
            )
        ) {
            onForegroundServiceStartFailed(coreService)
        }
    }

    fun startForegroundToKeepAppAlive(
        coreService: CoreService,
        useAutoStartDescription: Boolean = true
    ) {
        service = coreService

        val notification = serviceNotification ?: createServiceNotification(useAutoStartDescription)
        if (notification == null) {
            Log.e(
                "[Notifications Manager] Failed to create service notification, aborting foreground service!"
            )
            onForegroundServiceStartFailed(coreService)
            return
        }

        currentForegroundServiceNotificationId = SERVICE_NOTIF_ID
        Log.i(
            "[Notifications Manager] Starting service as foreground [$currentForegroundServiceNotificationId]"
        )

        if (!Compatibility.startKeepAliveForegroundService(
                coreService,
                currentForegroundServiceNotificationId,
                notification,
                false
            )
        ) {
            onForegroundServiceStartFailed(coreService)
        }
    }

    private fun startForeground(
        notificationId: Int,
        callNotification: Notification,
        isCallActive: Boolean
    ) {
        val coreService = service
        if (coreService != null && (currentForegroundServiceNotificationId == 0 || currentForegroundServiceNotificationId == notificationId)) {
            Log.i(
                "[Notifications Manager] Starting service as foreground using call notification [$notificationId]"
            )
            try {
                currentForegroundServiceNotificationId = notificationId

                if (!Compatibility.startCallForegroundService(
                        coreService,
                        currentForegroundServiceNotificationId,
                        callNotification,
                        isCallActive
                    )
                ) {
                    currentForegroundServiceNotificationId = 0
                }
            } catch (e: Exception) {
                Log.e("[Notifications Manager] Foreground service wasn't allowed! $e")
                currentForegroundServiceNotificationId = 0
            }
        } else {
            Log.w(
                "[Notifications Manager] Can't start foreground service using notification id [$notificationId] (current foreground service notification id is [$currentForegroundServiceNotificationId]) and service [$coreService]"
            )
        }
    }

    private fun onForegroundServiceStartFailed(coreService: CoreService) {
        Log.e("[Notifications Manager] Service couldn't be started as foreground")
        currentForegroundServiceNotificationId = 0

        if (LinhomeApplication.contextExists() && !coreContext.stopped && coreContext.core.callsNb > 0) {
            Log.w("[Notifications Manager] There is at least one call, keeping service alive anyway")
            return
        }

        try {
            coreService.stopSelf()
        } catch (e: Exception) {
            Log.e("[Notifications Manager] Failed to stop service: $e")
        }
    }

    fun stopForegroundNotification() {
        if (service != null) {
            if (currentForegroundServiceNotificationId != 0) {
                Log.i(
                    "[Notifications Manager] Stopping service as foreground [$currentForegroundServiceNotificationId]"
                )
                currentForegroundServiceNotificationId = 0
            }
            service?.stopForeground(true)
        }
    }

    fun stopForegroundNotificationIfPossible() {
        if (service != null && currentForegroundServiceNotificationId == SERVICE_NOTIF_ID && !corePreferences.keepServiceAlive) {
            Log.i("[Notifications Manager] Stopping auto-started service notification [$currentForegroundServiceNotificationId]")
            stopForegroundNotification()
        }
    }

    fun stopCallForeground() {
        if (service != null && currentForegroundServiceNotificationId != SERVICE_NOTIF_ID && !corePreferences.keepServiceAlive) {
            stopForegroundNotification()
        }
    }

    fun serviceCreated(createdService: CoreService) {
        Log.i("[Notifications Manager] Service has been created, keeping it around")
        service = createdService
    }

    fun serviceDestroyed() {
        Log.i("[Notifications Manager] Service has been destroyed")
        stopForegroundNotification()
        service = null
    }

    private fun createServiceNotification(useAutoStartDescription: Boolean = false): Notification? {
        val pendingIntent = NavDeepLinkBuilder(context)
            .setComponentName(MainActivity::class.java)
            .setGraph(R.navigation.fragments_graph)
            .setDestination(R.id.navigation_devices)
            .createPendingIntent()

        serviceNotification =
            NotificationCompat.Builder(context, Texts.get("notification_channel_service_id"))
                .setContentTitle(Texts.get("service_name"))
                .setContentText(
                    if (useAutoStartDescription) Texts.get("service_auto_start_description") else Texts.get(
                        "service_description"
                    )
                )
                .setSmallIcon(R.drawable.ic_linhome_icon)
                .setContentIntent(pendingIntent)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setOngoing(true)
                .setColor(ContextCompat.getColor(context, R.color.color_a))
                .build()
        return serviceNotification;
    }

    /* Call related */

    private fun getNotifiableForCall(call: Call): Notifiable {
        val address = call.remoteAddress.asStringUriOnly()
        var notifiable: Notifiable? = callNotificationsMap[address]
        if (notifiable == null) {
            notifiable = Notifiable(lastNotificationId)
            lastNotificationId += 1
            callNotificationsMap[address] = notifiable
        }
        return notifiable
    }


    private fun fillIncomingRemoteViewsForCall(call: Call, hasSnapShot: Boolean): RemoteViews {
        val device =  DeviceStore.findDeviceByAddress(call.remoteAddress)
        val displayName = device?.name ?: call.remoteAddress.username
        val remoteView =
            if (hasSnapShot)
                RemoteViews(
                    context.packageName,
                    R.layout.call_incoming_notification_content_with_snapshot
                )
            else
                RemoteViews(context.packageName, R.layout.call_incoming_notification_content)

        remoteView.setTextViewText(R.id.caller, displayName)


        val hasVideo = call.remoteParams?.let {
            it.isVideoEnabled
        } ?: false

        remoteView.setTextViewText(
            R.id.incoming_call_info,
            Texts.get(if (hasVideo) "notif_incoming_call_video" else "notif_incoming_call_audio")
        )

        val awt = AppWidgetTarget(
            context.applicationContext,
            R.id.device_type,
            remoteView,
            if (hasSnapShot) 1 else 2
        )

        Glide.with(context.applicationContext).asBitmap().load(device?.let { device ->
            device.typeIconAsBitmap?.let {
                it
            }
        } ?: DeviceTypes.defaultTypeIconAsBitmap).into(awt)


        return remoteView
    }

    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    private fun displayIncomingCallNotification(call: Call, useAsForeground: Boolean = false) {
        if (LinhomeApplication.someActivityRunning) {
            Log.i("[Notifications Manager] App is in foreground, skipping incoming call notification")
            return
        }

        val notifiable = getNotifiableForCall(call)
        val displayName =
            DeviceStore.findDeviceByAddress(call.remoteAddress)?.name ?: call.remoteAddress.username

        val incomingCallNotificationIntent = Intent(context, CallIncomingActivity::class.java)
        incomingCallNotificationIntent.putExtra("callId", call.callLog.callId)
        incomingCallNotificationIntent.putExtra("closeAppUponCallFinish",true)
        incomingCallNotificationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            incomingCallNotificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )


        val hasVideo = call.remoteParams?.let {
            it.isVideoEnabled
        } ?: false

        val declineAction = getCallDeclineAction(notifiable.notificationId)

        val acceptPendingIntent = if (!coreContext.gsmCallActive()) {
            val notificationTrampolineActivityIntent =
                Intent(context.applicationContext, MainActivity::class.java)
            notificationTrampolineActivityIntent.putExtra("acceptCall", true)
            TaskStackBuilder.create(context).run {
                addNextIntentWithParentStack(notificationTrampolineActivityIntent)
                getPendingIntent(
                    0, PendingIntent.FLAG_UPDATE_CURRENT or
                            PendingIntent.FLAG_IMMUTABLE
                )
            }
        } else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Use CallStyle on API 31+ for proper system handling on lock screen
            val caller = androidx.core.app.Person.Builder()
                .setName(displayName)
                .setImportant(true)
                .build()

            val callStyle = NotificationCompat.CallStyle.forIncomingCall(
                caller,
                declineAction.actionIntent!!,
                acceptPendingIntent ?: pendingIntent
            )

            notificationBuilder =
                NotificationCompat.Builder(context, Texts.get("notification_channel_incoming_call_id"))
                    .setStyle(callStyle)
                    .setSmallIcon(R.drawable.notification_phone)
                    .setContentIntent(pendingIntent)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setWhen(System.currentTimeMillis())
                    .setAutoCancel(false)
                    .setShowWhen(true)
                    .setOngoing(true)
                    .setColor(Color.WHITE)
                    .setFullScreenIntent(pendingIntent, true)
        } else {
            notificationBuilder =
                NotificationCompat.Builder(context, Texts.get("notification_channel_incoming_call_id"))
                    .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                    .setSmallIcon(R.drawable.notification_phone)
                    .setContentTitle(displayName)
                    .setContentText(Texts.get(if (hasVideo) "notif_incoming_call_video" else "notif_incoming_call_audio"))
                    .setContentIntent(pendingIntent)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setWhen(System.currentTimeMillis())
                    .setAutoCancel(false)
                    .setShowWhen(true)
                    .setOngoing(true)
                    .setColor(ContextCompat.getColor(context, R.color.color_a))
                    .setFullScreenIntent(pendingIntent, true)
                    .addAction(declineAction)
                    .setCustomContentView(fillIncomingRemoteViewsForCall(call, false))
                    .setCustomBigContentView(fillIncomingRemoteViewsForCall(call, false))

            if (acceptPendingIntent != null) {
                notificationBuilder.addAction(R.drawable.notification_phone, Texts.get("call_button_accept"), acceptPendingIntent)
            }
        }

        val notification = notificationBuilder.build()

        if (!LinhomeApplication.someActivityRunning)
            notify(notifiable.notificationId, notification)


        if (useAsForeground) {
            startForeground(notifiable.notificationId, notification, false)
        }

        val fakeTextureView = TextureView(LinhomeApplication.instance.applicationContext)
        coreContext.core.nativeVideoWindowId = fakeTextureView
        if (!incomingCallsSnapshotJobs.containsKey(call)) {
            call.addListener(callListener)
            incomingCallsSnapshotJobs[call] = null
        }
        GlobalScope.launch(context = Dispatchers.Main) {
            if (!incomingCallsSnapshotJobs.containsKey(call))
                return@launch
            call.extendedAcceptEarlyMedia()
            scheduleSnapShots(call)
        }

    }


    private fun scheduleSnapShots(call: Call) {
        if (!incomingCallsSnapshotJobs.containsKey(call))
            return
        incomingCallsSnapshotJobs[call]?.cancel()
        incomingCallsSnapshotJobs[call] = GlobalScope.launch(context = Dispatchers.Main) {
            while (isActive) {
                delay(1000)
                if (!incomingCallsSnapshotJobs.containsKey(call))
                    break
                when (call.state) {
                    Call.State.IncomingEarlyMedia -> call.requestNotifyNextVideoFrameDecoded()
                    Call.State.IncomingReceived -> {}
                    else -> break
                }
            }
        }
    }

    private fun stopSnapShots(call: Call) {
        if (!incomingCallsSnapshotJobs.containsKey(call))
            return
        incomingCallsSnapshotJobs.remove(call)?.cancel()
        call.removeListener(callListener)
    }

    private fun stopAllSnapShots() {
        incomingCallsSnapshotJobs.values.forEach { it?.cancel() }
        incomingCallsSnapshotJobs.clear()
    }

    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    fun displayMissedCallNotification(call: Call) {
        val missedCallCount: Int = call.core.missedCallsCount
        val body: String
        if (missedCallCount > 1) {
            body = Texts.get("notif_missed_calls", missedCallCount.toString())
            Log.i("[Notifications Manager] Updating missed calls notification count to $missedCallCount")
        } else {
            val name = DeviceStore.findDeviceByAddress(call.remoteAddress)?.name
                ?: call.remoteAddress.username
            body = Texts.get("notif_missed_call", name?:"device")
            Log.i("[Notifications Manager] Creating missed call notification")
        }

        val pendingIntent = NavDeepLinkBuilder(context)
            .setComponentName(MainActivity::class.java)
            .setGraph(R.navigation.fragments_graph)
            .setDestination(R.id.navigation_history)
            .createPendingIntent()

        val notification = NotificationCompat.Builder(
            context, Texts.get("notification_channel_incoming_call_id")
        )
            .setContentTitle(Texts.get("notif_missed_call_title"))
            .setContentText(body)
            .setSmallIcon(R.drawable.notification_missed)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setNumber(coreContext.core.missedCount())
            .setColor(Theme.getColor("color_s"))
            .build()
        notify(MISSED_CALLS_NOTIF_ID, notification)
    }

    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    fun displayElsewhere(call: Call, declined: Boolean) {

        val pendingIntent = NavDeepLinkBuilder(context)
            .setComponentName(MainActivity::class.java)
            .setGraph(R.navigation.fragments_graph)
            .setDestination(R.id.navigation_history)
            .createPendingIntent()

        val notification = NotificationCompat.Builder(
            context, Texts.get("notification_channel_incoming_call_id")
        )
            .setContentTitle(Texts.get(if (declined) "notif_declined_elsewhere_call_title" else "notif_accepted_elsewhere_call_title"))
            .setSmallIcon((if (declined) R.drawable.notification_decline else R.drawable.notification_phone))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setNumber(coreContext.core.missedCount())
            .setColor(Theme.getColor("color_s"))
            .build()
        notify(MISSED_CALLS_NOTIF_ID, notification)
    }

    fun dismissMissedCallNotification() {
        cancel(MISSED_CALLS_NOTIF_ID)
    }

    @RequiresPermission("android.permission.POST_NOTIFICATIONS")
    fun displayCallNotification(call: Call, useAsForeground: Boolean = false) {
        val notifiable = getNotifiableForCall(call)

        val stringResourceId: String
        val iconResourceId: Int
        val callActivity: Class<*>
        when (call.state) {
            Call.State.OutgoingRinging, Call.State.OutgoingProgress, Call.State.OutgoingInit, Call.State.OutgoingEarlyMedia -> {
                callActivity = CallOutgoingActivity::class.java
                stringResourceId = Texts.get("notif_outgoing_call")
                iconResourceId = R.drawable.notification_phone
            }
            else -> {
                callActivity = CallInProgressActivity::class.java
                stringResourceId = Texts.get("notif_in_call")
                iconResourceId = R.drawable.notification_phone
            }
        }

        val callNotificationIntent = Intent(context, callActivity)
        callNotificationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            callNotificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )


        val notification = NotificationCompat.Builder(
            context, Texts.get("notification_channel_service_id")
        )
            .setContentTitle(
                DeviceStore.findDeviceByAddress(call.remoteAddress)?.name
                    ?: call.remoteAddress.username
            )
            .setContentText(stringResourceId)
            .setSmallIcon(iconResourceId)
            .setAutoCancel(false)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOngoing(true)
            .setColor(Theme.getColor("color_s"))
            .addAction(getCallDeclineAction(notifiable.notificationId))
            .build()
        notify(notifiable.notificationId, notification)

        if (useAsForeground) {
            startForeground(notifiable.notificationId, notification, false)
        }
    }

    private fun dismissCallNotification(call: Call) {
        val address = call.remoteAddress?.asStringUriOnly()
        val notifiable: Notifiable? = callNotificationsMap[address]
        if (notifiable != null) {
            cancel(notifiable.notificationId)
            callNotificationsMap.remove(address)
        }
    }


    /* Notifications actions */

    private fun getCallDeclineAction(callId: Int): NotificationCompat.Action {
        val hangupIntent = Intent(context, NotificationBroadcastReceiver::class.java)
        hangupIntent.action = INTENT_HANGUP_CALL_NOTIF_ACTION
        hangupIntent.putExtra(INTENT_NOTIF_ID, callId)

        val hangupPendingIntent = PendingIntent.getBroadcast(
            context, callId, hangupIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Action.Builder(
            R.drawable.notification_decline,
            Texts.get("call_button_decline"),
            hangupPendingIntent
        ).build()
    }


}
