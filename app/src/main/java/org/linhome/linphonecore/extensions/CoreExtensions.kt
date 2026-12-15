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

package org.linhome.linphonecore.extensions

import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.store.HistoryEventStore
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.CallLog
import org.linphone.core.Core
import org.linphone.core.ProxyConfig
import org.linphone.core.tools.Log

val Core.firstProxyConfig: ProxyConfig?
    get() {
        return if (proxyConfigList.size > 0) proxyConfigList.get(0) else null
    }

fun Core.forceEarpieceAudioRoute(call: Call? = null): Boolean {
    return routeOutputAudioTo(call, AudioDevice.Type.Earpiece)
}

fun Core.forceSpeakerAudioRoute(call: Call? = null): Boolean {
    return routeOutputAudioTo(call, AudioDevice.Type.Speaker)
}

fun Core.forceBluetoothAudioRoute(call: Call? = null): Boolean {
    return routeOutputAudioTo(call, AudioDevice.Type.Bluetooth)
}

private fun Core.routeOutputAudioTo(call: Call?, type: AudioDevice.Type): Boolean {
    val targetCall = call?.takeIf { it.state != Call.State.End && it.state != Call.State.Released && it.state != Call.State.Error }
        ?: currentCall
        ?: calls.firstOrNull()
    val preferredDriver = (targetCall?.outputAudioDevice ?: outputAudioDevice ?: defaultOutputAudioDevice)?.driverName
    val candidates = extendedAudioDevices.filter {
        it.type == type && it.hasCapability(AudioDevice.Capabilities.CapabilityPlay)
    }
    val audioDevice = candidates.firstOrNull { it.driverName == preferredDriver } ?: candidates.firstOrNull()
    if (audioDevice == null) {
        Log.e("[Call] Couldn't find output audio device of type [$type]")
        return false
    }
    if (targetCall != null) {
        Log.i("[Call] Routing call audio to [${audioDevice.type}] [${audioDevice.deviceName}] (${audioDevice.driverName})")
        targetCall.outputAudioDevice = audioDevice
    } else {
        Log.i("[Call] No call, setting core output audio device to [${audioDevice.type}] [${audioDevice.deviceName}] (${audioDevice.driverName})")
        outputAudioDevice = audioDevice
    }
    return true
}


fun Core.callLogsWithNonEmptyCallId(): ArrayList<CallLog> {
    return (coreContext.core.callLogs.toCollection(ArrayList()) as ArrayList<CallLog>).filterNot { it.callId == null } as ArrayList<CallLog>
}


fun Core.missedCount(): Int {
    var count = 0
    coreContext.core.callLogsWithNonEmptyCallId().forEach {
        if (it.isNew())
            count++
    }
    return count
}


fun Core.cleanHistory() {
    coreContext.core.callLogs.forEach {
        if (it.callId != null)
            HistoryEventStore.removeHistoryEventByCallId(it.callId!!)
        coreContext.core.removeCallLog(it)
    }
}


