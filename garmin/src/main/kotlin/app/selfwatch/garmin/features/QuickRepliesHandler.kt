/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.pb.PbHandler
import app.selfwatch.garmin.pb.PbResult
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.garmin.pb.proto.SmsNotificationProto
import app.selfwatch.model.log.SwLog

/**
 * Quick replies: answers the watch's canned list request with the user's message replies and call decline texts.
 * A reply chosen on the watch comes back as a notification reply action (NotificationsHandler), which the phone
 * sends through the app's own reply action, so no SMS permission is needed. Requests to send an SMS to a number
 * are left unhandled, as the reference does.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/ProtocolBufferHandler.java processProtobufSmsNotificationMessage
 * and populateCannedListTypeMap (SMS_MESSAGE_RESPONSE ← canned replies, PHONE_CALL_RESPONSE ← call dismiss
 * messages, other types skipped, status GENERIC_ERROR when no requested list has entries)
 */
public class QuickRepliesHandler(private val extras: PhoneExtras) {

    /** Takes the SMS notification service's canned list request. */
    public val pb: PbHandler = PbHandler { smart, isResponse, _ ->
        if (isResponse || !smart.hasSmsNotificationService()) return@PbHandler null
        val sms = smart.smsNotificationService
        if (!sms.hasSmsCannedListRequest()) return@PbHandler null
        PbResult.Reply(answer(sms.smsCannedListRequest))
    }

    /** The answer to [req]. */
    public suspend fun answer(req: SmsNotificationProto.SmsCannedListRequest): Smart {
        val b = SmsNotificationProto.SmsCannedListResponse.newBuilder()
            .setStatus(SmsNotificationProto.SmsCannedListResponse.ResponseStatus.SUCCESS)
        var found = false
        for (type in req.requestedTypesList) {
            val list = when (type) {
                SmsNotificationProto.CannedListType.SMS_MESSAGE_RESPONSE -> CannedReplies.MESSAGES
                SmsNotificationProto.CannedListType.PHONE_CALL_RESPONSE -> CannedReplies.CALLS
                else -> null
            } ?: continue
            val replies = extras.cannedReplies(list).map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_REPLIES)
            if (replies.isEmpty()) continue
            found = true
            b.addLists(SmsNotificationProto.SmsCannedList.newBuilder().setType(type).addAllResponses(replies))
        }
        if (!found) b.status = SmsNotificationProto.SmsCannedListResponse.ResponseStatus.GENERIC_ERROR
        SwLog.i(TAG, "quick replies: ${b.listsCount} lists for ${req.requestedTypesList}")
        return Smart.newBuilder()
            .setSmsNotificationService(SmsNotificationProto.SmsNotificationService.newBuilder().setSmsCannedListResponse(b))
            .build()
    }

    /** Limits. */
    public companion object {
        private const val TAG = "garmin.replies"

        /** Replies per list (the reference's settings hold 16). */
        public const val MAX_REPLIES: Int = 16
    }
}
