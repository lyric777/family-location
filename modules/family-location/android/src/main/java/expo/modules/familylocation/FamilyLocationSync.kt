package expo.modules.familylocation

import android.content.Context
import android.util.Base64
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

  private data class SnapshotReadResult(val peerCount: Int, val rejectedCount: Int)

  private fun sha256Hex(value: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it.toInt() and 255) }

  internal fun membershipBlockReason(membership: JSONObject, familyId: String): String? {
    if (membership.optString("familyId") != familyId) return "Saved membership belongs to a different family"
    val role = membership.optString("role")
    if (role !in setOf("owner", "member")) return "Saved membership role is invalid ($role)"
    if (membership.has("pendingVerifiedRemoval")) return "Verified family removal is pending"
    return null
  }

  internal fun hasActiveMembership(membership: JSONObject, familyId: String) =
    membershipBlockReason(membership, familyId) == null

  internal fun isLocationTimestampWithinEnvelopeWindow(sentAtMs: Long, locationTimestampMs: Long): Boolean =
    locationTimestampMs >= sentAtMs - 5 * 60_000L &&
      locationTimestampMs <= sentAtMs + 60_000L

  internal fun canonicalAuthMessage(fields: List<String>): String =
    fields.joinToString(separator = ",", prefix = "[", postfix = "]") { value ->
      buildString {
        append('"')
        value.forEach { char ->
          when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000c' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char < ' ') {
              append("\\u")
              append(char.code.toString(16).padStart(4, '0'))
            } else {
              append(char)
            }
          }
        }
        append('"')
      }
    }

  private fun request(baseUrl: String, path: String, method: String, body: String, familyId: String, action: String): JSONObject {
    val identity = FamilyIdentity.identity()
    val challenge = http(baseUrl, "/v1/auth/challenge", "POST",
      JSONObject().put("familyId", familyId).put("deviceId", identity["deviceId"] as String).put("action", action).toString(), null)
    val nonce = challenge.getString("nonce")
    val digest = sha256Hex(body.toByteArray(Charsets.UTF_8))
    val authFields = listOf(
      "action" to action,
      "family-id" to familyId,
      "nonce" to nonce,
      "method" to method,
      "path" to path,
      "body-digest" to digest,
    )
    val signedMessage = canonicalAuthMessage(authFields.map { it.second })
    val nonceSha256 = sha256Hex(nonce.toByteArray(Charsets.UTF_8))
    val deviceId = identity["deviceId"] as String
    val inputSha256 = sha256Hex(signedMessage.toByteArray(Charsets.UTF_8))
    val signature = FamilyIdentity.sign(signedMessage)
    val headers = mapOf(
      "x-device-id" to deviceId,
      "x-auth-nonce" to nonce,
      "x-auth-signature" to signature,
      "x-client-auth-input-sha256" to inputSha256,
      "x-client-auth-nonce-sha256" to nonceSha256,
    ) + authFields.associate { (field, value) ->
      "x-client-auth-$field-sha256" to sha256Hex(value.toByteArray(Charsets.UTF_8))
    }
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
        val response = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
        val error = response.optString("error", "request failed")
        val diagnostic = response.optJSONObject("diagnostics")
        val diagnosticText = if (diagnostic == null) "" else {
          val serverInput = diagnostic.optString("serverInputSha256")
          val serverNonce = diagnostic.optString("serverNonceSha256")
          val clientInput = diagnostic.optString("clientInputSha256")
          val clientNonce = diagnostic.optString("clientNonceSha256")
          val inputMatch = if (clientInput == "null" || clientInput.isBlank()) "unavailable" else if (clientInput == serverInput) "match" else "MISMATCH"
          val nonceMatch = if (clientNonce == "null" || clientNonce.isBlank()) "unavailable" else if (clientNonce == serverNonce) "match" else "MISMATCH"
          val fieldMismatches = diagnostic.optJSONArray("mismatchedFields")
          val fieldText = if (fieldMismatches == null) "" else {
            val names = (0 until fieldMismatches.length()).map { fieldMismatches.optString(it) }
            if (names.isEmpty()) "; auth fields match" else "; differing fields: ${names.joinToString()}"
          }
          " (auth input $inputMatch; nonce $nonceMatch$fieldText)"
        }
        throw IllegalStateException("Relay $code ($method $path): $error$diagnosticText")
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

  private fun deviceIdFor(publicKey: String): String {
    val encoded = Base64.decode(publicKey, Base64.DEFAULT)
    return "dev_" + MessageDigest.getInstance("SHA-256").digest(encoded)
      .joinToString("") { "%02x".format(it.toInt() and 255) }
  }

  internal fun exchangeBindingMessage(familyId: String, deviceId: String, exchangePublicKey: String) =
    canonicalAuthMessage(listOf("exchange-key-v1", familyId, deviceId, exchangePublicKey))

  private fun updateMemberKeyIfAvailable(context: Context, relayUrl: String, familyId: String): Boolean {
    val localMembershipText = FamilyIdentity.getMembership(context)
      ?: throw IllegalStateException("Local family membership is missing")
    val localMembership = JSONObject(localMembershipText)
    val role = localMembership.optString("role")
    val membershipBlockReason = membershipBlockReason(localMembership, familyId)
    if (membershipBlockReason != null) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Background key sync blocked: $membershipBlockReason")
      return false
    }

    val currentEpoch = FamilyCrypto.keyEpoch(context, familyId)
    val exchange = request(
      relayUrl,
      "/v1/families/$familyId/key-read",
      "GET",
      "",
      familyId,
      "key-read",
    )
    val remoteEpochValue = exchange.opt("keyEpoch")
    val remoteEpochNumber = (remoteEpochValue as? Number)?.toDouble()
    if (remoteEpochNumber == null || !remoteEpochNumber.isFinite() ||
      remoteEpochNumber % 1.0 != 0.0 || remoteEpochNumber !in 1.0..Int.MAX_VALUE.toDouble()) {
      throw IllegalStateException("Invalid family key epoch")
    }
    val remoteEpoch = remoteEpochNumber.toInt()
    val rotationValue = exchange.opt("rotationRequired")
    if (rotationValue !is Boolean) throw IllegalStateException("Invalid family rotation status")
    val rotationRequired = rotationValue
    val ownerValue = exchange.opt("ownerDeviceId")
    if (ownerValue !is String) throw IllegalStateException("Invalid family owner identity")
    val ownerDeviceId = ownerValue
    val identity = FamilyIdentity.identity()
    val localDeviceId = identity["deviceId"] as String
    val localPublicKey = identity["publicKey"] as String
    if (role == "owner") {
      if (ownerDeviceId != localDeviceId || deviceIdFor(localPublicKey) != localDeviceId) {
        throw IllegalStateException("Relay owner identity does not match this device")
      }
      if (rotationRequired) {
        FamilyLocationStore.clearPeerLocations()
        FamilyLocationStore.setSyncStatus(context, "WAITING", "Owner key rotation is still in progress")
        return false
      }
      if (currentEpoch != remoteEpoch) {
        FamilyLocationStore.clearPeerLocations()
        FamilyLocationStore.setSyncStatus(context, "WAITING", "Owner family key does not match the Relay epoch")
        return false
      }
      val members = exchange.optJSONArray("members") ?: throw IllegalStateException("Invalid key exchange members")
      val ownerMember = (0 until members.length()).map { members.getJSONObject(it) }
        .singleOrNull { it.optString("deviceId") == localDeviceId }
        ?: throw IllegalStateException("Owner exchange-key registration is missing")
      val ownerExchangeKey = ownerMember.optString("exchangePublicKey")
      if (ownerMember.optString("identityPublicKey") != localPublicKey ||
        ownerExchangeKey != FamilyCrypto.exchangePublicKey() ||
        !FamilyIdentity.verifySignature(
          localPublicKey,
          exchangeBindingMessage(familyId, localDeviceId, ownerExchangeKey),
          ownerMember.optString("bindingSignature"),
        )) {
        throw IllegalStateException("Invalid owner exchange-key binding")
      }
      return true
    }
    if (role != "member") {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Active family membership is required for background sync")
      return false
    }
    val pinnedOwnerDeviceId = localMembership.optString("ownerDeviceId")
    val pinnedOwnerPublicKey = localMembership.optString("ownerPublicKey")
    if (ownerDeviceId.isBlank() || ownerDeviceId != pinnedOwnerDeviceId ||
      pinnedOwnerPublicKey.isBlank() || deviceIdFor(pinnedOwnerPublicKey) != pinnedOwnerDeviceId) {
      throw IllegalStateException("Relay owner identity does not match the pinned owner")
    }
    if (rotationRequired) {
      FamilyLocationStore.clearPeerLocations()
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Owner key rotation is still in progress")
      return false
    }
    if (currentEpoch > remoteEpoch) {
      FamilyLocationStore.clearPeerLocations()
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Relay key epoch is older than the local key")
      return false
    }
    if (currentEpoch < remoteEpoch) FamilyLocationStore.clearPeerLocations()

    val members = exchange.optJSONArray("members") ?: throw IllegalStateException("Invalid key exchange members")
    var ownerExchangePublicKey: String? = null
    var localMemberVerified = false
    for (index in 0 until members.length()) {
      val member = members.getJSONObject(index)
      val deviceId = member.optString("deviceId")
      val identityPublicKey = member.optString("identityPublicKey")
      val exchangePublicKey = member.optString("exchangePublicKey")
      val bindingSignature = member.optString("bindingSignature")
      if (deviceId.isBlank() || identityPublicKey.isBlank() || exchangePublicKey.isBlank() ||
        bindingSignature.isBlank() || deviceIdFor(identityPublicKey) != deviceId ||
        !FamilyIdentity.verifySignature(
          identityPublicKey,
          exchangeBindingMessage(familyId, deviceId, exchangePublicKey),
          bindingSignature,
        )) {
        throw IllegalStateException("Invalid member exchange-key binding")
      }
      if (deviceId == ownerDeviceId) {
        if (identityPublicKey != pinnedOwnerPublicKey) {
          throw IllegalStateException("Relay owner public key does not match the pinned key")
        }
        ownerExchangePublicKey = exchangePublicKey
      }
      if (deviceId == localDeviceId) {
        if (identityPublicKey != localPublicKey || exchangePublicKey != FamilyCrypto.exchangePublicKey()) {
          throw IllegalStateException("Relay returned a different local device key registration")
        }
        localMemberVerified = true
      }
    }
    val ownerExchangeKey = ownerExchangePublicKey
      ?: throw IllegalStateException("Pinned owner has no registered exchange key")
    if (!localMemberVerified) {
      throw IllegalStateException("Local device has no verified exchange-key registration")
    }

    if (currentEpoch < remoteEpoch) {
      val packages = exchange.optJSONArray("packages") ?: throw IllegalStateException("Invalid key package list")
      val candidates = (0 until packages.length()).map { packages.getJSONObject(it) }.filter { packet ->
        val packetEpoch = packet.opt("epoch")
        packet.optString("recipientDeviceId") == localDeviceId &&
          packet.optString("senderDeviceId") == ownerDeviceId &&
          packetEpoch is Number && packetEpoch.toDouble() == remoteEpoch.toDouble()
      }
      if (candidates.size != 1) {
        FamilyLocationStore.setSyncStatus(context, "WAITING", "Rotated family key package is not available")
        return false
      }
      val packet = candidates.single()
      val nonce = packet.optString("nonce")
      val ciphertext = packet.optString("ciphertext")
      if (!nonce.matches(Regex("^[A-Za-z0-9+/]{16}$")) ||
        !ciphertext.matches(Regex("^[A-Za-z0-9+/]{64}$")) ||
        Base64.decode(nonce, Base64.DEFAULT).size != 12 ||
        Base64.decode(ciphertext, Base64.DEFAULT).size != 48) {
        throw IllegalStateException("Invalid rotated family key package")
      }
      FamilyCrypto.importKeyFromMember(
        context,
        familyId,
        ownerExchangeKey,
        nonce,
        ciphertext,
        ownerDeviceId,
        localDeviceId,
        remoteEpoch,
      )
      if (FamilyCrypto.keyEpoch(context, familyId) != remoteEpoch) {
        throw IllegalStateException("Imported family key epoch does not match Relay")
      }
      val confirmation = FamilyCrypto.keyConfirmation(context, familyId, remoteEpoch)
      val confirmationBody = JSONObject()
        .put("epoch", remoteEpoch)
        .put("confirmation", confirmation)
        .toString()
      request(
        relayUrl,
        "/v1/families/$familyId/key-ready",
        "POST",
        confirmationBody,
        familyId,
        "key-ready",
      )
    }

    if (FamilyCrypto.keyEpoch(context, familyId) != remoteEpoch) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Local family key is not at the current Relay epoch")
      return false
    }
    return true
  }

  private fun publishLatest(context: Context): String? {
    val relayUrl = FamilyLocationStore.getRelayUrl(context)
      ?: return "Location upload skipped: Relay URL is not configured"
    val familyId = FamilyLocationStore.getSyncFamilyId(context)
      ?: return "Location upload skipped: family is not configured"
    val snapshot = FamilyLocationStore.snapshot(context)
    val latitude = snapshot["latitude"] as? Double
      ?: return "Location upload skipped: waiting for the first location fix"
    val longitude = snapshot["longitude"] as? Double
      ?: return "Location upload skipped: waiting for the first location fix"
    val accuracy = snapshot["accuracyMeters"] as? Double
      ?: return "Location upload skipped: waiting for the first location fix"
    val timestamp = (snapshot["timestampMs"] as? Double)?.toLong()
      ?: return "Location upload skipped: waiting for the first location fix"
    val now = System.currentTimeMillis()
    val validFix = latitude.isFinite() && latitude in -90.0..90.0 &&
      longitude.isFinite() && longitude in -180.0..180.0 &&
      accuracy.isFinite() && accuracy >= 0.0 &&
      timestamp in 1..9_007_199_254_740_991L &&
      timestamp >= now - 5 * 60_000L && timestamp <= now + 60_000L
    if (!validFix) return "Location upload skipped: this device has no fresh location fix"
    if (!FamilyCrypto.hasKey(context, familyId)) return "Location upload skipped: family key is not ready"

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
    return null
  }

  private fun readLatest(context: Context, relayUrl: String, familyId: String): SnapshotReadResult {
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
          isLocationTimestampWithinEnvelopeWindow(sentAtMs, timestampMs.toLong()) &&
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
    return SnapshotReadResult(peers.size, rejected)
  }

  fun receiveFamilyLocations(context: Context): Map<String, Int> {
    val relayUrl = FamilyLocationStore.getRelayUrl(context)
    if (relayUrl == null) {
      FamilyLocationStore.clearPeerLocations()
      return mapOf("peerCount" to 0, "rejectedCount" to 0)
    }
    val familyId = FamilyLocationStore.getSyncFamilyId(context)
    if (familyId == null) {
      FamilyLocationStore.clearPeerLocations()
      return mapOf("peerCount" to 0, "rejectedCount" to 0)
    }
    if (!FamilyCrypto.hasKey(context, familyId)) {
      FamilyLocationStore.clearPeerLocations()
      return mapOf("peerCount" to 0, "rejectedCount" to 0)
    }

    val result = readLatest(context, relayUrl, familyId)
    return mapOf("peerCount" to result.peerCount, "rejectedCount" to result.rejectedCount)
  }

  fun synchronize(context: Context) {
    val relayUrl = FamilyLocationStore.getRelayUrl(context) ?: return
    val familyId = FamilyLocationStore.getSyncFamilyId(context) ?: return
    if (!updateMemberKeyIfAvailable(context, relayUrl, familyId)) {
      return
    }
    if (!FamilyCrypto.hasKey(context, familyId)) {
      FamilyLocationStore.setSyncStatus(context, "WAITING", "Family key not ready")
      return
    }

    var publishInfo: String? = null
    var publishError: String? = null
    try {
      publishInfo = publishLatest(context)
    } catch (error: Exception) {
      publishError = "Location upload failed: ${error.message ?: error.javaClass.simpleName}"
    }

    try {
      val result = readLatest(context, relayUrl, familyId)
      val status = if (result.rejectedCount == 0) "SYNCED" else "SYNCED_WITH_SKIPS"
      val errors = buildList {
        publishError?.let(::add)
        if (result.rejectedCount > 0) {
          add("Relay returned ${result.rejectedCount} peer location entr${if (result.rejectedCount == 1) "y" else "ies"} that could not be verified or decrypted")
        }
      }
      val info = buildList {
        publishInfo?.let(::add)
        if (result.peerCount == 0 && result.rejectedCount == 0) {
          add("No fresh locations from other family members yet. Sharing is optional for each member.")
        }
      }
      FamilyLocationStore.setSyncStatus(
        context,
        status,
        errors.takeIf { it.isNotEmpty() }?.joinToString("; "),
        info.takeIf { it.isNotEmpty() }?.joinToString(" "),
      )
    } catch (error: Exception) {
      val readError = error.message ?: error.javaClass.simpleName
      val message = if (publishError == null) readError else "$publishError; snapshot: $readError"
      throw IllegalStateException(message, error)
    }
  }
}
