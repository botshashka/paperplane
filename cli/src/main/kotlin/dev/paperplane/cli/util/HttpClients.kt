package dev.paperplane.cli.util

import java.net.http.HttpClient
import java.time.Duration

/**
 * An [HttpClient] that bounds the *connect* as well as the request.
 *
 * `HttpRequest.timeout` only bounds the exchange once the connection is up, so without a connect
 * timeout a black-holed route — captive portal, half-open VPN — blocks on the OS default of ~75s,
 * once per request, behind a spinner the user cannot cancel.
 */
internal fun timeoutHttpClient(timeout: Duration): HttpClient =
    HttpClient.newBuilder().connectTimeout(timeout).build()
