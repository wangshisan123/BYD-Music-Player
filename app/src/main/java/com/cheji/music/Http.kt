package com.cheji.music

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

/** 轻量 HTTP 工具：HttpURLConnection + 手动跟随重定向（支持 http->https 跨协议跳转）。 */
object Http {
    const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
    const val UA_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148"

    class Resp {
        var code: Int = 0
        var body: String = ""
        var location: String = ""
        var contentType: String = ""
        var contentLength: Long = -1
    }

    @Throws(IOException::class)
    fun request(
        method: String, url: String, headers: Map<String, String>?, body: String?,
        timeoutMs: Int, followRedirect: Boolean, ua: String?
    ): Resp {
        var cur = url
        var curMethod = method
        var curBody = body
        for (hop in 0 until 6) {
            val conn = URL(cur).openConnection() as HttpURLConnection
            conn.requestMethod = curMethod
            conn.connectTimeout = Math.min(timeoutMs, 6000)
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", ua ?: UA)
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (headers != null) {
                for ((k, v) in headers) conn.setRequestProperty(k, v)
            }
            if (curBody != null) {
                conn.doOutput = true
                val out = curBody.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(out.size)
                val os = conn.outputStream
                os.write(out)
                os.close()
            }
            val code = conn.responseCode
            val r = Resp()
            r.code = code
            r.location = conn.getHeaderField("Location") ?: ""
            r.contentType = conn.getHeaderField("Content-Type") ?: ""
            val cl = conn.getHeaderField("Content-Length")
            if (cl != null) {
                try {
                    r.contentLength = cl.trim().toLong()
                } catch (ignore: Exception) {
                    r.contentLength = -1
                }
            }
            if (followRedirect && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && r.location.isNotEmpty()) {
                conn.disconnect()
                var next = r.location
                if (!next.startsWith("http://") && !next.startsWith("https://")) {
                    next = URL(URL(cur), next).toString()
                }
                cur = next
                if (code == 303 || (code != 307 && code != 308 && curMethod != "HEAD")) {
                    curMethod = "GET"
                    curBody = null
                }
                continue
            }
            val ins = if (code >= 400) conn.errorStream else conn.inputStream
            if (ins != null) {
                val bo = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    bo.write(buf, 0, n)
                }
                ins.close()
                val rawBytes = bo.toByteArray()
                val enc = (conn.getHeaderField("Content-Encoding") ?: "").lowercase()
                val isGzip = enc.contains("gzip") ||
                    (rawBytes.size >= 2 && rawBytes[0] == 0x1f.toByte() && rawBytes[1] == 0x8b.toByte())
                val decoded = if (isGzip) {
                    runCatching {
                        GZIPInputStream(ByteArrayInputStream(rawBytes)).use { gz -> gz.readBytes() }
                    }.getOrDefault(rawBytes)
                } else {
                    rawBytes
                }
                r.body = String(decoded, Charsets.UTF_8)
            }
            conn.disconnect()
            return r
        }
        throw IOException("too many redirects")
    }

    fun get(url: String, referer: String?, timeoutMs: Int): Resp? {
        val h = HashMap<String, String>()
        if (referer != null) h["Referer"] = referer
        return try {
            request("GET", url, h, null, timeoutMs, true, UA)
        } catch (e: Exception) {
            null
        }
    }

    fun getText(url: String, referer: String?, timeoutMs: Int): String? {
        val r = get(url, referer, timeoutMs)
        return r?.body
    }

    fun post(url: String, headers: Map<String, String>?, body: String?, timeoutMs: Int): Resp? {
        return try {
            request("POST", url, headers, body, timeoutMs, true, UA)
        } catch (e: Exception) {
            null
        }
    }

    fun head(url: String, timeoutMs: Int): Resp? {
        return try {
            request("HEAD", url, null, null, timeoutMs, true, UA)
        } catch (e: Exception) {
            null
        }
    }

    fun enc(s: String?): String {
        return try {
            URLEncoder.encode(s ?: "", "UTF-8")
        } catch (e: Exception) {
            s ?: ""
        }
    }
}
