package local.ptbridge.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The NNTP server string, parsed and normalized.
 *
 * Streams carry this in Stremio form: nntps://user:pass@host:563/5
 * (scheme, credentials, host, port, connection count). Until v1.1.1 the
 * entered string was passed through raw, so a typo — nntp:// on the SSL
 * port, a password containing '@', a missing port — reached NuVio as a
 * broken server and surfaced there as "NNTP provider exhausted".
 *
 * [parse] repairs the unambiguous near-misses and reports what it did in
 * [NntpParse.notes]; anything it cannot make valid comes back as
 * [NntpParse.error] and callers must emit NO servers value rather than a
 * broken one. [test] proves the string + account against the real server
 * from this phone, stage by stage, without ever echoing the password.
 */
data class NntpServer(
    val scheme: String, // "nntp" or "nntps"
    val username: String, // raw (percent-decoded)
    val password: String, // raw (percent-decoded); never log this
    val host: String,
    val port: Int,
    val connections: Int
) {
    val useTls: Boolean get() = scheme == "nntps"

    /** Canonical Stremio form, credentials percent-encoded. */
    fun toUrl(): String =
        "$scheme://${NntpConfig.pctEncode(username)}:${NntpConfig.pctEncode(password)}" +
            "@$host:$port/$connections"

    /** Safe to show/log: scheme, host, port, connections — no credentials. */
    fun masked(): String = "$scheme://••••:••••@$host:$port/$connections"
}

/**
 * Result of parsing the entered string.
 * server == null && error == null  -> not set (field empty)
 * server == null && error != null  -> set but invalid; emit no servers
 * server != null                   -> valid; notes list any repairs
 */
data class NntpParse(
    val server: NntpServer?,
    val error: String?,
    val notes: List<String> = emptyList()
)

data class NntpTestResult(val ok: Boolean, val message: String)

object NntpConfig {

    const val EXAMPLE = "nntps://user:pass@news.example.com:563/5"
    const val DEFAULT_CONNECTIONS = 5
    const val MAX_CONNECTIONS = 20

    fun parse(raw: String): NntpParse {
        var s = raw.trim()
        // Strip surrounding quotes from a copy-paste, possibly nested.
        while (s.length >= 2 &&
            ((s.first() == '"' && s.last() == '"') || (s.first() == '\'' && s.last() == '\''))
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.isEmpty()) return NntpParse(null, null)

        val notes = mutableListOf<String>()

        // ---- scheme ----
        var scheme: String? = null
        var rest = s
        val schemeEnd = s.indexOf("://")
        if (schemeEnd >= 0) {
            when (val entered = s.substring(0, schemeEnd).trim().lowercase()) {
                "nntp", "nntps" -> scheme = entered
                "news" -> {
                    scheme = "nntp"
                    notes.add("Changed news:// to nntp://")
                }
                "snews" -> {
                    scheme = "nntps"
                    notes.add("Changed snews:// to nntps://")
                }
                else -> return invalid(
                    "Scheme must be nntp:// (plain) or nntps:// (SSL), not \"$entered://\". " +
                        "Example: $EXAMPLE"
                )
            }
            rest = s.substring(schemeEnd + 3).trim()
        }

        // ---- credentials vs host ----
        // Split at the LAST '@': usernames are often email addresses and
        // passwords may contain '@', ':' or '/'. First ':' inside the
        // userinfo separates username from password.
        val at = rest.lastIndexOf('@')
        if (at < 0) {
            return invalid(
                "No username/password found. Expected form: $EXAMPLE " +
                    "(your provider login goes before the @)."
            )
        }
        val userinfo = rest.substring(0, at)
        val remainder = rest.substring(at + 1)
        val colon = userinfo.indexOf(':')
        if (colon < 0) {
            return invalid(
                "No password found (expected user:pass before the @). Example: $EXAMPLE"
            )
        }
        val username = pctDecode(userinfo.substring(0, colon).trim())
        val password = pctDecode(userinfo.substring(colon + 1))
        if (username.isEmpty()) return invalid("Username is empty. Example: $EXAMPLE")
        if (password.isEmpty()) return invalid("Password is empty. Example: $EXAMPLE")

        // ---- host[:port][/connections] ----
        val slash = remainder.indexOf('/')
        val hostPort = if (slash >= 0) remainder.substring(0, slash) else remainder
        val path = if (slash >= 0) remainder.substring(slash + 1) else ""

        var host: String
        var port: Int? = null
        if (hostPort.startsWith("[")) {
            // Bracketed IPv6 literal, e.g. [2001:db8::1]:563
            val close = hostPort.indexOf(']')
            if (close < 0) return invalid("Unclosed '[' in the host. Example: $EXAMPLE")
            host = hostPort.substring(0, close + 1).lowercase()
            val tail = hostPort.substring(close + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) {
                    return invalid("Unexpected \"$tail\" after the host. Example: $EXAMPLE")
                }
                port = parsePort(tail.substring(1))
                    ?: return invalid("Port \"${tail.substring(1)}\" is not a valid port number.")
            }
        } else {
            val portColon = hostPort.lastIndexOf(':')
            if (portColon >= 0) {
                host = hostPort.substring(0, portColon).trim().lowercase()
                val portText = hostPort.substring(portColon + 1).trim()
                port = parsePort(portText)
                    ?: return invalid("Port \"$portText\" is not a valid port number.")
            } else {
                host = hostPort.trim().lowercase()
            }
            if (host.isEmpty()) {
                return invalid("No server hostname found. Example: $EXAMPLE")
            }
            if (host.contains(':')) {
                return invalid(
                    "Hostname \"$host\" contains ':' — an IPv6 address needs " +
                        "brackets, e.g. [2001:db8::1]:563."
                )
            }
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
                return invalid(
                    "Hostname \"$host\" contains characters a hostname can't have. " +
                        "It should look like news.example.com."
                )
            }
        }

        // ---- scheme/port defaults and mismatch repair ----
        // 563 is the NNTP-over-TLS port, 119 the plain port; a scheme that
        // contradicts its well-known port is the classic typo and makes
        // the player report the provider as exhausted.
        val inferredScheme: String
        if (scheme != null) {
            inferredScheme = scheme
        } else {
            inferredScheme = if (port == 119) "nntp" else "nntps"
            notes.add("Added $inferredScheme:// (inferred from the port)")
        }
        val resolvedPort: Int
        if (port != null) {
            resolvedPort = port
        } else {
            resolvedPort = if (inferredScheme == "nntps") 563 else 119
            notes.add("Added port $resolvedPort (the usual $inferredScheme port)")
        }
        var resolvedScheme = inferredScheme
        if (resolvedScheme == "nntp" && resolvedPort == 563) {
            resolvedScheme = "nntps"
            notes.add("Changed nntp:// to nntps:// — port 563 is the SSL port")
        } else if (resolvedScheme == "nntps" && resolvedPort == 119) {
            resolvedScheme = "nntp"
            notes.add("Changed nntps:// to nntp:// — port 119 is the plain port")
        }

        // ---- connections ----
        var connections = DEFAULT_CONNECTIONS
        val connText = path.substringBefore('/').trim()
        if (connText.isNotEmpty()) {
            val parsed = connText.toIntOrNull()
            when {
                parsed == null ->
                    notes.add("Ignored \"/$connText\" — connections must be a number; using $DEFAULT_CONNECTIONS")
                parsed < 1 -> {
                    connections = DEFAULT_CONNECTIONS
                    notes.add("Connections must be at least 1; using $DEFAULT_CONNECTIONS")
                }
                parsed > MAX_CONNECTIONS -> {
                    connections = MAX_CONNECTIONS
                    notes.add(
                        "Capped connections at $MAX_CONNECTIONS (was $parsed) — " +
                            "asking for more than your plan allows looks like exhaustion"
                    )
                }
                else -> connections = parsed
            }
        }

        return NntpParse(
            NntpServer(resolvedScheme, username, password, host, resolvedPort, connections),
            null,
            notes
        )
    }

    private fun invalid(message: String): NntpParse = NntpParse(null, message)

    private fun parsePort(text: String): Int? {
        if (text.isEmpty() || !text.all { it.isDigit() }) return null
        val value = text.toIntOrNull() ?: return null
        return if (value in 1..65535) value else null
    }

    /** Percent-encode everything except RFC 3986 unreserved characters. */
    fun pctEncode(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(c.toString(16).uppercase().padStart(2, '0'))
            }
        }
        return sb.toString()
    }

    /** Percent-decode %XX sequences (UTF-8); leave anything else literal. */
    fun pctDecode(s: String): String {
        if (!s.contains('%')) return s
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3)
                val value = hex.toIntOrNull(16)
                if (value != null) {
                    bytes.write(value)
                    i += 3
                    continue
                }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    // ------------------------------------------------------------------
    // Live connection test
    // ------------------------------------------------------------------

    /**
     * Open a real NNTP session: connect (TLS for nntps), read the greeting,
     * AUTHINFO USER/PASS, DATE, QUIT. Blocking — call off the UI thread.
     * The result names the exact stage that failed. The password is never
     * included in the message (server lines are scrubbed of it too).
     */
    fun test(server: NntpServer, timeoutMs: Int = 10_000): NntpTestResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        fun remaining(): Int =
            (deadline - System.currentTimeMillis()).coerceIn(1, timeoutMs.toLong()).toInt()

        fun scrub(line: String): String {
            var out = line.filter { it.code in 32..126 }.trim()
            if (server.password.isNotEmpty()) {
                out = out.replace(server.password, "••••")
            }
            if (out.length > 160) out = out.substring(0, 160) + "…"
            return out
        }

        val where = "${server.host}:${server.port}"
        var socket: Socket? = null
        try {
            // ---- TCP connect ----
            val plain = Socket()
            socket = plain
            try {
                plain.connect(InetSocketAddress(server.host, server.port), remaining())
            } catch (e: UnknownHostException) {
                return fail("DNS lookup failed for ${server.host} — check the hostname " +
                    "(it usually looks like news.example.com) and this phone's connection.")
            } catch (e: SocketTimeoutException) {
                return fail("Connection to $where timed out — wrong host/port, " +
                    "or the provider is unreachable from this network.")
            } catch (e: ConnectException) {
                return fail("Connection to $where refused — wrong port, or the " +
                    "provider blocks this network. (${scrub(e.message ?: "")})")
            }

            // ---- TLS handshake ----
            if (server.useTls) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val tls = factory.createSocket(plain, server.host, server.port, true)
                    as SSLSocket
                socket = tls
                val params = tls.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                tls.sslParameters = params
                tls.soTimeout = remaining()
                try {
                    tls.startHandshake()
                } catch (e: SSLPeerUnverifiedException) {
                    return fail("TLS certificate doesn't match hostname ${server.host} — " +
                        "check the hostname is exactly the one your provider gave you.")
                } catch (e: SSLHandshakeException) {
                    return fail("TLS handshake with $where failed — port 563 needs " +
                        "nntps://, port 119 needs nntp://. (${scrub(e.message ?: "")})")
                } catch (e: SocketTimeoutException) {
                    return fail("TLS handshake with $where timed out — the port may " +
                        "not speak SSL (try nntp:// with port 119 if your provider " +
                        "doesn't offer SSL).")
                }
            }

            val active: Socket = socket ?: return fail("Internal error: no socket.")
            val reader = BufferedReader(
                InputStreamReader(active.getInputStream(), Charsets.UTF_8)
            )
            fun readLine(): String? {
                active.soTimeout = remaining()
                return reader.readLine()
            }
            fun send(line: String) {
                val out = active.getOutputStream()
                out.write((line + "\r\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
            fun codeOf(line: String?): Int =
                line?.trim()?.take(3)?.toIntOrNull() ?: -1

            // ---- greeting ----
            val greeting = try {
                readLine()
            } catch (e: SocketTimeoutException) {
                return fail("Connected to $where but no NNTP greeting arrived — " +
                    "wrong port, or SSL/plain mismatch (563 = nntps://, 119 = nntp://).")
            }
            if (greeting == null) {
                return fail("Server at $where closed the connection without a greeting — " +
                    "wrong port, or SSL/plain mismatch (563 = nntps://, 119 = nntp://).")
            }
            val greetCode = codeOf(greeting)
            if (greetCode != 200 && greetCode != 201) {
                return fail("Server refused the connection: ${scrub(greeting)}")
            }

            // ---- AUTHINFO ----
            send("AUTHINFO USER ${server.username}")
            val userReply = try {
                readLine()
            } catch (e: SocketTimeoutException) {
                return fail("Server stopped responding during login (AUTHINFO USER).")
            }
            when (codeOf(userReply)) {
                281 -> Unit // accepted without a password
                381 -> {
                    send("AUTHINFO PASS ${server.password}")
                    val passReply = try {
                        readLine()
                    } catch (e: SocketTimeoutException) {
                        return fail("Server stopped responding during login (AUTHINFO PASS).")
                    }
                    if (codeOf(passReply) != 281) {
                        return fail(authFailure(passReply, ::scrub))
                    }
                }
                else -> return fail(authFailure(userReply, ::scrub))
            }

            // ---- harmless command ----
            var dateNote = ""
            try {
                send("DATE")
                val dateReply = readLine()
                if (codeOf(dateReply) != 111) {
                    dateNote = " (DATE not supported — harmless.)"
                }
            } catch (e: Exception) {
                dateNote = " (DATE check skipped — harmless.)"
            }

            try {
                send("QUIT")
            } catch (e: Exception) {
                // Closing anyway.
            }

            val transport = if (server.useTls) "SSL" else "plain"
            return NntpTestResult(
                true,
                "✓ Connected to $where ($transport), login accepted.$dateNote " +
                    "Streams will ask the player for ${server.connections} " +
                    "connection(s) — make sure your plan allows at least that many. " +
                    "Saved as ${server.masked()}"
            )
        } catch (e: Exception) {
            return fail("Test failed: ${scrub(e.message ?: e.javaClass.simpleName)}")
        } finally {
            try {
                socket?.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    private fun authFailure(reply: String?, scrub: (String) -> String): String {
        val line = if (reply.isNullOrBlank()) "(no reply)" else scrub(reply)
        val hint = when {
            line.startsWith("483") ->
                " The server requires TLS — use nntps:// with port 563."
            line.contains("too many", ignoreCase = true) ||
                line.contains("connection limit", ignoreCase = true) ||
                line.contains("max", ignoreCase = true) ->
                " That reads like a connection limit — lower the /connections " +
                    "number to what your plan allows and close other Usenet apps."
            else ->
                " Check the username and password against your provider account."
        }
        return "Login rejected by the server: $line.$hint"
    }

    private fun fail(message: String): NntpTestResult = NntpTestResult(false, "✗ $message")
}
