package io.github.vipemee.pond

/** What an app does with a group's messages: write to its members, and check who wrote. */
interface GroupMessages {
    val groupId: String?
    val epoch: Long

    /** Current memberIds (hex) of the MLS group; the creator comes first. */
    fun memberIds(): List<String>

    /** Encrypts an application message in the current epoch. */
    fun encryptApplicationMessage(plaintext: ByteArray): ByteArray

    /** Decrypts a received application message. Works once: its key is then deleted. */
    fun decryptApplicationMessage(ciphertext: ByteArray): ByteArray = decryptWithSender(ciphertext).content

    /**
     * Decrypts and reports WHO sent it: the MLS-authenticated sender's memberId (hex), or null
     * when it cannot be resolved. Callers that attribute data to a member MUST check it (A1-3):
     * any member can write any file in the shared folder, only the MLS signature says who wrote it.
     */
    fun decryptWithSender(ciphertext: ByteArray): Decrypted
}

/**
 * MLS engine (RFC 9420), from HopMap: group key agreement and authenticated messages. The only
 * implementation is [MlsKmpEngine].
 */
interface MlsEngine : GroupMessages {

    /** Creates the MLS group locally (epoch 0). Returns the state to persist + the KeyPackage. */
    fun createGroup(groupId: String, memberId: String): CreatedGroup

    /** Generates the MLS KeyPackage to publish in keypackages/<memberId>.bin to request membership. */
    fun prepareJoin(memberId: String): ByteArray

    /**
     * Joins a group from an MLS Welcome relayed via mls/. Returns the state to persist.
     * [expectedGroupId] (from the invitation): a Welcome for any other group is refused
     * BEFORE it replaces the current state (A1-5).
     */
    fun joinGroup(welcome: ByteArray, expectedGroupId: String? = null): ByteArray

    /** Public KeyPackage to publish in keypackages/<memberId>.bin (public by design). */
    fun exportKeyPackage(): ByteArray

    /** Emits Welcome + Commit to add a member's KeyPackage (relayed via mls/). */
    fun addMember(keyPackage: ByteArray): AddMemberResult

    /** Applies a relayed MLS message (Commit/Proposal) received from the mls/ folder. */
    fun processRelayedMessage(message: ByteArray)

    /** Removal Commit for a member → new epoch: the excluded member can no longer decrypt anything. */
    fun removeMember(memberId: String): ByteArray

    /** memberId (hex) -> that member's MLS signature public key, for safety numbers (A1-8). */
    fun memberSignatureKeys(): Map<String, ByteArray> = emptyMap()

    /** RFC 9420 epoch authenticator of the current epoch (same for every member), or null. */
    fun epochAuthenticator(): ByteArray? = null

    /** A key only the members of the current epoch can derive, for files that are read more than once. */
    fun exporterSecret(label: String, length: Int = 32): ByteArray

    /** Serialized MLS state (to be stored encrypted). */
    fun exportState(): ByteArray
    fun importState(state: ByteArray)
}

data class CreatedGroup(val state: ByteArray, val keyPackage: ByteArray)

data class AddMemberResult(val welcome: ByteArray, val commit: ByteArray)

/** A decrypted application message and its MLS-authenticated sender (memberId hex, null if unknown). */
class Decrypted(val content: ByteArray, val senderId: String?)

class MlsEngineUnavailableException(message: String) : Exception(message)
