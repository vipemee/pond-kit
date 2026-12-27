package io.github.vipemee.pond

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

class Member(val id: String, val account: String)

/** What a phone keeps about one group. The app stores [toJson] encrypted: it holds keys. */
class GroupState(
    val groupId: String,
    /** This phone's id in this group. */
    val memberId: String,
    val isCreator: Boolean,
    /** Where the group folder is in this account's files. */
    val folder: String,
    var name: String = "",
    var creatorId: String = "",
    var mls: ByteArray = ByteArray(0),
    var members: List<Member> = emptyList(),
    /** Epoch to storage key, kept so that files written earlier stay readable. */
    val keys: MutableMap<Long, ByteArray> = HashMap(),
    var epoch: Long = 0,
    /** Creator only: invitee account to its join secret and share id. */
    val invites: MutableMap<String, Invite> = HashMap(),
    /** Files of mls/ already applied, and the tag of the last config read. */
    val applied: MutableSet<String> = HashSet(),
    var configTag: String = "",
    /** Joining only: the private part of the pending request. */
    var pending: ByteArray? = null,
) {
    class Invite(val secret: String, val shareId: Long, var memberId: String? = null)

    val joined: Boolean get() = pending == null

    fun toJson(): JSONObject {
        val b64 = Base64.getEncoder()
        return JSONObject()
            .put("groupId", groupId).put("memberId", memberId).put("isCreator", isCreator).put("folder", folder)
            .put("name", name).put("creatorId", creatorId).put("mls", b64.encodeToString(mls)).put("epoch", epoch)
            .put("configTag", configTag).put("pending", pending?.let { b64.encodeToString(it) } ?: "")
            .put("members", JSONArray().also { a -> members.forEach { a.put(JSONObject().put("id", it.id).put("account", it.account)) } })
            .put("keys", JSONObject().also { o -> keys.forEach { (e, k) -> o.put(e.toString(), b64.encodeToString(k)) } })
            .put("invites", JSONObject().also { o ->
                invites.forEach { (a, i) -> o.put(a, JSONObject().put("secret", i.secret).put("shareId", i.shareId).put("memberId", i.memberId ?: "")) }
            })
            .put("applied", JSONArray(applied.sorted()))
    }

    companion object {
        fun fromJson(o: JSONObject): GroupState {
            val b64 = Base64.getDecoder()
            val s = GroupState(o.getString("groupId"), o.getString("memberId"), o.getBoolean("isCreator"), o.getString("folder"))
            s.name = o.getString("name")
            s.creatorId = o.getString("creatorId")
            s.mls = b64.decode(o.getString("mls"))
            s.epoch = o.getLong("epoch")
            s.configTag = o.getString("configTag")
            s.pending = o.getString("pending").takeIf { it.isNotEmpty() }?.let { b64.decode(it) }
            val m = o.getJSONArray("members")
            s.members = (0 until m.length()).map { m.getJSONObject(it) }.map { Member(it.getString("id"), it.getString("account")) }
            val k = o.getJSONObject("keys")
            k.keys().forEach { s.keys[it.toLong()] = b64.decode(k.getString(it)) }
            val inv = o.getJSONObject("invites")
            inv.keys().forEach { a ->
                inv.getJSONObject(a).let { s.invites[a] = Invite(it.getString("secret"), it.getLong("shareId"), it.getString("memberId").ifEmpty { null }) }
            }
            val ap = o.getJSONArray("applied")
            (0 until ap.length()).forEach { s.applied.add(ap.getString(it)) }
            return s
        }
    }
}

/** An invitation found among the shares received by this account. */
class Invitation(val groupId: String, val secret: String, val inviter: String, val folder: String)

/** No account on the server matches what was typed. */
class UnknownAccount(val typed: String) : IOException("unknown account")

/** The group was left, deleted, or this member excluded. */
class GroupGone(message: String) : IOException(message)

/**
 * Group management on HopMap's principles: the creator alone manages membership (MLS policy), the
 * folder is shared to each member's account only (the server enforces it), join requests are
 * authenticated by a per-invitee secret, and members compare safety numbers.
 *
 * Layout: `config.bin` (name and members, written by the creator), `keypackages/` (join requests),
 * `mls/` (welcomes and commits, applied in name order). Calls block: use a background thread, one
 * call at a time per group. [save] is called whenever the state changed and must write it at once.
 */
class Groups(
    private val cloud: Cloud,
    private val root: String,
    private val linkScheme: String,
    private val save: (GroupState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val engines = HashMap<String, MlsKmpEngine>()

    private fun engine(s: GroupState): MlsKmpEngine = engines.getOrPut(s.groupId) {
        MlsKmpEngine(persister = { s.mls = it; save(s) }).also { e ->
            if (s.mls.isNotEmpty()) e.importState(s.mls)
            s.pending?.let { e.importPendingBundle(it) }
        }
    }

    /** Records the key of the current epoch. */
    private fun capture(s: GroupState) {
        val e = engine(s)
        s.mls = e.exportState()
        s.epoch = e.epoch
        s.keys[e.epoch] = e.exporterSecret("pond-files")
    }

    fun create(name: String, account: String): GroupState {
        val groupId = newId()
        val s = GroupState(groupId, newId(), true, "$root/$groupId", name = name.trim())
        s.creatorId = s.memberId
        s.members = listOf(Member(s.memberId, account))
        // Encryption first: a folder is never created without it.
        engine(s).createGroup(groupId, s.memberId)
        capture(s)
        cloud.mkdir(root)
        cloud.mkdir(s.folder)
        cloud.mkdir("${s.folder}/keypackages")
        cloud.mkdir("${s.folder}/mls")
        writeConfig(s)
        save(s)
        return s
    }

    private fun writeConfig(s: GroupState) {
        val json = JSONObject().put("name", s.name).put("createdBy", s.creatorId)
            .put("members", JSONArray().also { a -> s.members.forEach { a.put(JSONObject().put("id", it.id).put("account", it.account)) } })
        cloud.put("${s.folder}/config.bin", engine(s).encryptApplicationMessage(json.toString().toByteArray()))
    }

    /** Creator: shares the folder with [account]; the invitation travels as the note of that share. */
    fun invite(s: GroupState, account: String) {
        require(s.isCreator)
        require(account.isNotBlank())
        val who = cloud.resolve(account)
        PondLog.log("groups", "invite: account " + if (who == null) "not found" else "found")
        if (who == null) throw UnknownAccount(account.trim())
        val secret = JoinAuth.newSecret()
        val note = "$linkScheme://join#g=${s.groupId}&s=$secret"
        s.invites[who]?.let { old -> runCatching { cloud.unshare(old.shareId) } }
        s.invites[who] = GroupState.Invite(secret, cloud.share(s.folder, who, note))
        PondLog.log("groups", "invite: folder shared")
        save(s)
    }

    /** Invitations waiting for this account, groups in [known] left out. */
    fun invitations(known: Set<String>): List<Invitation> {
        var withoutNote = 0
        var already = 0
        val found = cloud.received().mapNotNull { r ->
            val groupId = r.path.trimEnd('/').substringAfterLast('/')
            val m = Regex(Regex.escape(linkScheme) + "://join#g=([0-9a-f]{32})&s=([A-Za-z0-9_-]{22})").matchEntire(r.note.trim())
            // The note is written by the sharer: it must name the very folder it is attached to.
            if (m == null || m.groupValues[1] != groupId) {
                withoutNote++
                null
            } else if (groupId in known) {
                already++
                null
            } else {
                Invitation(groupId, m.groupValues[2], r.owner, r.mount)
            }
        }
        PondLog.log("state", "invitations: ${found.size} waiting, $already already known, $withoutNote without this app's invitation note")
        return found
    }

    private fun requestName(secret: String): String =
        MessageDigest.getInstance("SHA-256").digest("pond-request\n$secret".toByteArray()).take(16)
            .joinToString("") { "%02x".format(it) }

    /** Invitee accepts: publishes an authenticated join request and waits for the creator. */
    fun requestJoin(invitation: Invitation): GroupState {
        val s = GroupState(invitation.groupId, newId(), false, invitation.folder)
        val e = MlsKmpEngine(persister = { s.mls = it; if (s.joined) save(s) })
        engines[s.groupId] = e
        val keyPackage = e.prepareJoin(s.memberId)
        s.pending = e.exportPendingBundle()
        val name = requestName(invitation.secret)
        cloud.put("${s.folder}/keypackages/$name.bin", JoinAuth.seal(invitation.secret, s.groupId, name, keyPackage))
        save(s)
        PondLog.log("groups", "join request sent, waiting for the creator")
        return s
    }

    /** Creator: admits the join requests that carry their invitee's secret. Returns the accounts admitted. */
    fun approve(s: GroupState): List<String> {
        require(s.isCreator)
        val waiting = cloud.list("${s.folder}/keypackages").map { it.name }.toSet()
        val admitted = ArrayList<String>()
        val pending = s.invites.values.count { it.memberId == null }
        if (pending > 0) PondLog.log("state", "approval: $pending invited and not yet joined, ${waiting.size} join requests in the folder")
        for ((account, invite) in s.invites.toList()) {
            val name = requestName(invite.secret)
            if (invite.memberId != null || "$name.bin" !in waiting) continue
            val path = "${s.folder}/keypackages/$name.bin"
            val keyPackage = JoinAuth.open(invite.secret, s.groupId, name, cloud.get(path))
            if (keyPackage == null) {
                PondLog.log("Groups", "join request refused: not authenticated")
                continue
            }
            val e = engine(s)
            val before = e.memberIds().toSet()
            val result = e.addMember(keyPackage)
            val memberId = e.memberIds().first { it !in before }
            capture(s)
            invite.memberId = memberId
            s.members = s.members + Member(memberId, account)
            save(s)
            val stamp = stamp()
            cloud.put("${s.folder}/mls/$stamp-c.bin", result.commit)
            cloud.put("${s.folder}/mls/$stamp-w.bin", result.welcome)
            writeConfig(s)
            cloud.delete(path)
            admitted.add(account)
            PondLog.log("groups", "member admitted")
        }
        return admitted
    }

    private fun stamp() = "%015d-%s".format(now(), newId().take(8))

    /**
     * Brings a phone up to date: finishes a pending join, applies commits and reads the config.
     * Throws [GroupGone] when the folder is no longer there for this account.
     */
    fun refresh(s: GroupState) {
        val messages = cloud.list("${s.folder}/mls").filter { !it.isFolder && it.name.endsWith(".bin") }.sortedBy { it.name }
        if (messages.isEmpty() && cloud.list(s.folder).isEmpty()) throw GroupGone("the group folder is gone")
        if (s.isCreator) return // the creator wrote every commit and already applied it
        if (!s.joined) {
            if (!completeJoin(s, messages)) return
        }
        val e = engine(s)
        // In name order, which is time order; old or foreign messages simply do not apply.
        for (m in messages) {
            if (m.name in s.applied || !m.name.endsWith("-c.bin")) continue
            try {
                e.processRelayedMessage(cloud.get("${s.folder}/mls/${m.name}"))
                capture(s)
                s.applied.add(m.name)
                save(s)
            } catch (x: IOException) {
                throw x
            } catch (x: Exception) {
                PondLog.log("Groups", "group message not applicable: ${x.javaClass.simpleName}")
            }
        }
        readConfig(s)
    }

    private fun completeJoin(s: GroupState, messages: List<Cloud.Entry>): Boolean {
        val e = engine(s)
        for (m in messages.filter { it.name.endsWith("-w.bin") }.reversed()) {
            try {
                e.joinGroup(cloud.get("${s.folder}/mls/${m.name}"), expectedGroupId = s.groupId)
            } catch (x: IOException) {
                throw x
            } catch (x: Exception) {
                continue // a welcome for someone else
            }
            s.pending = null
            capture(s)
            PondLog.log("groups", "joined the group")
            // Commits up to this welcome are part of the state it gave.
            val upTo = m.name.removeSuffix("-w.bin")
            s.applied.addAll(messages.map { it.name }.filter { it.substringBeforeLast('-') <= upTo })
            save(s)
            return true
        }
        return false
    }

    /** Only the creator may write the config: the MLS sender is checked. */
    private fun readConfig(s: GroupState) {
        val entry = cloud.list(s.folder).firstOrNull { it.name == "config.bin" } ?: return
        if (entry.tag == s.configTag) return
        try {
            val dec = engine(s).decryptWithSender(cloud.get("${s.folder}/config.bin"))
            val o = JSONObject(String(dec.content))
            val creator = o.getString("createdBy")
            // The creator founded the group, so sits first in the MLS tree: a member cannot pass for them.
            if (dec.senderId != creator || creator != engine(s).memberIds().firstOrNull()) {
                throw SecurityException("config not written by the group creator")
            }
            s.creatorId = creator
            s.name = o.getString("name")
            val a = o.getJSONArray("members")
            s.members = (0 until a.length()).map { a.getJSONObject(it) }.map { Member(it.getString("id"), it.getString("account")) }
            s.configTag = entry.tag
            save(s)
        } catch (x: IOException) {
            throw x
        } catch (x: Exception) {
            PondLog.log("Groups", "config not readable: ${x.javaClass.simpleName}")
        }
    }

    /**
     * Creator: excludes a member. New key first, then the share is revoked, so that the excluded
     * phone can neither read what comes next nor reach the folder.
     */
    fun remove(s: GroupState, memberId: String) {
        require(s.isCreator && memberId != s.memberId)
        val commit = engine(s).removeMember(memberId)
        capture(s)
        val invite = s.invites.entries.firstOrNull { it.value.memberId == memberId }
        s.members = s.members.filter { it.id != memberId }
        save(s)
        if (invite != null) {
            cloud.unshare(invite.value.shareId)
            s.invites.remove(invite.key)
            save(s)
        }
        cloud.put("${s.folder}/mls/${stamp()}-c.bin", commit)
        writeConfig(s)
    }

    /** Creator only: the folder and everything in it, for everyone. */
    fun delete(s: GroupState) {
        require(s.isCreator)
        cloud.delete(s.folder)
        engines.remove(s.groupId)
    }

    fun forget(s: GroupState) {
        engines.remove(s.groupId)
    }

    /** member id to safety number, to be compared by two people. */
    fun safetyNumbers(s: GroupState): Map<String, String> =
        engine(s).memberSignatureKeys().mapValues { SafetyNumbers.of(it.key, it.value) }

    fun checkCode(s: GroupState): String? = engine(s).epochAuthenticator()?.let { SafetyNumbers.groupCheckCode(it) }

    companion object {
        fun newId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
