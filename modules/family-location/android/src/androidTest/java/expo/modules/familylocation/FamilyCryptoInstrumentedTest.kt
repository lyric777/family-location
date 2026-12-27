package expo.modules.familylocation

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FamilyCryptoInstrumentedTest {
  private lateinit var context: Context
  private lateinit var familyId: String
  private lateinit var ownerKeyPair: KeyPair
  private lateinit var ownerDeviceId: String
  private lateinit var recipientDeviceId: String

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    familyId = "test_family_${java.util.UUID.randomUUID()}"
    ownerKeyPair = KeyPairGenerator.getInstance("EC").apply {
      initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    ownerDeviceId = "dev_test_owner"
    recipientDeviceId = FamilyIdentity.identity()["deviceId"] as String
  }

  @After
  fun tearDown() {
    FamilyCrypto.deleteKey(context, familyId)
  }

  @Test
  fun importsValidPackageAndPersistsMatchingEpoch() {
    val key = ByteArray(32) { (it + 1).toByte() }
    val keyPackage = createPackage(key, epoch = 1)

    importPackage(keyPackage, epoch = 1)

    assertTrue(FamilyCrypto.hasKey(context, familyId))
    assertEquals(1, FamilyCrypto.keyEpoch(context, familyId))
    val confirmation = FamilyCrypto.keyConfirmation(context, familyId, 1)
    assertTrue(confirmation.isNotBlank())
    val aad = "native-key-import-roundtrip"
    val encrypted = FamilyCrypto.encrypt(context, familyId, "valid key", aad)
    assertEquals(
      "valid key",
      FamilyCrypto.decrypt(context, familyId, encrypted["nonce"]!!, encrypted["ciphertext"]!!, aad),
    )
  }

  @Test
  fun rejectsTamperedCiphertextWithoutStoringKeyOrEpoch() {
    val keyPackage = createPackage(ByteArray(32) { 7 }, epoch = 1)
    val tampered = keyPackage.copy(ciphertext = flipBase64Character(keyPackage.ciphertext))

    assertThrows(Exception::class.java) { importPackage(tampered, epoch = 1) }

    assertFalse(FamilyCrypto.hasKey(context, familyId))
    assertEquals(0, FamilyCrypto.keyEpoch(context, familyId))
  }

  @Test
  fun rejectsWrongSenderAndRecipientBindings() {
    val key = ByteArray(32) { 9 }
    val validPackage = createPackage(key, epoch = 1)

    assertThrows(Exception::class.java) {
      FamilyCrypto.importKeyFromMember(
        context, familyId, ownerPublicKey(), validPackage.nonce, validPackage.ciphertext,
        "dev_wrong_sender", recipientDeviceId, 1,
      )
    }
    assertThrows(IllegalArgumentException::class.java) {
      FamilyCrypto.importKeyFromMember(
        context, familyId, ownerPublicKey(), validPackage.nonce, validPackage.ciphertext,
        ownerDeviceId, "dev_wrong_recipient", 1,
      )
    }

    assertFalse(FamilyCrypto.hasKey(context, familyId))
    assertEquals(0, FamilyCrypto.keyEpoch(context, familyId))
  }

  @Test
  fun ignoresReplayedEpochAndDoesNotReplaceNewerKey() {
    val first = createPackage(ByteArray(32) { 1 }, epoch = 1)
    importPackage(first, epoch = 1)

    val second = createPackage(ByteArray(32) { 2 }, epoch = 2)
    importPackage(second, epoch = 2)
    val epochTwoConfirmation = FamilyCrypto.keyConfirmation(context, familyId, 2)

    FamilyCrypto.importKeyFromMember(
      context, familyId, ownerPublicKey(), first.nonce, first.ciphertext,
      ownerDeviceId, recipientDeviceId, 1,
    )

    assertEquals(2, FamilyCrypto.keyEpoch(context, familyId))
    assertEquals(epochTwoConfirmation, FamilyCrypto.keyConfirmation(context, familyId, 2))
  }

  @Test
  fun failedNewEpochImportLeavesExistingKeyAndEpochIntact() {
    val first = createPackage(ByteArray(32) { 3 }, epoch = 1)
    importPackage(first, epoch = 1)
    val epochOneConfirmation = FamilyCrypto.keyConfirmation(context, familyId, 1)
    val tamperedNewEpoch = createPackage(ByteArray(32) { 4 }, epoch = 2).let {
      it.copy(ciphertext = flipBase64Character(it.ciphertext))
    }

    assertThrows(Exception::class.java) { importPackage(tamperedNewEpoch, epoch = 2) }

    assertEquals(1, FamilyCrypto.keyEpoch(context, familyId))
    assertEquals(epochOneConfirmation, FamilyCrypto.keyConfirmation(context, familyId, 1))
  }

  @Test
  fun locationPayloadRejectsTamperedCiphertextAndMismatchedAad() {
    FamilyCrypto.createKey(context, familyId, 1)
    val aad = """["family-location-v1","$familyId","dev_sender","message-1",123456789,"location"]"""
    val encrypted = FamilyCrypto.encrypt(context, familyId, """{"latitude":1.25}""", aad)

    assertEquals(
      """{"latitude":1.25}""",
      FamilyCrypto.decrypt(context, familyId, encrypted["nonce"]!!, encrypted["ciphertext"]!!, aad),
    )

    val tamperedBytes = Base64.decode(encrypted["ciphertext"]!!, Base64.NO_WRAP)
    tamperedBytes[0] = (tamperedBytes[0].toInt() xor 1).toByte()
    val tamperedCiphertext = Base64.encodeToString(tamperedBytes, Base64.NO_WRAP)
    assertThrows(Exception::class.java) {
      FamilyCrypto.decrypt(context, familyId, encrypted["nonce"]!!, tamperedCiphertext, aad)
    }

    assertThrows(Exception::class.java) {
      FamilyCrypto.decrypt(
        context,
        familyId,
        encrypted["nonce"]!!,
        encrypted["ciphertext"]!!,
        """["family-location-v1","$familyId","dev_sender","message-2",123456789,"location"]""",
      )
    }
  }

  @Test
  fun backgroundSyncAcceptsActiveOwnerAndMemberMembershipOnly() {
    assertTrue(FamilyLocationSync.hasActiveMembership(
      org.json.JSONObject().put("familyId", familyId).put("role", "owner"),
      familyId,
    ))
    assertTrue(FamilyLocationSync.hasActiveMembership(
      org.json.JSONObject().put("familyId", familyId).put("role", "member"),
      familyId,
    ))
    assertFalse(FamilyLocationSync.hasActiveMembership(
      org.json.JSONObject().put("familyId", familyId).put("role", "guest"),
      familyId,
    ))
    assertFalse(FamilyLocationSync.hasActiveMembership(
      org.json.JSONObject().put("familyId", "another-family").put("role", "member"),
      familyId,
    ))
    assertFalse(FamilyLocationSync.hasActiveMembership(
      org.json.JSONObject().put("familyId", familyId).put("role", "member")
        .put("pendingVerifiedRemoval", org.json.JSONObject().put("familyId", familyId)),
      familyId,
    ))
    assertEquals(
      "Saved membership belongs to a different family",
      FamilyLocationSync.membershipBlockReason(
        org.json.JSONObject().put("familyId", "another-family").put("role", "member"),
        familyId,
      ),
    )
    assertEquals(
      "Verified family removal is pending",
      FamilyLocationSync.membershipBlockReason(
        org.json.JSONObject().put("familyId", familyId).put("role", "member")
          .put("pendingVerifiedRemoval", org.json.JSONObject().put("familyId", familyId)),
        familyId,
      ),
    )
  }

  @Test
  fun authMessageMatchesRelayJsonAndLeavesPathSlashesUnescaped() {
    val message = FamilyLocationSync.canonicalAuthMessage(
      listOf(
        "key-read",
        "fam_7e222a4f-66b5-435f-801e-5a5dbe93a457",
        "nonce-abc",
        "GET",
        "/v1/families/fam_7e222a4f-66b5-435f-801e-5a5dbe93a457/key-read",
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      ),
    )

    assertEquals(
      """["key-read","fam_7e222a4f-66b5-435f-801e-5a5dbe93a457","nonce-abc","GET","/v1/families/fam_7e222a4f-66b5-435f-801e-5a5dbe93a457/key-read","e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"]""",
      message,
    )
    assertEquals(
      "669f9d8b8e8b7243ecf0789f2efe332c0fec47341a90c91cc4a366ab64ec0d4e",
      java.security.MessageDigest.getInstance("SHA-256").digest(message.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) },
    )
  }

  @Test
  fun exchangeBindingMessageMatchesRelayJsonForBase64KeysWithSlashes() {
    assertEquals(
      """["exchange-key-v1","fam_test","dev_test","MIIB/example/key=="]""",
      FamilyLocationSync.exchangeBindingMessage("fam_test", "dev_test", "MIIB/example/key=="),
    )
  }

  @Test
  fun acceptsLocationFixesUpToFiveMinutesOlderThanEnvelopeSendTime() {
    val sentAtMs = 1_000_000L

    assertTrue(FamilyLocationSync.isLocationTimestampWithinEnvelopeWindow(sentAtMs, sentAtMs - 4 * 60_000L))
    assertTrue(FamilyLocationSync.isLocationTimestampWithinEnvelopeWindow(sentAtMs, sentAtMs + 60_000L))
    assertFalse(FamilyLocationSync.isLocationTimestampWithinEnvelopeWindow(sentAtMs, sentAtMs - 5 * 60_000L - 1))
    assertFalse(FamilyLocationSync.isLocationTimestampWithinEnvelopeWindow(sentAtMs, sentAtMs + 60_001L))
  }

  private data class KeyPackage(val nonce: String, val ciphertext: String)

  private fun ownerPublicKey() =
    Base64.encodeToString(ownerKeyPair.public.encoded, Base64.NO_WRAP)

  private fun importPackage(keyPackage: KeyPackage, epoch: Int) {
    FamilyCrypto.importKeyFromMember(
      context, familyId, ownerPublicKey(), keyPackage.nonce, keyPackage.ciphertext,
      ownerDeviceId, recipientDeviceId, epoch,
    )
  }

  private fun createPackage(key: ByteArray, epoch: Int): KeyPackage {
    val recipientPublicKey = Base64.decode(FamilyCrypto.exchangePublicKey(), Base64.DEFAULT)
    val peer = java.security.KeyFactory.getInstance("EC")
      .generatePublic(java.security.spec.X509EncodedKeySpec(recipientPublicKey))
    val agreement = KeyAgreement.getInstance("ECDH")
    agreement.init(ownerKeyPair.private)
    agreement.doPhase(peer, true)
    val sharedSecret = agreement.generateSecret()
    val wrappingKey = try {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(familyId.toByteArray(Charsets.UTF_8), "HmacSHA256"))
      val pseudorandomKey = mac.doFinal(sharedSecret)
      mac.init(SecretKeySpec(pseudorandomKey, "HmacSHA256"))
      mac.doFinal("family-key-wrap-v1".toByteArray(Charsets.UTF_8) + byteArrayOf(1)).copyOf(32)
    } finally {
      sharedSecret.fill(0)
    }

    try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrappingKey, "AES"))
      cipher.updateAAD(
        JSONArray().put("family-key-v1").put(familyId).put(ownerDeviceId)
          .put(recipientDeviceId).put(epoch).toString().toByteArray(Charsets.UTF_8),
      )
      return KeyPackage(
        Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
        Base64.encodeToString(cipher.doFinal(key), Base64.NO_WRAP),
      )
    } finally {
      wrappingKey.fill(0)
    }
  }

  private fun flipBase64Character(value: String): String {
    val index = value.lastIndexOf('=').let { if (it >= 0) it - 1 else value.lastIndex }
    val replacement = if (value[index] == 'A') 'B' else 'A'
    return value.substring(0, index) + replacement + value.substring(index + 1)
  }
}
