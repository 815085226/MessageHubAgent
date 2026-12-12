package com.gavinsilas.messagehub.agent

import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

const val REPORT_HOST = "sms-admin.gavinsilas.top"

fun sendReport(payload: String): Long {
    val connection = URL("https://$REPORT_HOST/api/diagnostics").openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("X-Token", BuildConfig.REPORT_TOKEN)
        connection.doOutput = true
        connection.outputStream.use { it.write(payload.toByteArray()) }
        val status = connection.responseCode
        if (status != 200) throw IOException("HTTP $status")
        val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        if (!response.getBoolean("ok")) throw IOException()
        return response.getLong("id")
    } finally {
        connection.disconnect()
    }
}
