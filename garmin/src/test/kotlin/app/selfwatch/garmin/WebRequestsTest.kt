/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.selfwatch.garmin

import app.selfwatch.garmin.FeatureRig.Companion.settle
import app.selfwatch.garmin.FeatureRig.Companion.withRig
import app.selfwatch.garmin.appmsg.CiqCodec
import app.selfwatch.garmin.features.OauthWeb
import app.selfwatch.garmin.features.WebRequestHandler
import app.selfwatch.garmin.gfdi.FeatureReplies
import app.selfwatch.garmin.gfdi.GfdiId
import app.selfwatch.garmin.pb.proto.DataTransferProto
import app.selfwatch.garmin.pb.proto.HttpProto
import app.selfwatch.garmin.pb.proto.SmartProto.Smart
import app.selfwatch.garmin.session.GarminConfig
import app.selfwatch.garmin.session.GarminCapability
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.SwError
import app.selfwatch.model.time.Day
import app.selfwatch.model.watch.CiqValue
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WatchEvent
import app.selfwatch.model.watch.WeatherCondition
import app.selfwatch.model.watch.WeatherDay
import app.selfwatch.model.watch.WeatherNow
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/** Scripted FakeWatch flows for watch-app web requests and the data transfer service (A23). */
class WebRequestsTest {
    private val web = setOf(GarminCapability.CONNECTIQ_HTTP)

    private fun ciq(v: CiqValue) = ByteString.copyFrom(CiqCodec.encode(v))

    private fun webRequest(
        url: String = "http://127.0.0.1:8080/tcs/status",
        method: HttpProto.HttpMethod = HttpProto.HttpMethod.POST,
        headers: CiqValue? = CiqValue.Dict(mapOf(CiqValue.Str("Content-Type") to CiqValue.Num(1))),
        body: CiqValue? = CiqValue.Dict(mapOf(CiqValue.Str("boat") to CiqValue.Str("Pixie"), CiqValue.Str("knots") to CiqValue.Dbl(6.5))),
        maxLen: Int? = 2_000,
        type: HttpProto.ResponseType? = null,
        includeHeaders: Boolean = false,
    ): Smart {
        val r = HttpProto.WebRequest.newBuilder().setUrl(url).setHttpMethod(method).setIncludeHttpHeaderFieldsInResponse(includeHeaders)
        headers?.let { r.setHttpHeaderFields(ciq(it)) }
        body?.let { r.setHttpBody(ciq(it)) }
        maxLen?.let { r.setMaxResponseLength(it) }
        type?.let { r.setResponseType(it) }
        return Smart.newBuilder().setConnectIqHttpService(HttpProto.HttpService.newBuilder().setConnectIqHttpRequest(r)).build()
    }

    private fun rawRequest(url: String, xfer: Boolean = false, headers: Map<String, String> = emptyMap(), maxSize: Int? = null): Smart {
        val r = HttpProto.RawResourceRequest.newBuilder().setUrl(url).setMethod(HttpProto.HttpMethod.GET).setUseDataXfer(xfer)
        for ((k, v) in headers) r.addHeaders(HttpProto.HttpHeader.newBuilder().setKey(k).setValue(v))
        maxSize?.let { r.setMaxSize(it) }
        return Smart.newBuilder().setConnectIqHttpService(HttpProto.HttpService.newBuilder().setRawResourceRequest(r)).build()
    }

    private suspend fun TestScope.ask(r: FeatureRig, smart: Smart, pbId: Int): WatchEvent.WebRequest {
        r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, pbId, smart.toByteArray())
        settle()
        return r.events.filterIsInstance<WatchEvent.WebRequest>().last()
    }

    private fun answerTo(r: FeatureRig, pbId: Int): HttpProto.HttpService = r.pbResponses().last { it.first == pbId }.second.connectIqHttpService

    @Test
    fun localWebRequestRoundTrip() = runTest {
        withRig(web) { r ->
            val req = ask(r, webRequest(includeHeaders = true), 300)
            assertEquals("http://127.0.0.1:8080/tcs/status", req.url)
            assertEquals("POST", req.method)
            assertNull(req.appUuid)
            assertEquals(mapOf("Content-Type" to "application/json"), req.headers)
            assertEquals("""{"boat":"Pixie","knots":6.5}""", String(req.body!!, Charsets.UTF_8))
            // The chunk was accepted ("kept"); the answer follows later.
            assertTrue(r.pbStatuses().last().isOk)
            assertTrue(r.pbResponses().isEmpty())
            assertEquals(1, r.features.web.pendingCount)

            val body = """{"ok":true,"marks":[1,2.5,"C"],"wind":{"dir":270}}"""
            assertEquals(Outcome.Ok(Unit), r.driver.send(WatchCommand.WebResponse(req.requestId, 200, body.toByteArray(), "application/json; charset=utf-8")))
            settle()
            val resp = answerTo(r, 300).connectIqHttpResponse
            assertEquals(HttpProto.WebResponse.Status.OK, resp.status)
            assertEquals(200, resp.httpStatusCode)
            assertEquals(0, resp.inflatedSize)
            val expected = CiqValue.Dict(
                linkedMapOf(
                    CiqValue.Str("ok") to CiqValue.Bool(true),
                    CiqValue.Str("marks") to CiqValue.Arr(listOf(CiqValue.Num(1), CiqValue.Dbl(2.5), CiqValue.Str("C"))),
                    CiqValue.Str("wind") to CiqValue.Dict(mapOf(CiqValue.Str("dir") to CiqValue.Num(270))),
                ),
            )
            assertEquals(Outcome.Ok(expected), CiqCodec.decode(resp.httpBody.toByteArray()))
            assertEquals(
                Outcome.Ok(CiqValue.Dict(mapOf(CiqValue.Str("Content-Type") to CiqValue.Str("application/json; charset=utf-8")))),
                CiqCodec.decode(resp.httpHeaderFields.toByteArray()),
            )
            assertEquals(0, r.features.web.pendingCount)
            // A second answer to the same request is refused.
            val again = r.driver.send(WatchCommand.WebResponse(req.requestId, 200, ByteArray(0), null))
            assertTrue((again as Outcome.Fail).error is SwError.BadInput)
        }
    }

    @Test
    fun formEncodedBodyAndDefaultMethod() = runTest {
        withRig(web) { r ->
            val req = ask(
                r,
                webRequest(
                    method = HttpProto.HttpMethod.UNKNOWN,
                    headers = CiqValue.Dict(mapOf(CiqValue.Str("Content-Type") to CiqValue.Str("0"), CiqValue.Str("X-N") to CiqValue.Num(5))),
                    body = CiqValue.Dict(linkedMapOf(CiqValue.Str("q") to CiqValue.Str("a b&c"), CiqValue.Str("n") to CiqValue.Num(2))),
                ),
                301,
            )
            assertEquals("GET", req.method)
            assertEquals(mapOf("Content-Type" to "application/x-www-form-urlencoded", "X-N" to "5"), req.headers)
            assertEquals("q=a+b%26c&n=2", String(req.body!!, Charsets.UTF_8))
        }
    }

    @Test
    fun errorStatusesOversizeAndBadBodies() = runTest {
        withRig(web) { r ->
            suspend fun TestScope.statusFor(pbId: Int, smart: Smart, resp: (Int) -> WatchCommand.WebResponse): HttpProto.WebResponse {
                val req = ask(r, smart, pbId)
                assertEquals(Outcome.Ok(Unit), r.driver.send(resp(req.requestId)))
                settle()
                return answerTo(r, pbId).connectIqHttpResponse
            }
            val tooBig = statusFor(310, webRequest(maxLen = 100)) { WatchCommand.WebResponse(it, 200, ByteArray(101) { 'a'.code.toByte() }, "text/plain") }
            assertEquals(HttpProto.WebResponse.Status.NETWORK_RESPONSE_TOO_LARGE, tooBig.status)
            assertEquals(0, tooBig.httpStatusCode)
            // No max_response_length: Self Watch's default limit applies.
            val defaultLimit = statusFor(311, webRequest(maxLen = null, type = HttpProto.ResponseType.PLAIN_TEXT)) {
                WatchCommand.WebResponse(it, 200, ByteArray(WebRequestHandler.DEFAULT_MAX_RESPONSE + 1), "text/plain")
            }
            assertEquals(HttpProto.WebResponse.Status.NETWORK_RESPONSE_TOO_LARGE, defaultLimit.status)
            val offline = statusFor(312, webRequest()) { WatchCommand.WebResponse(it, WebRequestHandler.STATUS_NETWORK_ERROR, ByteArray(0), null) }
            assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, offline.status)
            val blocked = statusFor(313, webRequest()) { WatchCommand.WebResponse(it, WebRequestHandler.STATUS_FAILED, ByteArray(0), null) }
            assertEquals(HttpProto.WebResponse.Status.UNKNOWN, blocked.status)
            // The service's specific Connect IQ errors (-n) reach the watch as status n.
            val insecure = statusFor(317, webRequest()) { WatchCommand.WebResponse(it, -1001, ByteArray(0), null) }
            assertEquals(HttpProto.WebResponse.Status.INSECURE_REQUEST, insecure.status)
            val notJson = statusFor(314, webRequest()) { WatchCommand.WebResponse(it, 404, "Not found".toByteArray(), "text/html") }
            assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_BODY_IN_NETWORK_RESPONSE, notJson.status)
            assertEquals(404, notJson.httpStatusCode)
            val badJson = statusFor(315, webRequest()) { WatchCommand.WebResponse(it, 200, "{oops".toByteArray(), "application/json") }
            assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_BODY_IN_NETWORK_RESPONSE, badJson.status)
            assertEquals(0, badJson.httpStatusCode)
            val text = statusFor(316, webRequest(type = HttpProto.ResponseType.PLAIN_TEXT)) { WatchCommand.WebResponse(it, 500, "busy".toByteArray(), "text/plain") }
            assertEquals(HttpProto.WebResponse.Status.OK, text.status)
            assertEquals(500, text.httpStatusCode)
            assertEquals(Outcome.Ok(CiqValue.Str("busy")), CiqCodec.decode(text.httpBody.toByteArray()))
            assertTrue(!text.hasHttpHeaderFields())
        }
    }

    @Test
    fun unansweredRequestTimesOut() = runTest {
        withRig(web, webTimeoutMs = 20_000) { r ->
            val req = ask(r, webRequest(), 320)
            settle(25_000)
            assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 320).connectIqHttpResponse.status)
            assertEquals(0, r.features.web.pendingCount)
            val late = r.driver.send(WatchCommand.WebResponse(req.requestId, 200, ByteArray(0), null))
            assertTrue((late as Outcome.Fail).error is SwError.BadInput)
        }
    }

    @Test
    fun largeAnswerIsSentInProtobufChunks() = runTest {
        withRig(web, maxPacket = 90) { r ->
            val req = ask(r, webRequest(type = HttpProto.ResponseType.PLAIN_TEXT), 330)
            val text = "x".repeat(1_500)
            assertEquals(Outcome.Ok(Unit), r.driver.send(WatchCommand.WebResponse(req.requestId, 200, text.toByteArray(), "text/plain")))
            settle()
            assertEquals(Outcome.Ok(CiqValue.Str(text)), CiqCodec.decode(answerTo(r, 330).connectIqHttpResponse.httpBody.toByteArray()))
            val chunks = r.sent().filterIsInstance<app.selfwatch.garmin.gfdi.ProtobufPacket>().filter { it.id == GfdiId.PROTOBUF_RESPONSE && it.requestId == 330 }
            assertTrue(chunks.size > 10)
        }
    }

    @Test
    fun rawRequestWithDataTransferEphemerisMarkAndGzip() = runTest {
        withRig(setOf(GarminCapability.HTTP_RAW_RESOURCE_REQUEST)) { r ->
            val url = "https://api.gcs.garmin.com/ephemeris/cpe/sony/lle?coverage=WEEKS_1"
            val req = ask(r, rawRequest(url, xfer = true, headers = mapOf("Accept" to "application/octet-stream")), 340)
            assertEquals(url, req.url)
            assertEquals("1", req.headers[WebRequestHandler.EPHEMERIS_HEADER])
            assertEquals("application/octet-stream", req.headers["accept"])
            val file = ByteArray(5_000) { (it * 31).toByte() }
            assertEquals(Outcome.Ok(Unit), r.driver.send(WatchCommand.WebResponse(req.requestId, 200, file, "application/octet-stream")))
            settle()
            val raw = answerTo(r, 340).rawResourceResponse
            assertEquals(HttpProto.RawResourceResponse.Status.OK, raw.status)
            assertEquals(200, raw.httpStatusCode)
            assertEquals(5_000, raw.xferData.size)
            assertTrue(raw.resourceData.isEmpty)
            // The watch pulls the data in pieces.
            val got = ByteArrayOutputStream()
            var pb = 400
            while (got.size() < file.size) {
                val dl = Smart.newBuilder().setDataTransferService(
                    DataTransferProto.DataTransferService.newBuilder().setDataDownloadRequest(
                        DataTransferProto.DataDownloadRequest.newBuilder().setId(raw.xferData.id).setOffset(got.size()).setMaxChunkSize(1_200),
                    ),
                ).build()
                r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, pb, dl.toByteArray())
                settle()
                val d = r.pbResponses().last { it.first == pb }.second.dataTransferService.dataDownloadResponse
                assertEquals(DataTransferProto.DataDownloadResponse.Status.SUCCESS, d.status)
                assertEquals(got.size(), d.offset)
                assertTrue(d.payload.size() <= 1_200)
                got.write(d.payload.toByteArray())
                pb++
            }
            assertArrayEquals(file, got.toByteArray())
            suspend fun download(id: Int, offset: Int): DataTransferProto.DataDownloadResponse.Status {
                val dl = Smart.newBuilder().setDataTransferService(
                    DataTransferProto.DataTransferService.newBuilder().setDataDownloadRequest(
                        DataTransferProto.DataDownloadRequest.newBuilder().setId(id).setOffset(offset),
                    ),
                ).build()
                r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, pb, dl.toByteArray())
                settle()
                return r.pbResponses().last { it.first == pb++ }.second.dataTransferService.dataDownloadResponse.status
            }
            assertEquals(DataTransferProto.DataDownloadResponse.Status.INVALID_ID, download(raw.xferData.id + 50, 0))
            assertEquals(DataTransferProto.DataDownloadResponse.Status.INVALID_OFFSET, download(raw.xferData.id, 5_000))

            // Inline raw answer, gzip when the watch accepts it.
            val req2 = ask(r, rawRequest("https://example.org/a.json", headers = mapOf("Accept-Encoding" to "gzip")), 350)
            assertTrue(req2.headers[WebRequestHandler.EPHEMERIS_HEADER] == null)
            assertEquals(Outcome.Ok(Unit), r.driver.send(WatchCommand.WebResponse(req2.requestId, 200, "hello hello hello".toByteArray(), "text/plain")))
            settle()
            val raw2 = answerTo(r, 350).rawResourceResponse
            assertEquals("gzip", raw2.headersList.single { it.key == "Content-Encoding" }.value)
            assertEquals("hello hello hello", String(GZIPInputStream(raw2.resourceData.newInput()).readAllBytes()))

            // Over max_size.
            val req3 = ask(r, rawRequest("https://example.org/big", maxSize = 10), 360)
            assertEquals(Outcome.Ok(Unit), r.driver.send(WatchCommand.WebResponse(req3.requestId, 200, ByteArray(11), null)))
            settle()
            assertEquals(HttpProto.RawResourceResponse.Status.FILE_TOO_LARGE, answerTo(r, 360).rawResourceResponse.status)
        }
    }

    @Test
    fun unsupportedRawFormsAreAnsweredAtOnce() = runTest {
        withRig(web) { r ->
            val form = Smart.newBuilder().setConnectIqHttpService(
                HttpProto.HttpService.newBuilder().setRawResourceRequest(
                    HttpProto.RawResourceRequest.newBuilder().setUrl("https://example.org/up").addForms(HttpProto.MultipartForm.newBuilder().setName("f")),
                ),
            ).build()
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 370, form.toByteArray())
            settle()
            assertTrue(r.events.none { it is WatchEvent.WebRequest })
            assertEquals(HttpProto.RawResourceResponse.Status.UNKNOWN, answerTo(r, 370).rawResourceResponse.status)
        }
    }

    @Test
    fun garminServerRequestsAreAnsweredAtOnceWithTimedOut() = runTest {
        // Field capture 2026-11-27: the watch's burst of Garmin requests (weather, app store, push tokens) on every
        // connect went through the app and came back late, one at a time. Gadgetbridge answers them at once, unsent.
        withRig(web) { r ->
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 390, webRequest(url = "https://api.gcs.garmin.com/weather/v2/forecast/day?lat=1", method = HttpProto.HttpMethod.GET, body = null).toByteArray())
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 391, rawRequest("https://services.garmin.com/appsLibraryExternalServices/api").toByteArray())
            settle()
            assertTrue("never sent to the app", r.events.none { it is WatchEvent.WebRequest })
            assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 390).connectIqHttpResponse.status)
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 391).rawResourceResponse.status)
            // GPS help is the exception: it still goes to the app.
            ask(r, rawRequest("https://api.gcs.garmin.com/ephemeris/cpe/sony/lle?coverage=WEEKS_1"), 392)
        }
        assertTrue(WebRequestHandler.isGarminHost("https://cache.dciwx.com/x"))
        assertTrue(!WebRequestHandler.isGarminHost("https://notgarmin.com/x"))
        assertTrue(!WebRequestHandler.isGarminHost("https://example.org/garmin.com"))
    }

    private fun oauthPost(url: String, body: String?): Smart {
        val r = HttpProto.RawResourceRequest.newBuilder().setUrl(url).setMethod(HttpProto.HttpMethod.POST)
        body?.let { r.setRawBody(ByteString.copyFromUtf8(it)) }
        return Smart.newBuilder().setConnectIqHttpService(HttpProto.HttpService.newBuilder().setRawResourceRequest(r)).build()
    }

    private fun json(resp: HttpProto.RawResourceResponse): String {
        val b = resp.resourceData.toByteArray()
        val bytes = if (b.size > 1 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte()) GZIPInputStream(b.inputStream()).readBytes() else b
        return String(bytes, Charsets.UTF_8)
    }

    @Test
    fun signInTokenRequestsGetFakeTokensWhenFakeSignInIsOn() = runTest {
        // Gadgetbridge 37d15e615: without a snake_case answer to connect_exchange the watch re-asks every minute and
        // never asks for weather.
        withRig(web, config = GarminConfig(syncOnConnect = false, fakeAuth = true)) { r ->
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 600, oauthPost("https://connectapi.garmin.com/oauth/connect_exchange/token", "x=1").toByteArray())
            settle() // one at a time: the fake watch keeps one partial protobuf message
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 601, oauthPost("https://connectapi.garmin.com/oauth/refresh_token/token", "grant_type=refresh_token&refresh_token=keepme&client_id=c").toByteArray())
            settle() // one at a time: the fake watch keeps one partial protobuf message
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 602, oauthPost("https://services.garmin.com/oauthTokenExchangeService/connectToIT", null).toByteArray())
            settle() // one at a time: the fake watch keeps one partial protobuf message
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 603, oauthPost("https://connectapi.garmin.com/oauth/unknown", null).toByteArray())
            settle() // one at a time: the fake watch keeps one partial protobuf message
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 604, rawRequest("https://connectapi.garmin.com/oauth/connect_exchange/token").toByteArray()) // GET
            settle() // one at a time: the fake watch keeps one partial protobuf message
            assertTrue("never sent to the app", r.events.none { it is WatchEvent.WebRequest })
            val exchange = answerTo(r, 600).rawResourceResponse
            assertEquals(HttpProto.RawResourceResponse.Status.OK, exchange.status)
            assertEquals(200, exchange.httpStatusCode)
            assertTrue(json(exchange).contains("\"access_token\":\"") && json(exchange).contains("\"token_type\":\"Bearer\""))
            assertTrue(json(answerTo(r, 601).rawResourceResponse).contains("\"refresh_token\":\"keepme\""))
            assertTrue(json(answerTo(r, 602).rawResourceResponse).contains("\"accessToken\":\""))
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 603).rawResourceResponse.status)
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 604).rawResourceResponse.status)
        }
    }

    @Test
    fun signInTokenRequestsTimeOutWhenFakeSignInIsOff() = runTest {
        withRig(web) { r ->
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 610, oauthPost("https://connectapi.garmin.com/oauth/connect_exchange/token", null).toByteArray())
            settle()
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 610).rawResourceResponse.status)
        }
        assertEquals("keepme", OauthWeb.refreshTokenOf("grant_type=refresh_token&refresh_token=keepme"))
        assertEquals(null, OauthWeb.refreshTokenOf("grant_type=refresh_token"))
    }

    // Monday 2026-11-23 in the rig's America/Detroit zone (FeatureRig.T0).
    private val weather = WatchCommand.Weather(
        WeatherNow(FeatureRig.T0, 119, 90, WeatherCondition.PARTLY_CLOUDY, 81, 180, 270, "Ann Arbor"),
        listOf(
            WeatherDay(Day(20261122), 0, 10, WeatherCondition.RAIN, 90), // yesterday: not sent
            WeatherDay(Day(20261123), 15, 92, WeatherCondition.CLOUDY, 20),
            WeatherDay(Day(20261124), -30, 21, WeatherCondition.SNOW, 70),
            WeatherDay(Day(20261125), -45, 4, WeatherCondition.CLEAR, null),
            WeatherDay(Day(20261126), 10, 50, WeatherCondition.CLOUDY, 10),
        ),
    )

    private fun s(v: String) = CiqValue.Str(v)
    private fun dict(vararg e: Pair<String, CiqValue>) = CiqValue.Dict(linkedMapOf(*e.map { s(it.first) to it.second }.toTypedArray()))
    private fun wv(v: CiqValue, units: String) = dict("value" to v, "units" to s(units))
    private fun body(resp: HttpProto.WebResponse): CiqValue = (CiqCodec.decode(resp.httpBody.toByteArray()) as Outcome.Ok).value

    @Test
    fun weatherRequestsAreAnsweredFromTheLatestForecast() = runTest {
        withRig(web) { r ->
            r.features.latestWeather.current = weather
            val get = HttpProto.HttpMethod.GET

            // Current conditions, default units (CELSIUS, METERS_PER_SECOND); unknown values are left out.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 400, webRequest(url = "https://api.gcs.garmin.com/weather/v2/current?lat=42.28&lon=-83.74&provider=dci", method = get, body = null).toByteArray())
            settle()
            val cur = answerTo(r, 400).connectIqHttpResponse
            assertEquals(HttpProto.WebResponse.Status.OK, cur.status)
            assertEquals(200, cur.httpStatusCode)
            val expectedCurrent = dict(
                "epochSeconds" to CiqValue.Num(FeatureRig.T0),
                "temperature" to wv(CiqValue.Num(12), "CELSIUS"), // 11.9 °C → 285 K → 285 - 273
                "description" to s("few clouds"),
                "icon" to CiqValue.Num(8),
                "feelsLikeTemperature" to wv(CiqValue.Num(9), "CELSIUS"),
                "relativeHumidity" to CiqValue.Num(81),
                "wind" to dict("speed" to wv(CiqValue.Dbl(5.0), "METERS_PER_SECOND"), "directionString" to s("W"), "direction" to CiqValue.Num(270)),
                "locationName" to s("Ann Arbor"),
                "pressureChange" to wv(CiqValue.Dbl(0.0), "INCHES_OF_MERCURY"),
            )
            assertEquals(expectedCurrent, body(cur))

            // Daily forecast v2: today (from the current values) plus min(duration, later days) - 1 more.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 401, webRequest(url = "https://api.gcs.garmin.com/weather/v2/forecast/day?lat=42.28&lon=-83.74&duration=3&tempUnit=CELSIUS&provider=dci&speedUnit=KILOMETERS_PER_HOUR", method = get, body = null).toByteArray())
            settle()
            val days = body(answerTo(r, 401).connectIqHttpResponse) as CiqValue.Arr
            assertEquals(3, days.v.size)
            val today = dict(
                "dayOfWeek" to CiqValue.Num(1), // Monday
                "description" to s("few clouds"),
                "summary" to s("few clouds"),
                "high" to wv(CiqValue.Num(9), "CELSIUS"),
                "low" to wv(CiqValue.Num(2), "CELSIUS"),
                "precipProb" to CiqValue.Num(20),
                "icon" to CiqValue.Num(8),
                "wind" to dict("speed" to wv(CiqValue.Dbl(18.0), "KILOMETERS_PER_HOUR"), "directionString" to s("W"), "direction" to CiqValue.Num(270)),
                "humidity" to CiqValue.Num(81),
            )
            assertEquals(today, days.v[0])
            val tuesday = dict(
                "dayOfWeek" to CiqValue.Num(2),
                "description" to s("snow"),
                "summary" to s("snow"),
                "high" to wv(CiqValue.Num(2), "CELSIUS"),
                "low" to wv(CiqValue.Num(-3), "CELSIUS"),
                "precipProb" to CiqValue.Num(70),
                "icon" to CiqValue.Num(38),
                "wind" to dict("speed" to wv(CiqValue.Dbl(0.0), "KILOMETERS_PER_HOUR"), "directionString" to s("N"), "direction" to CiqValue.Num(0)),
            )
            assertEquals(tuesday, days.v[1])
            val wednesday = days.v[2] as CiqValue.Dict
            assertEquals(CiqValue.Num(3), wednesday.v[s("dayOfWeek")])
            assertEquals(CiqValue.Num(5), wednesday.v[s("icon")])
            assertNull("no precipitation known", wednesday.v[s("precipProb")])

            // v1 counts days from Sunday = 1; the default duration is 5, and with 3 later days the reference's
            // min(duration, later days) - 1 gives today + 2.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 402, webRequest(url = "https://api.gcs.garmin.com/weather/v1/forecast/day?lat=42&lon=-83", method = get, body = null).toByteArray())
            settle()
            val v1 = body(answerTo(r, 402).connectIqHttpResponse) as CiqValue.Arr
            assertEquals(listOf(2L, 3L, 4L), v1.v.map { ((it as CiqValue.Dict).v[s("dayOfWeek")] as CiqValue.Num).v })

            // Hourly: Self Watch has no hourly forecast, so the list is empty (the reference with no hourly data).
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 403, webRequest(url = "https://api.gcs.garmin.com/weather/v2/forecast/hour?lat=42&lon=-83&duration=12", method = get, body = null).toByteArray())
            settle()
            assertEquals(CiqValue.Arr(emptyList()), body(answerTo(r, 403).connectIqHttpResponse))

            // Raw request, gzip, Fahrenheit and km/h, through cache.dciwx.com.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 404, rawRequest("https://cache.dciwx.com/weather/v1/current?tempUnit=FAHRENHEIT&speedUnit=KILOMETERS_PER_HOUR", headers = mapOf("Accept-Encoding" to "gzip")).toByteArray())
            settle()
            val raw = answerTo(r, 404).rawResourceResponse
            assertEquals(HttpProto.RawResourceResponse.Status.OK, raw.status)
            assertEquals(200, raw.httpStatusCode)
            assertEquals(mapOf("Content-Type" to "application/json", "Content-Encoding" to "gzip"), raw.headersList.associate { it.key to it.value })
            val text = String(GZIPInputStream(raw.resourceData.newInput()).readAllBytes(), Charsets.UTF_8)
            assertTrue(text, text.startsWith("""{"epochSeconds":${FeatureRig.T0},"temperature":{"value":53.33"""))
            assertTrue(text, text.contains(""""units":"FAHRENHEIT"}"""))
            assertTrue(text, text.contains(""""wind":{"speed":{"value":18.0,"units":"KILOMETERS_PER_HOUR"},"directionString":"W","direction":270}"""))

            // pointWinds: JSON only; no hourly data, so no winds.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 405, webRequest(url = "https://api.gcs.garmin.cn/weather/pointWinds?lat=42.5&lon=-83.25&rspFmt=json", method = get, body = null).toByteArray())
            settle()
            val winds = dict("CcPointWinds" to dict("i" to CiqValue.Num(FeatureRig.T0), "lat" to CiqValue.Dbl(42.5), "lon" to CiqValue.Dbl(-83.25), "W" to CiqValue.Arr(emptyList())))
            assertEquals(winds, body(answerTo(r, 405).connectIqHttpResponse))
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 406, webRequest(url = "https://api.gcs.garmin.com/weather/pointWinds?lat=1&lon=2&rspFmt=pb", method = get, body = null).toByteArray())
            // Unknown weather path, and a weather path on a Garmin host the reference does not intercept.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 407, webRequest(url = "https://api.gcs.garmin.com/weather/v1/calibration/altimeter?lat=1&lon=2", method = get, body = null).toByteArray())
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 408, webRequest(url = "https://services.garmin.com/weather/v2/current", method = get, body = null).toByteArray())
            // A non-weather Garmin path is still refused, weather or not.
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 409, rawRequest("https://api.gcs.garmin.com/appsLibraryExternalServices/api").toByteArray())
            settle()
            for (id in 406..408) assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, id).connectIqHttpResponse.status)
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 409).rawResourceResponse.status)
            assertTrue("never sent to the app", r.events.none { it is WatchEvent.WebRequest })

            // Local requests (the sailing companion) still go to the app.
            val local = ask(r, webRequest(), 410)
            assertEquals("http://127.0.0.1:8080/tcs/status", local.url)
            val other = ask(r, rawRequest("https://example.org/weather/v2/current"), 411)
            assertEquals("https://example.org/weather/v2/current", other.url)
        }
    }

    @Test
    fun weatherRequestsWithoutWeatherTimeOut() = runTest {
        withRig(web) { r ->
            assertNull(r.features.latestWeather.current)
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 420, webRequest(url = "https://api.gcs.garmin.com/weather/v2/current?lat=1&lon=2", method = HttpProto.HttpMethod.GET, body = null).toByteArray())
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 421, rawRequest("https://cache.dciwx.com/weather/v2/forecast/day?duration=5").toByteArray())
            settle()
            assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 420).connectIqHttpResponse.status)
            assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, answerTo(r, 421).rawResourceResponse.status)
            assertTrue(r.events.none { it is WatchEvent.WebRequest })
        }
    }

    @Test
    fun weatherCommandFeedsTheWebAnswers() = runTest {
        // Kept even when the watch cannot take the FIT push (no WEATHER_CONDITIONS here).
        withRig(web) { r ->
            assertTrue(r.driver.send(weather) is Outcome.Fail)
            assertEquals(weather, r.features.latestWeather.current)
        }
    }

    @Test
    fun webRequestsWithoutTheFlagAreDiscarded() = runTest {
        withRig(setOf(GarminCapability.GNCS)) { r ->
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 380, webRequest().toByteArray())
            settle()
            assertTrue(r.events.none { it is WatchEvent.WebRequest })
            val st = r.pbStatuses().last()
            assertEquals(FeatureReplies.ProtobufStatus.DISCARDED, st.chunkStatus)
            assertEquals(FeatureReplies.ProtobufStatus.UNKNOWN_REQUEST_ID, st.code)
        }
    }

    @Test
    fun tooManyWaitingRequestsAreRefused() = runTest {
        withRig(web) { r ->
            repeat(16) { ask(r, webRequest(), 600 + it) }
            assertEquals(16, r.features.web.pendingCount)
            r.watch.sendProtobuf(GfdiId.PROTOBUF_REQUEST, 699, webRequest().toByteArray())
            settle()
            assertEquals(16, r.events.filterIsInstance<WatchEvent.WebRequest>().size)
            assertEquals(HttpProto.WebResponse.Status.UNKNOWN, answerTo(r, 699).connectIqHttpResponse.status)
        }
    }
}

/** The status convention shared with the service's `WebRequestRouter` (0 = no answer, -n = Connect IQ error n). */
class WebErrorStatusTest {
    @Test
    fun webStatuses() {
        assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, WebRequestHandler.webErrorStatus(0))
        assertEquals(HttpProto.WebResponse.Status.UNKNOWN, WebRequestHandler.webErrorStatus(WebRequestHandler.STATUS_FAILED))
        assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_HEADER_FIELDS_IN_REQUEST, WebRequestHandler.webErrorStatus(-200))
        assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_BODY_IN_REQUEST, WebRequestHandler.webErrorStatus(-201))
        assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_METHOD_IN_REQUEST, WebRequestHandler.webErrorStatus(-202))
        assertEquals(HttpProto.WebResponse.Status.NETWORK_REQUEST_TIMED_OUT, WebRequestHandler.webErrorStatus(-300))
        assertEquals(HttpProto.WebResponse.Status.INVALID_HTTP_BODY_IN_NETWORK_RESPONSE, WebRequestHandler.webErrorStatus(-400))
        assertEquals(HttpProto.WebResponse.Status.NETWORK_RESPONSE_TOO_LARGE, WebRequestHandler.webErrorStatus(-402))
        assertEquals(HttpProto.WebResponse.Status.INSECURE_REQUEST, WebRequestHandler.webErrorStatus(-1001))
        // -100 would be OK, which is never an error; unknown codes are UNKNOWN.
        assertEquals(HttpProto.WebResponse.Status.UNKNOWN, WebRequestHandler.webErrorStatus(-100))
        assertEquals(HttpProto.WebResponse.Status.UNKNOWN, WebRequestHandler.webErrorStatus(-7))
        assertEquals(HttpProto.WebResponse.Status.UNKNOWN, WebRequestHandler.webErrorStatus(Int.MIN_VALUE))
    }

    @Test
    fun rawStatuses() {
        assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, WebRequestHandler.rawErrorStatus(0))
        assertEquals(HttpProto.RawResourceResponse.Status.NETWORK_REQUEST_TIMED_OUT, WebRequestHandler.rawErrorStatus(-300))
        assertEquals(HttpProto.RawResourceResponse.Status.FILE_TOO_LARGE, WebRequestHandler.rawErrorStatus(-402))
        assertEquals(HttpProto.RawResourceResponse.Status.UNKNOWN, WebRequestHandler.rawErrorStatus(-1))
        assertEquals(HttpProto.RawResourceResponse.Status.UNKNOWN, WebRequestHandler.rawErrorStatus(-1001))
    }
}
