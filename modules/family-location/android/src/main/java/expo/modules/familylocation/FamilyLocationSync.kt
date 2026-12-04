package expo.modules.familylocation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object FamilyLocationSync {
  private data class PeerLocation(
    val deviceId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
    val timestampMs: Long,
    val mode: String,
  )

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
    try {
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
      if (code !in 200..299) {
        val error = try { JSONObject(text).optString("error") } catch (_: Exception) { "request failed" }
        throw IllegalStateException("Relay $code: $error")
      }
      return JSONObject(text)
    } finally {
      connection.disconnect()
    }
  }

  private fun aad(envelope: JSONObject): String = org.json.JSONArray()
    .put("family-location-v1").put(envelope.getInt("version")).put(envelope.getString("familyId"))
    .put(envelope.getString("senderDeviceId")).put(envelope.getString("messageId"))
    .put(envelope.getLong("sentAtMs")).put(envelope.getString("kind")).toString()

  private fun publishLatest(context: Context): Boolean {
    val relayUrl = FamilyLocationStore.getRelayUrl(context) ?: return false
    val familyId = FamilyLocationStore.getSyncFamilyId(context) ?: return false
    val snapshot = FamilyLocationStore.snapshot(context)
    val latitude = snapshot["latitude"] as? Double ?: return false
    val longitude = snapshot["longitude"] as? Double ?: return false
    val accuracy = snapshot["accuracyMeters"] as? Double ?: return false
    val timestamp = (snapshot["timestampMs"] as? Double)?.toLong() ?: return false
    val now = System.currentTimeMillis()
    val validFix = latitude.isFinite() && latitude in -90.0..90.0 &&
      longitude.isFinite() && longitude in -180.0..180.0 &&
      accuracy.isFinite() && accuracy >= 0.0 &&
      timestamp in 1..9_007_199_254_740_991L &&
      timestamp >= now - 5 * 60_000L && timestamp <= now + 60_000L
    if (!validFix) {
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

  private fun readLatest(context: Context, relayUrl: String, familyId: String): Int {
    val response = request(
      relayUrl,
      "/v1/families/$familyId/snapshot",
      "GET",
      "",
      familyId,
      "snapshot",
    )
    require(response.optString("familyId") == familyId) { "Snapshot family mismatch" }
    val devices = response.optJSONArray("devices") ?: throw IllegalStateException("Invalid snapshot response")
    val ownDeviceId = FamilyIdentity.identity()["deviceId"] as String
    val now = System.currentTimeMillis()
    val peers = LinkedHashMap<String, PeerLocation>()
    var rejected = 0

    for (index in 0 until devices.length()) {
      try {
        val entry = devices.getJSONObject(index)
        val deviceId = entry.getString("deviceId")
        val envelope = entry.getJSONObject("envelope")
        val familyMatches = envelope.getString("familyId") == familyId
        val envelopeSender = envelope.getString("senderDeviceId")
        val sentAtMs = envelope.getLong("sentAtMs")
        if (deviceId == ownDeviceId) continue
        val structurallyValid = envelope.opt("version") is Number &&
          envelope.getInt("version") == 1 &&
          envelope.getString("kind") == "location" &&
          envelope.getString("messageId").length in 1..128 &&
          envelope.getString("nonce").matches(Regex("^[A-Za-z0-9+/]{16}$")) &&
          envelope.getString("ciphertext").matches(Regex("^[A-Za-z0-9+/]+={0,2}$")) &&
          envelope.getString("ciphertext").length in 24..8192 &&
          sentAtMs in 1..9_007_199_254_740_991L &&
          sentAtMs <= now + 60_000L && now - sentAtMs <= 5 * 60_000L
        if (!familyMatches || deviceId != envelopeSender || !structurallyValid) {
          rejected++
          continue
        }

        val plaintext = FamilyCrypto.decrypt(
          context,
          familyId,
          envelope.getString("nonce"),
          envelope.getString("ciphertext"),
          aad(envelope),
        )
        val payload = JSONObject(plaintext)
        val latitude = payload.optDouble("latitude", Double.NaN)
        val longitude = payload.optDouble("longitude", Double.NaN)
        val accuracy = payload.optDouble("accuracyMeters", Double.NaN)
        val timestampMs = payload.optDouble("timestampMs", Double.NaN)
        val mode = payload.optString("mode")
        val numericPayload = payload.opt("latitude") is Number &&
          payload.opt("longitude") is Number &&
          payload.opt("accuracyMeters") is Number &&
          payload.opt("timestampMs") is Number
        val validPayload = numericPayload &&
          latitude.isFinite() && latitude in -90.0..90.0 &&
          longitude.isFinite() && longitude in -180.0..180.0 &&
          accuracy.isFinite() && accuracy >= 0.0 &&
          timestampMs.isFinite() && timestampMs > 0.0 && timestampMs % 1.0 == 0.0 &&
          timestampMs <= 9_007_199_254_740_991.0 &&
          mode in setOf("idle", "moving", "live") &&
          kotlin.math.abs(sentAtMs - timestampMs.toLong()) <= 60_000L &&
          timestampMs <= now + 60_000L && now - timestampMs <= 5 * 60_000L
        if (!validPayload) {
          rejected++
          continue
        }
        peers[deviceId] = PeerLocation(deviceId, latitude, longitude, accuracy, timestampMs.toLong(), mode)
      } catch (_: Exception) {
        rejected++
      }
    }

    val locations = JSONArray()
    peers.values.forEach { location ->
      locations.put(
        JSONObject()
          .put("deviceId", location.deviceId)
          .put("latitude", location.latitude)
          .put("longitude", location.longitude)
          .put("accuracyMeters", location.accuracyMeters)
          .put("timestampMs", location.timestampMs)
          .put("mode", location.mode),
      )
    }
    FamilyLocationStore.setPeerLocations(locations.toString())
    return rejected
  }

  fun synchronize(context: Context) {
    val relayUrl = FamilyLocationStore.getRelayUrl(context) ?: return
    val familyId = FamilyLocationStore.getSyncFamilyId(context) ?: return
    if (!FamilyCrypto.hasKey(context, familyId)) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Family key not ready")
      return
    }

    var publishError: String? = null
    try {
      publishLatest(context)
    } catch (error: Exception) {
      publishError = error.message ?: error.javaClass.simpleName
    }

    try {
      val rejected = readLatest(context, relayUrl, familyId)
      val status = if (rejected == 0) "SYNCED" else "SYNCED_WITH_SKIPS"
      FamilyLocationStore.setSyncStatus(context, status, publishError)
    } catch (error: Exception) {
      val readError = error.message ?: error.javaClass.simpleName
      val message = if (publishError == null) readError else "$publishError; snapshot: $readError"
      throw IllegalStateException(message, error)
    }
  }
}
