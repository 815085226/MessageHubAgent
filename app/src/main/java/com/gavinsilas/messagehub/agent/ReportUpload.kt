package com.gavinsilas.messagehub.agent

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

const val REPORT_HOST = "sms-admin.gavinsilas.top"
private const val ENDPOINT = "https://$REPORT_HOST/api/diagnostics"

private fun <T> post(url: String, payload: String, response: (Int, HttpsURLConnection) -> T): T {
    val connection = URL(url).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("X-Token", BuildConfig.REPORT_TOKEN)
        connection.doOutput = true
        connection.outputStream.use { it.write(payload.toByteArray()) }
        return response(connection.responseCode, connection)
    } finally {
        connection.disconnect()
    }
}

private fun HttpsURLConnection.readJson() = JSONObject(inputStream.bufferedReader().use { it.readText() })

fun checkServer(): Probe {
    if (BuildConfig.REPORT_TOKEN.isEmpty()) return Probe.UNCONFIGURED
    return try {
        post("$ENDPOINT?check=true", "") { status, connection ->
            when (status) {
                401, 403 -> Probe.UNAUTHORIZED
                200 -> {
                    val result = connection.readJson()
                    if (result.optBoolean("ok") && result.optBoolean("check")) Probe.OK else Probe.ERROR
                }
                else -> Probe.ERROR
            }
        }
    } catch (_: IOException) {
        Probe.UNREACHABLE
    } catch (_: JSONException) {
        Probe.ERROR
    }
}

fun sendReport(payload: String): Long = upload(ENDPOINT, payload)

fun sendTestReport(payload: String): Long = upload("$ENDPOINT?raw=true", payload)

private fun upload(url: String, payload: String): Long = post(url, payload) { status, connection ->
    if (status != 200) throw IOException("HTTP $status")
    val response = connection.readJson()
    if (!response.getBoolean("ok")) throw IOException()
    response.getLong("id")
}
