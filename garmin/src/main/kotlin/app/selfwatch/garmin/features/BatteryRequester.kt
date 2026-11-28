/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.gfdi.GfdiMessage
import app.selfwatch.garmin.pb.ProtobufService
import app.selfwatch.garmin.pb.proto.DeviceStatusProto
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.garmin.session.GarminSessionContext
import app.selfwatch.garmin.session.GfdiHandler
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.result.Outcome

/**
 * Asks the watch for its battery level over protobuf when the connection is READY and when each sync starts. The
 * answer (a battery status response) becomes a battery event in `CorePbHandler`. One small message, no polling.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/GarminSupport.java:1136 (on connect, after SYNC_READY),
 * 709-711 (on each sync; commit a0211f570 "Request battery update on sync"), 1367-1376 (requestBatteryUpdate:
 * DeviceStatusService.remote_device_battery_status_request, sent without waiting for the answer)
 */
public class BatteryRequester(private val protobuf: ProtobufService) : GfdiHandler {
    override suspend fun handle(m: GfdiMessage, session: GarminSessionContext): Boolean = false

    override suspend fun onReady(session: GarminSessionContext): Unit = request(session)

    override suspend fun onSync(session: GarminSessionContext): Unit = request(session)

    private suspend fun request(session: GarminSessionContext) {
        val r = protobuf.send(session, REQUEST)
        if (r is Outcome.Fail) SwLog.i(TAG, "battery request not sent: ${r.error}")
    }

    private companion object {
        const val TAG = "garmin.battery"
        val REQUEST: Smart = Smart.newBuilder()
            .setDeviceStatusService(
                DeviceStatusProto.DeviceStatusService.newBuilder()
                    .setBatteryStatusRequest(DeviceStatusProto.BatteryStatusRequest.getDefaultInstance()),
            ).build()
    }
}
