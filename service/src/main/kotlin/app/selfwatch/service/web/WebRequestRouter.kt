/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.service.web

import app.selfwatch.model.log.SwLog
import app.selfwatch.model.net.Http
import app.selfwatch.model.net.HttpRequest
import app.selfwatch.model.net.NetFeature
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.SwError
import app.selfwatch.model.watch.WatchCommand
import app.selfwatch.model.watch.WatchEvent
import kotlinx.coroutines.sync.withPermit
import app.selfwatch.service.device.WatchLink
import app.selfwatch.service.device.WebRequestHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * Status values of [WatchCommand.WebResponse], the convention shared with the garmin driver
 * (`garmin.features.WebRequestHandler.webErrorStatus`):
 * - 100–599: the real HTTP status.
 * - [NETWORK_ERROR] (0): no answer from the network (offline, connection failed); the watch app hears
 *   "network request timed out".
 * - `-n`: the Connect IQ `Communications` error `n` itself (for example [TIMED_OUT] = -300 → 300); the
 *   driver passes it to the watch as the protocol's `ResponseStatus n`.
 * - [FAILED] (-1, any other negative value): failed or blocked; the watch app hears UNKNOWN.
 *
 * Ref: Gadgetbridge 160beab41 GBProtobufGenerator/src/main/proto/garmin/gdi_http.proto
 * (ConnectIQHTTPResponse.ResponseStatus values)
 */
public object WebStatus {
    /** No answer from the network (offline, I/O error); the watch hears "timed out". */
    public const val NETWORK_ERROR: Int = 0

    /** Failed for another reason (too many requests at once); the watch hears UNKNOWN. */
    public const val FAILED: Int = -1

    /** Blocked by the firewall or by the Garmin-server block; the watch hears UNKNOWN. */
    public const val BLOCKED: Int = FAILED

    /** The request's headers (or URL) were not acceptable. */
    public const val BAD_REQUEST_HEADERS: Int = -200

    /** The request's body was not acceptable (too large). */
    public const val BAD_REQUEST_BODY: Int = -201

    /** The method is not supported. */
    public const val BAD_METHOD: Int = -202

    /** No answer in time. */
    public const val TIMED_OUT: Int = -300

    /** The response could not be read. */
    public const val BAD_RESPONSE: Int = -400

    /** The response is larger than the watch accepts. */
    public const val TOO_LARGE: Int = -402

    /** Plain `http://` to anything but this phone. */
    public const val INSECURE: Int = -1001
}

/** Where a watch-app request goes. */
public sealed interface WebRoute {
    /** To an app on this phone (`127.0.0.1` / `localhost`), feature [NetFeature.LOCAL_PHONE_APP]. */
    public data object LocalPhoneApp : WebRoute

    /** To the internet, feature [NetFeature.WATCH_APP_WEB] (firewall on by default). */
    public data object Internet : WebRoute

    /** The watch's GPS ephemeris download, feature [NetFeature.GPS_ASSIST] (firewall on by default). */
    public data object GpsAssist : WebRoute

    /** Not sent; answered at once with [status]. */
    public data class Refused(val status: Int) : WebRoute
}

/**
 * Web requests from Connect IQ apps (B25). Requests for `127.0.0.1` or `localhost` go to the app
 * on this phone through `net` with [NetFeature.LOCAL_PHONE_APP] (logged, never counted as internet);
 * everything else uses [NetFeature.WATCH_APP_WEB]. Each request runs in [scope] (so the watch's event
 * stream is not held up), at most [maxConcurrent] at a time, and is answered with
 * [WatchCommand.WebResponse]: response bodies over [maxResponseBytes] or slower than [timeoutMs] get
 * an error status ([WebStatus]).
 *
 * **Garmin servers are never contacted** (`*.garmin.com`, `*.garmin.cn`, `*.dciwx.com`): such requests
 * are answered [WebStatus.BLOCKED] and logged. The one exception is the watch's own GPS ephemeris
 * download, which the garmin driver marks with the header [EPHEMERIS_HEADER]: it goes out with
 * [NetFeature.GPS_ASSIST] (firewall on by default) and the marker header is removed first.
 *
 * GPS help is fetched only when the watch asks, never polled. With an [ephemerisStore], a file under
 * [EPHEMERIS_FRESH_SEC] old is answered from the phone with no network at all; an older one is
 * revalidated with `If-None-Match` / `If-Modified-Since`, and a 304 answers from the phone too.
 */
public class WebRequestRouter(
    private val http: Http,
    private val scope: CoroutineScope,
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    private val maxEphemerisBytes: Int = MAX_EPHEMERIS_BYTES,
    private val maxRequestBytes: Int = MAX_REQUEST_BYTES,
    private val timeoutMs: Int = TIMEOUT_MS,
    private val maxConcurrent: Int = MAX_CONCURRENT,
    private val ephemerisStore: EphemerisStore? = null,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000L },
    /** The GPS help switch (Privacy center); GPS help is served from the stored file only while it is on. */
    private val gpsAssistAllowed: suspend () -> Boolean = { true },
    /** Told whether each GPS help or watch app request worked (the status lights); never blocks the answer. */
    private val onResult: (suspend (NetFeature, Boolean) -> Unit)? = null,
) : WebRequestHandler {
    private val pending = HashMap<Long, Job>()

    // At most [maxConcurrent] requests run; later ones wait their turn instead of failing, as Internet Helper queues
    // Gadgetbridge's requests on a 4-thread pool (Ref: Internethelper aidl/http/HttpService.kt:69,123).
    private val running = kotlinx.coroutines.sync.Semaphore(maxConcurrent)

    override suspend fun onWebRequest(from: WatchLink, event: WatchEvent.WebRequest) {
        val key = (from.deviceId shl 32) or (event.requestId.toLong() and 0xFFFFFFFFL)
        val full = synchronized(pending) {
            pending.values.removeAll { !it.isActive }
            pending.size >= MAX_WAITING
        }
        if (full) {
            SwLog.i(TAG, "too many web requests waiting")
            send(from, error(event.requestId, WebStatus.FAILED))
            return
        }
        val job = scope.launch {
            try {
                val r = running.withPermit { answer(event) }
                send(from, r)
                reportResult(event, r)
            } finally {
                synchronized(pending) { pending.remove(key) }
            }
        }
        synchronized(pending) { pending.put(key, job)?.cancel() }
    }

    /** Tells [onResult] how a GPS help or watch app request ended (HTTP 2xx/3xx counts as working). */
    private suspend fun reportResult(req: WatchEvent.WebRequest, r: WatchCommand.WebResponse) {
        val cb = onResult ?: return
        val ephemeris = req.headers.any { (k, v) -> k.equals(EPHEMERIS_HEADER, ignoreCase = true) && v == "1" }
        val feature = when (route(req.url, ephemeris)) {
            WebRoute.GpsAssist -> NetFeature.GPS_ASSIST
            WebRoute.Internet -> NetFeature.WATCH_APP_WEB
            else -> return
        }
        try {
            cb(feature, r.status in 200..399)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SwLog.w(TAG, "web result report failed", e)
        }
    }

    private suspend fun send(from: WatchLink, r: WatchCommand.WebResponse) {
        val s = from.send(r)
        if (s is Outcome.Fail) SwLog.w(TAG, "web answer ${r.requestId} not delivered: ${s.error}")
    }

    /** The response to [req] (does the request). */
    public suspend fun answer(req: WatchEvent.WebRequest): WatchCommand.WebResponse {
        val method = req.method.uppercase(Locale.ROOT)
        if (method !in METHODS) return error(req.requestId, WebStatus.BAD_METHOD)
        if ((req.body?.size ?: 0) > maxRequestBytes) return error(req.requestId, WebStatus.BAD_REQUEST_BODY)
        if (req.headers.any { (k, v) -> k.isBlank() || k.any { it == '\r' || it == '\n' } || v.any { it == '\r' || it == '\n' } }) {
            return error(req.requestId, WebStatus.BAD_REQUEST_HEADERS)
        }
        val ephemeris = req.headers.any { (k, v) -> k.equals(EPHEMERIS_HEADER, ignoreCase = true) && v == "1" }
        val feature = when (val r = route(req.url, ephemeris)) {
            is WebRoute.Refused -> {
                SwLog.i(TAG, "web request refused (${r.status}): ${safeHost(req.url)}")
                return error(req.requestId, r.status)
            }
            WebRoute.LocalPhoneApp -> NetFeature.LOCAL_PHONE_APP
            WebRoute.Internet -> NetFeature.WATCH_APP_WEB
            WebRoute.GpsAssist -> NetFeature.GPS_ASSIST
        }
        if (feature == NetFeature.GPS_ASSIST) return gpsAssist(req, method)
        val store = ephemerisStore.takeIf { feature == NetFeature.GPS_ASSIST && method == "GET" }
        // GPS help files are raw downloads the garmin driver hands over by data transfer and checks against the
        // watch's own max_size, so they get their own limit: a week of GPS+GLONASS+Galileo+QZSS was 66,048 bytes on
        // 2026-11-29, just over the 64 KB web limit, and every fetch failed. The reference reads up to 1 MB.
        // Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/AgpsInterceptor.java (readAll 1 MB)
        val limit = if (feature == NetFeature.GPS_ASSIST) maxEphemerisBytes else maxResponseBytes
        val cached = store?.load(req.url)
        val now = nowSec()
        if (cached != null && now - cached.checkedSec in 0 until EPHEMERIS_FRESH_SEC && cached.body.size <= limit) {
            SwLog.i(TAG, "GPS assistance answered from the phone (${cached.body.size} bytes, no network)")
            return WatchCommand.WebResponse(req.requestId, HTTP_OK, cached.body, cached.contentType)
        }
        val conditional = buildMap {
            cached?.etag?.let { put("If-None-Match", it) }
            cached?.lastModified?.let { put("If-Modified-Since", it) }
        }
        val httpReq = HttpRequest(
            feature = feature,
            method = method,
            url = req.url,
            headers = req.headers.filterKeys { !it.equals(EPHEMERIS_HEADER, ignoreCase = true) } + conditional,
            body = req.body,
            timeoutMs = timeoutMs,
            maxBytes = limit.toLong(),
        )
        val result = withTimeoutOrNull(timeoutMs.toLong() + TIMEOUT_SLACK_MS) { http.send(httpReq) }
            ?: return error(req.requestId, WebStatus.TIMED_OUT)
        return when (result) {
            is Outcome.Fail -> {
                SwLog.i(TAG, "web request failed (${feature.name}): ${result.error}")
                // GPS assist that is turned off answers "timed out", as Gadgetbridge does with no AGPS file.
                val status = if (feature == NetFeature.GPS_ASSIST) WebStatus.NETWORK_ERROR else statusFor(result.error)
                error(req.requestId, status)
            }
            is Outcome.Ok -> {
                val r = result.value
                if (store != null && cached != null && r.status == HTTP_NOT_MODIFIED) {
                    store.save(req.url, cached.copy(checkedSec = now))
                    SwLog.i(TAG, "GPS assistance unchanged (304), answered from the phone")
                    return WatchCommand.WebResponse(req.requestId, HTTP_OK, cached.body, cached.contentType)
                }
                if (store != null && r.status == HTTP_OK && r.body.isNotEmpty() && r.body.size <= limit) {
                    val fresh = CachedEphemeris(
                        r.body, header(r.headers, "Content-Type"), header(r.headers, "ETag"), header(r.headers, "Last-Modified"), now,
                    )
                    store.save(req.url, fresh)
                }
                if (r.body.size > limit) {
                    error(req.requestId, WebStatus.TOO_LARGE)
                } else {
                    SwLog.i(TAG, "web request ${feature.name} ${safeHost(req.url)}: ${r.status}, ${r.body.size} bytes")
                    val type = r.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.firstOrNull()
                    WatchCommand.WebResponse(req.requestId, r.status, r.body, type)
                }
            }
        }
    }

    /**
     * GPS help is never fetched: Garmin's satellite server is never contacted. The watch gets the copy stored on the
     * phone, with the reference's ETag check (304 when the watch already has it); with no copy it gets a network
     * error, as Gadgetbridge answers when it has no AGPS file. The switch [NetFeature.GPS_ASSIST] still turns it off.
     * Ref: Gadgetbridge 160beab41 service/devices/garmin/http/interceptors/AgpsInterceptor.java (local file only,
     * etag = quoted MD5 of the file, if-none-match → 304, cache-control max-age=14400)
     */
    private suspend fun gpsAssist(req: WatchEvent.WebRequest, method: String): WatchCommand.WebResponse {
        if (method != "GET" || !gpsAssistAllowed()) return error(req.requestId, WebStatus.NETWORK_ERROR)
        val cached = ephemerisStore?.load(req.url)
        if (cached == null || cached.body.isEmpty() || cached.body.size > maxEphemerisBytes) {
            SwLog.i(TAG, "GPS help asked for, but no satellite file is stored on the phone")
            return error(req.requestId, WebStatus.NETWORK_ERROR)
        }
        val etag = "\"" + md5Hex(cached.body) + "\""
        val ifNoneMatch = req.headers.entries.firstOrNull { it.key.equals("If-None-Match", ignoreCase = true) }?.value
        if (ifNoneMatch == etag) {
            SwLog.i(TAG, "GPS help: the watch already has the stored file (304)")
            return WatchCommand.WebResponse(req.requestId, HTTP_NOT_MODIFIED, ByteArray(0), null)
        }
        SwLog.i(TAG, "GPS help answered from the stored file (${cached.body.size} bytes, no network)")
        return WatchCommand.WebResponse(req.requestId, HTTP_OK, cached.body, cached.contentType)
    }

    private fun md5Hex(b: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }

    private fun error(id: Int, status: Int) = WatchCommand.WebResponse(id, status, ByteArray(0), null)

    private fun header(h: Map<String, List<String>>, name: String): String? =
        h.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    /** Limits and the routing rule. */
    public companion object {
        /** Largest response body passed to the watch (bytes). */
        public const val MAX_RESPONSE_BYTES: Int = 64 * 1024

        /** Largest GPS help file accepted (bytes); the watch's own raw max_size still applies on the way out. */
        public const val MAX_EPHEMERIS_BYTES: Int = 1024 * 1024

        /** Largest request body accepted from the watch (bytes). */
        public const val MAX_REQUEST_BYTES: Int = 64 * 1024

        /** Time limit per request (ms). */
        public const val TIMEOUT_MS: Int = 30_000

        /** Requests running at once. */
        public const val MAX_CONCURRENT: Int = 4

        /** Requests waiting or running at once; the watch's own limit is 16 (garmin WebRequestHandler.maxPending). */
        public const val MAX_WAITING: Int = 16

        /** Header the garmin driver adds to the watch's GPS ephemeris requests (value "1"); never sent out. */
        public const val EPHEMERIS_HEADER: String = "X-SelfWatch-Ephemeris"

        /** Garmin server domains: these hosts and every host below them are blocked. */
        public val BLOCKED_DOMAINS: List<String> = listOf("garmin.com", "garmin.cn", "dciwx.com")

        /**
         * A cached GPS assistance file younger than this (seconds) is answered from the phone without
         * asking the server: 6 h, well inside the shortest coverage the watch asks for (one week).
         */
        public const val EPHEMERIS_FRESH_SEC: Long = 6 * 3600L

        private const val HTTP_OK = 200
        private const val HTTP_NOT_MODIFIED = 304
        private const val TIMEOUT_SLACK_MS = 2_000L
        private const val TAG = "WebRequestRouter"
        private val METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD")
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost")
        private val EPHEMERIS_HOSTS = setOf("api.gcs.garmin.com", "api.gcs.garmin.cn")
        private const val EPHEMERIS_PATH = "/ephemeris/"

        /**
         * Where [url] goes: this phone for `127.0.0.1`/`localhost` over http(s), the internet over
         * https, Garmin servers nowhere ([WebStatus.BLOCKED]) unless it is a marked GPS ephemeris
         * download ([ephemeris] and an ephemeris URL), which goes to [WebRoute.GpsAssist].
         */
        public fun route(url: String, ephemeris: Boolean = false): WebRoute {
            val uri = try {
                URI(url)
            } catch (e: URISyntaxException) {
                SwLog.d(TAG) { "bad URL: $e" }
                return WebRoute.Refused(WebStatus.BAD_REQUEST_HEADERS)
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)?.removeSuffix(".")
            if ((scheme != "http" && scheme != "https") || host.isNullOrEmpty()) return WebRoute.Refused(WebStatus.BAD_REQUEST_HEADERS)
            if (host in LOCAL_HOSTS) return WebRoute.LocalPhoneApp
            if (isGarminHost(host)) {
                val path = uri.rawPath ?: ""
                return if (ephemeris && scheme == "https" && host in EPHEMERIS_HOSTS && path.startsWith(EPHEMERIS_PATH)) {
                    WebRoute.GpsAssist
                } else {
                    WebRoute.Refused(WebStatus.BLOCKED)
                }
            }
            return if (scheme == "https") WebRoute.Internet else WebRoute.Refused(WebStatus.INSECURE)
        }

        /** True for a Garmin server host ([BLOCKED_DOMAINS] or below); [host] is lower case. */
        public fun isGarminHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT).removeSuffix(".")
            return BLOCKED_DOMAINS.any { h == it || h.endsWith(".$it") }
        }

        /** The [WebStatus] for a failed request. */
        public fun statusFor(e: SwError): Int = when (e) {
            is SwError.Timeout -> WebStatus.TIMED_OUT
            is SwError.Protocol -> if (e.detail.startsWith("response larger")) WebStatus.TOO_LARGE else WebStatus.BAD_RESPONSE
            is SwError.BadInput -> WebStatus.BAD_REQUEST_HEADERS
            is SwError.Blocked -> WebStatus.BLOCKED
            SwError.Offline, SwError.WaitingForWifi, is SwError.Io, is SwError.NotConnected -> WebStatus.NETWORK_ERROR
            is SwError.RateLimited -> WebStatus.FAILED
            is SwError.Unsupported, is SwError.PermissionMissing -> WebStatus.FAILED
        }

        private fun safeHost(url: String): String = try {
            URI(url).host ?: "?"
        } catch (e: URISyntaxException) {
            "?"
        }
    }
}
