package expo.modules.familylocation

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object FamilyLocationSync {
  private fun sha256Hex(value: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it.toInt() and 255) }

  private fun request(baseUrl: String, path: String, method: String, body: String, familyId: String, action: String): JSONObject {
    val identity = FamilyIdentity.identity()
    val challenge = http(baseUrl, "/v1/auth/challenge", "POST",
      JSONObject().put("familyId", familyId).put("deviceId", identity["deviceId"] as String).put("action", action).toString(), null)
    val nonce = challenge.getString("nonce")
    val digest = sha256Hex(body.toByteArray(Charsets.UTF_8))
    val signedMessage = org.json.JSONArray()
      .put(action).put(familyId).put(nonce).put(method).put(path).put(digest).toString()
    val signature = FamilyIdentity.sign(signedMessage)
    val headers = mapOf(
      "x-device-id" to (identity["deviceId"] as String),
      "x-auth-nonce" to nonce,
      "x-auth-signature" to signature,
    )
    return http(baseUrl, path, method, body, headers)
  }

  private fun http(baseUrl: String, path: String, method: String, body: String, headers: Map<String, String>?): JSONObject {
    val connection = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.connectTimeout = 12_000
    connection.readTimeout = 12_000
    connection.setRequestProperty("Content-Type", "application/json")
    headers?.forEach { connection.setRequestProperty(it.key, it.value) }
    if (method != "GET") {
      connection.doOutput = true
      connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    }
    val code = connection.responseCode
    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
    val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
    connection.disconnect()
    if (code !in 200..299) throw IllegalStateException("Relay $code: ${try { JSONObject(text).optString("error") } catch (_: Exception) { "request failed" }}")
    return JSONObject(text)
  }

  private fun aad(envelope: JSONObject): String = org.json.JSONArray()
    .put("family-location-v1").put(envelope.getInt("version")).put(envelope.getString("familyId"))
    .put(envelope.getString("senderDeviceId")).put(envelope.getString("messageId"))
    .put(envelope.getLong("sentAtMs")).put(envelope.getString("kind")).toString()

  fun publishLatest(context: Context): Boolean {
    val relayUrl = FamilyLocationStore.getRelayUrl(context) ?: return false
    val familyId = FamilyLocationStore.getSyncFamilyId(context) ?: return false
    val snapshot = FamilyLocationStore.snapshot(context)
    val latitude = snapshot["latitude"] as? Double ?: return false
    val longitude = snapshot["longitude"] as? Double ?: return false
    val accuracy = snapshot["accuracyMeters"] as? Double ?: return false
    val timestamp = (snapshot["timestampMs"] as? Double)?.toLong() ?: return false
    val now = System.currentTimeMillis()
    if (timestamp <= 0L || kotlin.math.abs(now - timestamp) > 5 * 60_000L) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "No fresh location fix")
      return false
    }
    if (!FamilyCrypto.hasKey(context, familyId)) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Family key not ready")
      return false
    }

    val identity = FamilyIdentity.identity()
    val sentAt = now
    val envelope = JSONObject()
      .put("version", 1)
      .put("familyId", familyId)
      .put("senderDeviceId", identity["deviceId"] as String)
      .put("messageId", "loc_${sentAt}_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}")
      .put("sentAtMs", sentAt)
      .put("kind", "location")
    val payload = JSONObject()
      .put("latitude", latitude)
      .put("longitude", longitude)
      .put("accuracyMeters", accuracy)
      .put("timestampMs", timestamp)
      .put("mode", (snapshot["mode"] as? String ?: "MOVING").lowercase())
    val encrypted = FamilyCrypto.encrypt(context, familyId, payload.toString(), aad(envelope))
    envelope.put("nonce", encrypted["nonce"]).put("ciphertext", encrypted["ciphertext"])
    val body = JSONObject().put("envelope", envelope).toString()
    val path = "/v1/families/$familyId/locations"
    request(relayUrl, path, "POST", body, familyId, "publish")
    FamilyLocationStore.setSyncStatus(context, "PUBLISHED", null)
    return true
  }
}
