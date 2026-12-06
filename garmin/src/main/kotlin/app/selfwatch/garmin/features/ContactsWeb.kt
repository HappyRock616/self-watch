/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.features

import app.selfwatch.garmin.pb.proto.ContactsProto
import java.net.URI
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

/**
 * Contacts on the watch: the watch asks Garmin's contacts web address for its contact list; Self Watch answers
 * on the phone with the contacts the user picked (protobuf body), and the request never leaves the phone.
 *
 * Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/ContactsInterceptor.java (connectapi.garmin.com
 * or .cn, path /device-gateway/usercontact/, only /contacts with accept application/octet-stream, random ids, the
 * same unk* values, a "SELF" contact with the user's name)
 */
public class ContactsWeb(
    private val extras: PhoneExtras,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()

    /** True for the watch's contacts web address. */
    public fun supports(url: String): Boolean {
        val u = parse(url) ?: return false
        return (u.host == HOST || u.host == HOST_CN) && (u.rawPath ?: "").startsWith(PREFIX)
    }

    /**
     * The protobuf answer to [url], or null (then the request is refused like any other Garmin request) when the
     * path or the accepted content type is not the one the reference answers.
     */
    public suspend fun answer(url: String, accept: String?): ByteArray? {
        val u = parse(url) ?: return null
        if (u.rawPath != PATH) return null
        if (accept != CONTENT_TYPE) return null
        val now = nowMs()
        val out = ContactsProto.Response.newBuilder()
        for (c in extras.contacts()) {
            if (c.name.isBlank() || c.number.isBlank()) continue
            out.addContact(
                ContactsProto.Contact.newBuilder()
                    .setId(randomHex(32).uppercase(Locale.ROOT))
                    .setFullName(c.name)
                    .setFirstName(c.name)
                    .setLastName("")
                    .addPhone(
                        ContactsProto.Phone.newBuilder()
                            .setNumber(c.number)
                            .setUnk2(1).setUnk3(1).setUnk4(0)
                            .setUnk5(random.nextInt(65_535) + 65_535)
                            .setUnk6(0).setUnk7(0).setUnk8("").setUnk9(1)
                            .setId(UUID.randomUUID().toString())
                            .setUnk11(1)
                            .addUnk12(ContactsProto.Unk12.newBuilder().setUnk1(1).setUnk2(5))
                            .addUnk12(ContactsProto.Unk12.newBuilder().setUnk1(2).setUnk2(5)),
                    )
                    .setUnk8(0).setUnk9(0)
                    .setUpdateTime(now)
                    .setUnk12(0).setUnk21(0),
            )
        }
        val name = extras.ownerName().orEmpty()
        out.setSelf(
            ContactsProto.Contact.newBuilder()
                .setId("SELF")
                .setFullName(name)
                .setFirstName(name)
                .setLastName("")
                .setUnk7("").setUnk8(0).setUnk9(0).setUnk10(0).setUnk12(0).setUnk21(0)
                .setUpdateTime(now),
        )
        return out.build().toByteArray()
    }

    private fun randomHex(n: Int): String = buildString(n) {
        while (length < n) append(Integer.toHexString(random.nextInt()))
    }.substring(0, n)

    /** Constants. */
    public companion object {
        private const val HOST = "connectapi.garmin.com"
        private const val HOST_CN = "connectapi.garmin.cn"
        private const val PREFIX = "/device-gateway/usercontact/"
        private const val PATH = "/device-gateway/usercontact/contacts"

        /** The only content type answered (and the answer's type). */
        public const val CONTENT_TYPE: String = "application/octet-stream"

        private fun parse(url: String): URI? = try {
            URI(url)
        } catch (_: java.net.URISyntaxException) {
            null
        }
    }
}
