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
    /** Where the group folder is in this account's files; a member's can move ([Groups.refresh]). */
    folder: String,
    var name: String = "",
    var creatorId: String = "",
    var mls: ByteArray = ByteArray(0),
    var members: List<Member> = emptyList(),
    /** Epoch to storage key, kept so that files written earlier stay readable. */
    val keys: MutableMap<Long, ByteArray> = HashMap(),
    var epoch: Long = 0,
    /** Creator and admins: invitee account to its join secret and share id, for the invitations of this phone. */
    val invites: MutableMap<String, Invite> = HashMap(),
    /** Files already applied, or that never can be (see [Groups.refresh]), and the tag of the last config read. */
    val applied: MutableSet<String> = HashSet(),
    var configTag: String = "",
    /** Joining only: the private part of the pending request. */
    var pending: ByteArray? = null,
    /** Who asked to join: the name of that request, which tells one invitation from another. */
    var request: String = "",
    /** Creator only: what is still to be done on the server, in this order. */
    val outbox: MutableList<Step> = ArrayList(),
    /** Creator only: time given to the last commit, so that names always follow each other. */
    var stamp: Long = 0,
    /** Member id to safety number: the current ones, and the ones the user confirmed. */
    var numbers: Map<String, String> = emptyMap(),
    var confirmed: Map<String, String> = emptyMap(),
    /** Members who said they left, until the creator's phone has taken their access away. */
    var left: Set<String> = emptySet(),
    /** Its colour on this phone, one of [GroupColors]; negative until it has one. */
    var color: Int = -1,
    /** Creator only: who is still to be invited, as typed, to why it could not be done ("" while it is to be tried). */
    val asked: MutableMap<String, String> = LinkedHashMap(),
    /** When this phone last invited someone, asked to join, or came in: the other phones have their part to do then. */
    var since: Long = 0,
    /** Member only: the account that shares the folder, as the server names it. Empty when not known yet. */
    var owner: String = "",
    /** Member ids of the admins the creator named; null while there never was any ([Groups.setAdmin]). */
    var admins: Set<String>? = null,
    /** A change of the members the server has not confirmed yet: another phone may have been faster. */
    var trial: Trial? = null,
    /** With admins only: the config is to be written, with [newName] if it was given one. */
    var configDue: Boolean = false,
    var newName: String? = null,
    /** With admins only: accounts excluded whose share the creator's phone must revoke; [revokeMine] not in the config yet. */
    var revoke: Set<String> = emptySet(),
    var revokeMine: Set<String> = emptySet(),
    /** Hash of the last config this phone wrote: nobody can decrypt their own message. */
    var configSent: String = "",
    /** Member only: an admin shared the folder, not its holder; and since when it is missing ([Groups.refresh]). */
    var reshared: Boolean = false,
    var missing: Long = 0,
) {
    /**
     * The [commit] that leaves epoch [epoch], and the group [mls] as it is after it. It adds [added], of
     * [account], with its [welcome]; or removes [removed], who [left] or was excluded; or changes the admins.
     */
    class Trial(
        val epoch: Long, val mls: ByteArray, val commit: ByteArray, val welcome: ByteArray? = null,
        val account: String = "", val added: String = "", val removed: String = "", val left: Boolean = false,
    )

    /** Several phones may change the members: see [Groups.claim]. */
    val shared: Boolean get() = admins != null
    val isAdmin: Boolean get() = memberId in admins.orEmpty()
    /** Invites, excludes and renames. */
    val manages: Boolean get() = isCreator || joined && isAdmin

    /** The creator excludes anyone else; an admin, those who are not admins. */
    fun mayExclude(id: String) = id != memberId && id != creatorId && (isCreator || manages && id !in admins.orEmpty())

    /** [shareId] is [OWN_ACCOUNT] for the creator's other phone, which needs no share. */
    class Invite(val secret: String, val shareId: Long, var memberId: String? = null)

    /** Writes [data] at [path], deletes [path] when there is no data, or revokes [share]. */
    class Step(val path: String, val data: ByteArray? = null, val share: Long = 0)

    @Volatile var folder: String = folder
        internal set

    /** False while the last change is only in memory. */
    internal var saved = true

    val joined: Boolean get() = pending == null

    /** Members whose number is the one the user confirmed, and those whose number no longer is. */
    val verified: Set<String> get() = confirmed.filter { (id, n) -> numbers[id] == n }.keys
    val changed: Set<String> get() = confirmed.filter { (id, n) -> id in numbers && numbers[id] != n }.keys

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
            .put("request", request).put("stamp", stamp).put("since", since)
            .put("numbers", JSONObject(numbers as Map<*, *>)).put("confirmed", JSONObject(confirmed as Map<*, *>))
            .put("left", JSONArray(left.sorted())).put("asked", JSONObject(asked as Map<*, *>)).put("owner", owner).put("color", color)
            .put("admins", admins?.let { JSONArray(it.sorted()) } ?: JSONObject.NULL)
            .put("trial", trial?.let {
                JSONObject().put("epoch", it.epoch).put("mls", b64.encodeToString(it.mls)).put("commit", b64.encodeToString(it.commit))
                    .put("welcome", it.welcome?.let { w -> b64.encodeToString(w) }).put("account", it.account)
                    .put("added", it.added).put("removed", it.removed).put("left", it.left)
            })
            .put("configDue", configDue).put("newName", newName).put("configSent", configSent).put("missing", missing).put("reshared", reshared)
            .put("revoke", JSONArray(revoke.sorted())).put("revokeMine", JSONArray(revokeMine.sorted()))
            .put("outbox", JSONArray().also { a ->
                outbox.forEach { a.put(JSONObject().put("path", it.path).put("data", it.data?.let { d -> b64.encodeToString(d) }).put("share", it.share)) }
            })
    }

    companion object {
        const val OWN_ACCOUNT = -1L

        /** In [asked]: no account on the server matches. */
        const val UNKNOWN = "unknown"

        /** Also reads what FrogTick 0.1.0-beta1 to beta6 wrote: everything added since is optional. */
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
            s.request = o.optString("request")
            s.color = o.optInt("color", -1)
            s.stamp = o.optLong("stamp")
            s.since = o.optLong("since")
            fun map(name: String): Map<String, String> =
                o.optJSONObject(name)?.let { j -> j.keys().asSequence().associateWith { j.getString(it) } }.orEmpty()
            s.numbers = map("numbers")
            s.confirmed = map("confirmed")
            s.asked.putAll(map("asked"))
            fun set(name: String): Set<String> = o.optJSONArray(name)?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.getString(it) } }.orEmpty()
            s.left = set("left")
            if (o.optJSONArray("admins") != null) s.admins = set("admins")
            // Written before there were admins: what that version could not apply may be for this one.
            if (!o.has("admins")) s.applied.removeAll { "-c.bin " in it || "-w.bin " in it }
            o.optJSONObject("trial")?.let {
                s.trial = Trial(
                    it.getLong("epoch"), b64.decode(it.getString("mls")), b64.decode(it.getString("commit")),
                    if (it.has("welcome")) b64.decode(it.getString("welcome")) else null,
                    it.getString("account"), it.getString("added"), it.getString("removed"), it.getBoolean("left"),
                )
            }
            s.configDue = o.optBoolean("configDue")
            s.newName = if (o.has("newName")) o.getString("newName") else null
            s.configSent = o.optString("configSent")
            s.missing = o.optLong("missing")
            s.reshared = o.optBoolean("reshared")
            s.revoke = set("revoke")
            s.revokeMine = set("revokeMine")
            s.owner = o.optString("owner")
            val out = o.optJSONArray("outbox") ?: JSONArray()
            (0 until out.length()).map { out.getJSONObject(it) }.forEach {
                s.outbox += Step(it.getString("path"), if (it.has("data")) b64.decode(it.getString("data")) else null, it.getLong("share"))
            }
            return s
        }
    }
}

/** An invitation found among the shares received by this account. */
class Invitation(
    val groupId: String, val secret: String, val inviter: String, val folder: String,
    /** The account that has the folder: the creator's, also when an admin invites. */
    val holder: String = inviter,
)

/** No account on the server matches what was typed. */
class UnknownAccount(val typed: String) : IOException("unknown account")

/** The folder is not there now, but may come back: see [Groups.refresh]. */
class FolderMissing : IOException("the group folder is not there")

/** The group was left, deleted, or this member excluded. */
class GroupGone(message: String) : IOException(message)

/**
 * Group management on HopMap's principles: the creator, and the admins they name, manage membership (MLS policy), the
 * folder is shared to each member's account only (the server enforces it), join requests are
 * authenticated by a per-invitee secret, and members compare safety numbers.
 *
 * Layout: `config.bin` (name and members, written by the creator), `keypackages/` (join requests),
 * `mls/` (welcomes and commits, applied in name order; `<memberId>-l.bin` from a member who left), and the
 * app's own [folders]. Next to the
 * groups, `<root>/invites/<groupId>.txt` invites the other phones of the creator's own account.
 *
 * Until the creator names an admin, their phone is the only one that changes the group: it records a change at once
 * and sends it when it can. From then on ([GroupState.shared]) a change only counts once the server took it
 * ([claim]), so that two phones never take the group in two directions, and it needs a network. The folder stays in
 * the creator's account: an admin shares it in turn, and the creator's phone revokes the shares an admin cannot.
 *
 * Calls block: use a background thread, one call at a time. Only [messages], and what a long exchange of
 * the app must not hold up ([create], [rename], [invite], [sendAsked], [uninvite], [invitations], [requestJoin], one of
 * these at a time), may be used from another thread meanwhile. Every state change happens under [lock], which is never held during a network
 * exchange; [save] is then called and must write the state at once.
 */
class Groups(
    private val cloud: Cloud,
    private val root: String,
    private val linkScheme: String,
    private val save: (GroupState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    /** This account's sign-in name, to recognise an invitation for one's own other phone. */
    private val login: String = "",
    /** The app's own folders, made with each group. */
    private val folders: List<String> = emptyList(),
    /** The app's own files about a member (paths in the group folder), deleted when that member is excluded or leaves. */
    private val memberFiles: (memberId: String) -> List<String> = { emptyList() },
    private val lock: Any = Any(),
) {
    private val engines = HashMap<String, MlsKmpEngine>()
    private var changing = false
    /** Groups whose folder this process already tried to move: a server that refuses is not asked at each round. */
    private val tidied = HashSet<String>()

    /** Held while invitations and the outbox are sent, by one thread at a time: before [lock], never after it. */
    private val sending = Any()

    /** Only under [lock]. */
    private fun engine(s: GroupState): MlsKmpEngine = engines.getOrPut(s.groupId) {
        MlsKmpEngine(persister = { s.mls = it; if (!changing) store(s) }).also { e ->
            if (s.mls.isNotEmpty()) e.importState(s.mls)
            s.pending?.let { e.importPendingBundle(it) }
        }
    }

    private fun store(s: GroupState) = synchronized(lock) {
        s.saved = false
        try {
            save(s)
        } catch (x: Exception) {
            throw x as? MlsStateNotSavedException ?: MlsStateNotSavedException(x)
        }
        s.saved = true
    }

    /** One step of the group: all that [work] changes is saved together, or the engine goes back to where it was. */
    private fun <T> change(s: GroupState, keep: Boolean = true, work: (MlsKmpEngine) -> T): T = synchronized(lock) {
        val e = engine(s)
        val before = s.mls
        changing = true
        val result = try {
            work(e)
        } catch (x: Exception) {
            if (before.isNotEmpty() && !e.exportState().contentEquals(before)) e.importState(before)
            s.mls = before
            throw x
        } finally {
            changing = false
        }
        if (keep) store(s)
        result
    }

    /** Records the key and the safety numbers of the current epoch. */
    private fun capture(s: GroupState, e: MlsKmpEngine) {
        s.mls = e.exportState()
        s.epoch = e.epoch
        s.keys[e.epoch] = e.exporterSecret("pond-files")
        s.numbers = numbers(e)
        s.admins = e.admins()
    }

    private fun numbers(e: MlsKmpEngine) = e.memberSignatureKeys().mapValues { SafetyNumbers.of(it.key, it.value) }

    fun create(name: String, account: String): GroupState {
        val groupId = newId()
        val s = GroupState(groupId, newId(), true, "$root/$groupId", name = name.trim())
        s.creatorId = s.memberId
        s.members = listOf(Member(s.memberId, account))
        // Encryption first: a folder is never created without it.
        val config = change(s, keep = false) { e ->
            e.createGroup(groupId, s.memberId)
            capture(s, e)
            config(s, e)
        }
        cloud.mkdir(root)
        cloud.mkdir(s.folder)
        (listOf("keypackages", "mls") + folders).forEach { cloud.mkdir("${s.folder}/$it") }
        cloud.put("${s.folder}/config.bin", config)
        store(s)
        return s
    }

    private fun config(s: GroupState, e: MlsKmpEngine): ByteArray {
        val json = JSONObject().put("name", s.name).put("createdBy", s.creatorId)
            .put("members", JSONArray().also { a -> s.members.forEach { a.put(JSONObject().put("id", it.id).put("account", it.account)) } })
        if (s.shared) json.put("revoke", JSONArray((s.revoke + s.revokeMine).sorted()))
        return e.encryptApplicationMessage(json.toString().toByteArray())
    }

    /**
     * With admins: brings the group to the next epoch by the commit [draft] makes, on a copy of its state. The commit
     * is a file named after the epoch it leaves, which the server creates only if it is not there: the first phone wins,
     * and the others follow it, then try again on what it left. [draft] returns null when there is nothing to do any more.
     */
    private fun claim(s: GroupState, draft: (MlsKmpEngine) -> GroupState.Trial?): Boolean = synchronized(sending) {
        if (!settle(s)) follow(s)
        repeat(CLAIMS) {
            synchronized(lock) {
                s.trial = draft(MlsKmpEngine().apply { importState(s.mls) }) ?: return false
                store(s)
            }
            if (settle(s)) {
                finish(s)
                return true
            }
            follow(s)
        }
        throw IOException("the group keeps changing")
    }

    /** What this phone sends once its change of the members counts. */
    private fun finish(s: GroupState) {
        flush(s)
        sendConfig(s)
    }

    /** Sends the commit that waits, if any. False when another phone took that epoch: the change is then forgotten. */
    private fun settle(s: GroupState): Boolean = synchronized(sending) {
        val t = s.trial ?: return true
        val name = claimName(t.epoch)
        try {
            cloud.putIf("${s.folder}/mls/$name-c.bin", t.commit, null)
        } catch (x: Cloud.Changed) {
            // Maybe this very commit: it arrived, but not the answer.
            if (!cloud.get("${s.folder}/mls/$name-c.bin").contentEquals(t.commit)) {
                synchronized(lock) {
                    s.trial = null
                    store(s)
                }
                PondLog.log("groups", "another phone changed the group first")
                return false
            }
        }
        change(s) { e ->
            e.importState(t.mls)
            capture(s, e)
            s.trial = null
            s.applied.add("$name-c.bin")
            s.configDue = true
            if (t.added.isNotEmpty()) {
                val invite = s.invites[t.account]
                invite?.memberId = t.added
                s.members = s.members + Member(t.added, t.account)
                s.outbox += GroupState.Step("${s.folder}/mls/$name-w.bin", t.welcome)
                if (invite != null) s.outbox += GroupState.Step("${s.folder}/keypackages/${requestName(invite.secret)}.bin")
                if (invite?.shareId == GroupState.OWN_ACCOUNT) s.outbox += GroupState.Step(ownInvite(s.groupId))
            }
            if (t.removed.isNotEmpty()) {
                takeAway(s, t.removed, t.left)
                if (t.left) s.outbox += GroupState.Step("${s.folder}/mls/${t.removed}$DEPARTURE")
            }
        }
        true
    }

    /** Takes note of what the other phones did, before a change or after one of them was faster. */
    private fun follow(s: GroupState) {
        applyCommits(s, relayed(s))
        if (synchronized(lock) { !engine(s).isMember }) throw GroupGone("excluded from the group")
        readConfig(s)
    }

    /** With admins: writes the config if it is due, over the last one only, whose changes are kept. */
    private fun sendConfig(s: GroupState): Unit = synchronized(sending) {
        repeat(CLAIMS) {
            if (!s.configDue || !s.manages) return
            readConfig(s)
            val entry = cloud.list(s.folder).firstOrNull { it.name == "config.bin" }
            if (entry != null && entry.tag != s.configTag) {
                // Not readable: written after a change this phone has not seen, which comes first. Otherwise it is of no use to anyone.
                if (cloud.list("${s.folder}/mls").any { it.name == "${claimName(s.epoch)}-c.bin" }) return
            }
            val data = change(s) { e -> config(s, e).also { s.configSent = hash(it) } }
            val sent = Triple(s.epoch, s.newName, s.revokeMine)
            val tag = try {
                cloud.putIf("${s.folder}/config.bin", data, entry?.tag)
            } catch (x: Cloud.Changed) {
                return@repeat
            }
            synchronized(lock) {
                s.configTag = tag.orEmpty() // without one, this config is recognised by its hash
                if (sent == Triple(s.epoch, s.newName, s.revokeMine)) {
                    s.configDue = false
                    s.newName = null
                    s.revoke = s.revoke + s.revokeMine
                    s.revokeMine = emptySet()
                }
                store(s)
            }
        }
    }

    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** After every name of [stamp], in the order of the epochs. */
    private fun claimName(epoch: Long) = "$CLAIM%015d".format(epoch)

    /** The epoch a commit leaves, told by its name; null for those of [stamp]. */
    private fun claimed(name: String): Long? = name.takeIf { it.startsWith(CLAIM) }?.removePrefix(CLAIM)?.removeSuffix("-c.bin")?.toLongOrNull()

    /** Creator: makes [memberId] an admin, or a plain member again. */
    fun setAdmin(s: GroupState, memberId: String, admin: Boolean) {
        require(s.isCreator && memberId != s.memberId)
        flush(s)
        settle(s)
        if (s.shared) follow(s)
        claim(s) { e ->
            if (memberId !in e.memberIds()) throw IOException("no longer a member")
            val now = e.admins().orEmpty()
            val to = if (admin) now + memberId else now - memberId
            if (to == now) null else GroupState.Trial(s.epoch, commit = e.setAdmins(to), mls = e.exportState())
        }
        arrangeShares(s)
    }

    /**
     * Creator, with admins: the folder is in this account, so this phone does for its shares what an admin cannot. It
     * lets the admins share it, revokes what those excluded still have, and gives a share to a member who has none any
     * more: the server may take back what an admin shared together with the admin's own share.
     */
    private fun arrangeShares(s: GroupState) = synchronized(sending) {
        val given = cloud.given(s.folder)
        val revoke = s.revoke + s.revokeMine
        fun isMember(account: String) = s.members.any { it.account.equals(account, ignoreCase = true) }
        for (g in given.filter { g -> !isMember(g.with) && revoke.any { it.equals(g.with, ignoreCase = true) } }) {
            if (s.invites[g.with].let { it != null && it.memberId == null }) continue // invited again by this phone
            cloud.unshare(g.id)
            synchronized(lock) { s.invites.remove(g.with) }
        }
        if (revoke.isNotEmpty()) synchronized(lock) {
            s.revoke = emptySet()
            s.revokeMine = emptySet()
            s.configDue = true
            store(s)
        }
        fun allow(id: Long, admin: Boolean) = try {
            cloud.allowSharing(id, admin)
        } catch (x: IOException) {
            if (x !is Cloud.Refused && x !is Cloud.Denied) throw x
            // The admin is told when they invite; all the rest works.
            PondLog.log("groups", "the server does not let a member share the folder: ${x.message}")
        }
        for ((account, phones) in s.members.filter { it.id !in s.left && it.id != s.memberId }.groupBy { it.account }) {
            if (listOfNotNull(login, cloud.userId()).any { it.equals(account, ignoreCase = true) }) continue
            val admin = phones.any { it.id in s.admins.orEmpty() }
            val share = given.firstOrNull { it.with.equals(account, ignoreCase = true) }
            if (share != null) {
                if (share.canShare != admin) allow(share.id, admin)
                continue
            }
            val secret = JoinAuth.newSecret()
            val id = cloud.share(s.folder, account, note(s, secret))
            synchronized(lock) {
                s.invites[account] = GroupState.Invite(secret, id, phones.first().id)
                store(s)
            }
            if (admin) allow(id, true)
            PondLog.log("groups", "a member had no share any more: given again")
        }
        sendConfig(s)
    }

    private fun note(s: GroupState, secret: String) = "$linkScheme://join#g=${s.groupId}&s=$secret"

    /** Does what is left in the outbox, in order. After a failure the rest waits for the next time. */
    private fun flush(s: GroupState): Unit = synchronized(sending) {
        if (!s.saved) store(s) // nothing leaves before it is on disk
        while (true) {
            val step = synchronized(lock) { s.outbox.firstOrNull() } ?: break
            when {
                step.share != 0L -> cloud.unshare(step.share)
                step.data != null -> cloud.put(step.path, step.data)
                else -> cloud.delete(step.path)
            }
            synchronized(lock) {
                s.outbox.removeAt(0)
                store(s)
            }
        }
    }

    private fun ownInvite(groupId: String) = "$root/invites/$groupId.txt"

    /**
     * Creator or admin: shares the folder with [account]; the invitation travels as the note of that share. For
     * this very account (a second phone) it is a file in the account's own folder: true is then returned.
     */
    fun invite(s: GroupState, account: String): Boolean = synchronized(sending) {
        require(s.manages)
        require(account.isNotBlank())
        flush(s) // a share still to be revoked must not get in the way of the new one
        val typed = account.trim()
        val names = listOfNotNull(login, cloud.userId()).filter { it.isNotEmpty() }
        fun mine(name: String) = names.any { it.equals(name, ignoreCase = true) }
        val found = if (mine(typed)) login else cloud.resolve(typed)
        val own = found?.let { mine(it) } ?: names.any { isOwnAccount(typed, it) }
        PondLog.log("groups", "invite: account " + if (own) "is this one" else if (found == null) "not found" else "found")
        val who = if (own) login else found ?: throw UnknownAccount(typed)
        val secret = JoinAuth.newSecret()
        val note = note(s, secret)
        val shareId = if (own) {
            cloud.mkdir("$root/invites")
            cloud.put(ownInvite(s.groupId), note.toByteArray())
            GroupState.OWN_ACCOUNT
        } else {
            s.invites[who]?.let { old -> runCatching { cloud.unshare(old.shareId) } }
            cloud.share(s.folder, who, note)
        }
        synchronized(lock) {
            s.invites[who] = GroupState.Invite(secret, shareId)
            s.since = now()
            store(s)
        }
        PondLog.log("groups", "invite: sent")
        own
    }

    /** Creator or admin: sends the invitations of [GroupState.asked]. What the server refuses is noted there; without a network, it is thrown. */
    fun sendAsked(s: GroupState) = synchronized(sending) {
        for (typed in synchronized(lock) { s.asked.filterValues { it.isEmpty() }.keys.toList() }) {
            val refused = try {
                invite(s, typed)
                null
            } catch (x: UnknownAccount) {
                GroupState.UNKNOWN
            } catch (x: Cloud.Refused) {
                PondLog.log("groups", "invite: refused, ${x.message}")
                x.detail.ifEmpty { x.message!! }
            } catch (x: Cloud.Denied) {
                PondLog.log("groups", "invite: refused, ${x.message}")
                x.message!!
            }
            synchronized(lock) {
                if (refused == null) s.asked.remove(typed) else if (typed in s.asked) s.asked[typed] = refused
                store(s)
            }
        }
    }

    /** Creator or admin: takes back an invitation of this phone that was not accepted yet. */
    fun uninvite(s: GroupState, account: String) = synchronized(sending) {
        synchronized(lock) {
            s.asked.remove(account)
            val invite = s.invites[account]?.takeIf { it.memberId == null }
            val phone = s.members.firstOrNull { it.account == account && it.id != s.memberId }
            when {
                invite == null -> Unit
                // Another phone of that account is in the group through this very share: only the secret goes.
                invite.shareId != GroupState.OWN_ACCOUNT && phone != null ->
                    s.invites[account] = GroupState.Invite(JoinAuth.newSecret(), invite.shareId, phone.id)
                else -> {
                    s.invites.remove(account)
                    s.outbox += if (invite.shareId == GroupState.OWN_ACCOUNT) GroupState.Step(ownInvite(s.groupId)) else GroupState.Step("", share = invite.shareId)
                }
            }
            store(s)
        }
        flush(s)
    }

    /** Invitations waiting for this account; groups in [known], and those that became a request in [used], are left out. */
    fun invitations(known: Set<String>, used: Set<String> = emptySet()): List<Invitation> {
        var withoutNote = 0
        var already = 0
        fun read(note: String, groupId: String?, inviter: String, folder: String, holder: String = inviter): Invitation? {
            val secret = secretIn(note, groupId)
            if (groupId == null || secret == null) {
                withoutNote++
                return null
            }
            if (groupId in known || requestName(secret) in used) {
                already++
                return null
            }
            return Invitation(groupId, secret, inviter, folder, holder)
        }
        val received = cloud.received().mapNotNull { read(it.note, Confinement.groupIdOf(it.path), it.owner, it.mount, it.holder) }
        // Left by this account's other phone.
        val own = cloud.list("$root/invites").map { it.name.removeSuffix(".txt") }
            .filter { it !in known && Confinement.groupIdOf(it) == it }
            .mapNotNull { read(String(cloud.get(ownInvite(it))), it, login, "$root/$it") }
            .filter { cloud.list(it.folder).isNotEmpty() } // else the group is gone
        val found = (received + own).distinctBy { it.groupId }
        PondLog.log("state", "invitations: ${found.size} waiting, $already already known, $withoutNote without this app's invitation note")
        return found
    }

    /** The secret in the [note] of a share. The sharer writes it: it must name the very folder it is attached to. */
    private fun secretIn(note: String, groupId: String?): String? =
        Regex(Regex.escape(linkScheme) + "://join#g=([0-9a-f]{32})&s=([A-Za-z0-9_-]{22})").matchEntire(note.trim())
            ?.groupValues?.takeIf { it[1] == groupId }?.get(2)

    private fun requestName(secret: String): String =
        MessageDigest.getInstance("SHA-256").digest("pond-request\n$secret".toByteArray()).take(16)
            .joinToString("") { "%02x".format(it) }

    /** Invitee accepts: publishes an authenticated join request. The phone that invited answers it by itself, with the keys. */
    fun requestJoin(invitation: Invitation): GroupState {
        val name = requestName(invitation.secret)
        val s = GroupState(invitation.groupId, newId(), false, invitation.folder, request = name, since = now(), owner = invitation.holder, reshared = invitation.inviter != invitation.holder)
        val keyPackage = synchronized(lock) {
            engines.remove(s.groupId)
            val e = engine(s)
            e.prepareJoin(s.memberId).also { s.pending = e.exportPendingBundle() }
        }
        cloud.put("${s.folder}/keypackages/$name.bin", JoinAuth.seal(invitation.secret, s.groupId, name, keyPackage))
        store(s)
        PondLog.log("groups", "join request sent, waiting for the phone that invited")
        return s
    }

    /** Creator or admin: admits the join requests that carry the secret of an invitation of this phone. Returns the accounts admitted. */
    fun approve(s: GroupState): List<String> {
        require(s.manages)
        flush(s)
        val waiting = cloud.list("${s.folder}/keypackages").map { it.name }.toSet()
        val admitted = ArrayList<String>()
        val invites = synchronized(lock) { s.invites.toList() }
        val pending = invites.count { it.second.memberId == null }
        if (pending > 0) PondLog.log("state", "approval: $pending invited and not yet joined, ${waiting.size} join requests in the folder")
        for ((account, invite) in invites) {
            val name = requestName(invite.secret)
            if (invite.memberId != null || "$name.bin" !in waiting) continue
            val path = "${s.folder}/keypackages/$name.bin"
            val keyPackage = JoinAuth.open(invite.secret, s.groupId, name, cloud.get(path))
            if (keyPackage == null) {
                PondLog.log("Groups", "join request refused: not authenticated")
                continue
            }
            if (s.shared) {
                val added = attempt("join request") {
                    claim(s) { e ->
                        check(s.manages && s.invites[account] === invite) { "invitation taken back" }
                        val before = e.memberIds().toSet()
                        val result = e.addMember(keyPackage)
                        val memberId = e.memberIds().single { it !in before }
                        GroupState.Trial(s.epoch, e.exportState(), result.commit, result.welcome, account, added = memberId)
                    }
                }
                if (added) {
                    admitted.add(account)
                    PondLog.log("groups", "member admitted")
                }
                continue
            }
            val done = attempt("join request") {
                change(s) { e ->
                    check(s.invites[account] === invite) { "invitation taken back" }
                    val before = e.memberIds().toSet()
                    val result = e.addMember(keyPackage)
                    val memberId = e.memberIds().single { it !in before }
                    capture(s, e)
                    invite.memberId = memberId
                    s.members = s.members + Member(memberId, account)
                    val base = "${s.folder}/mls/${stamp(s)}"
                    s.outbox += GroupState.Step("$base-c.bin", result.commit)
                    s.outbox += GroupState.Step("$base-w.bin", result.welcome)
                    s.outbox += GroupState.Step("${s.folder}/config.bin", config(s, e))
                    s.outbox += GroupState.Step(path)
                    if (invite.shareId == GroupState.OWN_ACCOUNT) s.outbox += GroupState.Step(ownInvite(s.groupId))
                }
            }
            if (!done) continue
            admitted.add(account)
            PondLog.log("groups", "member admitted")
            flush(s)
        }
        return admitted
    }

    /** Members apply commits in name order: a clock set back must not change that order. */
    private fun stamp(s: GroupState): String {
        s.stamp = maxOf(now(), s.stamp + 1)
        return "%015d-%s".format(s.stamp, newId().take(8))
    }

    /** False when [work] is refused for good. A network or storage failure is thrown: it can be tried again. */
    private fun attempt(what: String, work: () -> Unit): Boolean = try {
        work()
        true
    } catch (x: IOException) {
        throw x
    } catch (x: MlsStateNotSavedException) {
        throw x
    } catch (x: Exception) {
        PondLog.log("Groups", "$what not applicable: ${x.javaClass.simpleName}")
        false
    }

    /** How a file that can never be applied is remembered: rewritten, it is another file. */
    private fun mark(e: Cloud.Entry) = "${e.name} ${e.tag}"

    private fun ignore(s: GroupState, marks: List<String>) {
        if (marks.isEmpty()) return
        synchronized(lock) {
            s.applied.addAll(marks)
            store(s)
        }
    }

    /**
     * Brings a phone up to date: finishes a pending join, applies commits and reads the config; for the
     * creator, sends what could not be sent before. Throws [GroupGone] when the folder is no longer there
     * for this account, or this phone was excluded. A member's folder is first put in the app's own.
     */
    fun refresh(s: GroupState) {
        if (!s.isCreator) tidy(s)
        var messages = relayed(s)
        if (messages.isEmpty() && cloud.list(s.folder).isEmpty()) {
            cloud.checkAccount()
            if (s.isCreator || !find(s)) throw missing(s)
            messages = relayed(s)
        }
        if (s.missing != 0L) synchronized(lock) { s.missing = 0 } // saved with the next change
        if (s.isCreator && !s.shared && s.trial == null) { // wrote every commit and already applied it
            flush(s)
            readDepartures(s, messages)
            return flush(s)
        }
        if (!s.joined && !completeJoin(s, messages)) return
        if (s.trial != null && !settle(s)) messages = relayed(s)
        applyCommits(s, messages)
        if (synchronized(lock) { !engine(s).isMember }) throw GroupGone("excluded from the group")
        readConfig(s)
        readDepartures(s, messages)
        if (s.outbox.isNotEmpty()) flush(s)
        if (s.manages) manage(s) else if (s.configDue || s.asked.isNotEmpty() || s.invites.values.any { it.memberId == null }) noLongerAdmin(s)
    }

    /**
     * The share of a member invited by an admin may go with that admin's own: the creator's phone puts that right
     * ([arrangeShares]), so the group and its keys are not given up at once.
     */
    private fun missing(s: GroupState): IOException {
        if (s.reshared) {
            synchronized(lock) {
                if (s.missing == 0L) {
                    s.missing = now()
                    store(s)
                }
            }
            if (now() - s.missing in 0 until MISSING_MS) return FolderMissing()
        }
        return GroupGone("the group folder is gone")
    }

    /** With admins: this phone's part as one of those who manage the group. */
    private fun manage(s: GroupState) {
        finish(s)
        // The first phone that sees it excludes who left; an admin who left, only the creator can.
        for (who in s.left.filter { s.mayExclude(it) }) expel(s, who, left = true)
        if (s.isCreator) arrangeShares(s)
    }

    /** The invitations of someone who is not an admin any more could not be answered. */
    private fun noLongerAdmin(s: GroupState) {
        for (account in s.invites.filterValues { it.memberId == null }.keys.toList()) uninvite(s, account)
        synchronized(lock) {
            s.asked.clear()
            s.configDue = false
            s.newName = null
            store(s)
        }
    }

    private fun expel(s: GroupState, memberId: String, left: Boolean) = claim(s) { e ->
        if (memberId !in e.memberIds()) return@claim null
        if (!s.mayExclude(memberId)) throw IOException("only the creator can exclude an admin")
        GroupState.Trial(s.epoch, commit = e.removeMember(memberId), mls = e.exportState(), removed = memberId, left = left)
    }

    /**
     * Who said they left. The creator's phone excludes them: new key, share revoked. The others only take note,
     * as until then that member could still read. Only the member can say it: the MLS sender is checked.
     */
    private fun readDepartures(s: GroupState, messages: List<Cloud.Entry>) {
        for (m in messages.filter { it.name.endsWith(DEPARTURE) }) {
            val who = m.name.removeSuffix(DEPARTURE)
            // Not readable at this epoch: it may become so after the next commit, not before.
            val unreadable = "${mark(m)} ${s.epoch}"
            if (mark(m) in s.applied || unreadable in s.applied) continue
            val data = try {
                cloud.get("${s.folder}/mls/${m.name}")
            } catch (x: Cloud.NotFound) {
                continue // the creator's phone was faster
            }
            val read = attempt("departure") {
                change(s) { e ->
                    val dec = e.decryptWithSender(data)
                    if (dec.senderId != who || JSONObject(String(dec.content)).getString("left") != who) {
                        throw SecurityException("departure not written by that member")
                    }
                    if (s.isCreator && !s.shared) {
                        exclude(s, e, who, left = true)
                        s.outbox += GroupState.Step("${s.folder}/mls/${m.name}")
                    } else {
                        s.left = s.left + who
                    }
                    s.applied.add(mark(m))
                }
            }
            if (read) PondLog.log("groups", "a member left") else ignore(s, listOf(unreadable))
        }
    }

    /** In name order, which is time order. Each file is downloaded once, whether it applies or not. */
    private fun relayed(s: GroupState) =
        cloud.list("${s.folder}/mls").filter { !it.isFolder && it.name.endsWith(".bin") }.sortedBy { it.name }

    private fun moved(s: GroupState, folder: String) = synchronized(lock) {
        s.folder = folder
        store(s)
    }

    /**
     * The server puts a folder shared by someone else at the top of the account's files: it is moved into the
     * app's folder. Only this account sees it move. One the user put in another folder is left there, and the
     * group works all the same when the server refuses.
     */
    private fun tidy(s: GroupState) {
        val to = "$root/${s.groupId}"
        if (s.shared && s.owner.isEmpty()) { // not kept by earlier versions; [find] needs it
            cloud.received().firstOrNull { it.mount == s.folder }?.let { s.owner = it.holder }
        }
        if ('/' in s.folder.trim('/') || s.groupId in tidied) return
        try {
            // Only what the server says is a share of someone else is moved.
            val share = cloud.received().firstOrNull { it.mount == s.folder } ?: return
            tidied.add(s.groupId)
            if (s.owner.isEmpty()) s.owner = share.holder
            cloud.mkdir(root)
            cloud.move(s.folder, to)
        } catch (x: Exception) {
            PondLog.log("groups", "group folder not moved: ${x.javaClass.simpleName}")
            return
        }
        moved(s, to)
        PondLog.log("groups", "group folder moved into the app's folder")
    }

    /** Whether [r] carries the invitation this phone answered. */
    private fun answered(s: GroupState, r: Cloud.Received) =
        s.request.isNotEmpty() && secretIn(r.note, s.groupId)?.let { requestName(it) } == s.request

    /**
     * A member's folder is not where it was: moved by the user, by this account's other phone, or by this one
     * just before it was stopped; or its creator invited this member again, which makes another share. The server
     * tells where it is now. Only the share this phone answered, or one of the same person, will do. False when
     * there is none any more.
     */
    private fun find(s: GroupState): Boolean {
        val share = cloud.received().firstOrNull { r ->
            r.mount != s.folder && secretIn(r.note, Confinement.groupIdOf(r.path)) != null && Confinement.groupIdOf(r.path) == s.groupId &&
                (answered(s, r) || s.owner.isNotEmpty() && r.holder == s.owner)
        } ?: return false
        s.reshared = share.owner != share.holder
        moved(s, share.mount)
        tidied.remove(s.groupId) // back at the top, maybe
        PondLog.log("groups", "group folder found at its new place")
        return true
    }

    private fun applyCommits(s: GroupState, messages: List<Cloud.Entry>) {
        val left = LinkedHashMap<Cloud.Entry, ByteArray>()
        fun apply(m: Cloud.Entry, data: ByteArray) = attempt("group message") {
            change(s) { e ->
                e.processRelayedMessage(data)
                if (e.isMember) capture(s, e)
                s.applied.add(m.name)
            }
        }
        for (m in messages) {
            if (!m.name.endsWith("-c.bin") || (claimed(m.name) ?: s.epoch) < s.epoch || m.name in s.applied || mark(m) in s.applied) continue
            val data = cloud.get("${s.folder}/mls/${m.name}")
            if (!apply(m, data)) left[m] = data
        }
        // A creator whose clock went back misnamed them: they apply once the others did.
        while (left.entries.removeAll { (m, data) -> apply(m, data) }) Unit
        // One that leaves an epoch this phone has not passed is tried again: the one before it may not be listed yet.
        ignore(s, left.keys.filter { (claimed(it.name) ?: -1) < s.epoch }.map { mark(it) })
    }

    private fun completeJoin(s: GroupState, messages: List<Cloud.Entry>): Boolean {
        val others = ArrayList<String>()
        for (m in messages.filter { it.name.endsWith("-w.bin") && mark(it) !in s.applied }.reversed()) {
            val welcome = cloud.get("${s.folder}/mls/${m.name}")
            val joined = attempt("welcome") {
                change(s) { e ->
                    e.joinGroup(welcome, expectedGroupId = s.groupId)
                    capture(s, e)
                    s.pending = null
                    s.since = now()
                    // Commits up to this welcome are part of the state it gave.
                    val upTo = m.name.removeSuffix("-w.bin")
                    s.applied.addAll(messages.map { it.name }.filter { it.substringBeforeLast('-') <= upTo })
                }
            }
            if (joined) {
                PondLog.log("groups", "joined the group")
                return true
            }
            others.add(mark(m)) // a welcome for someone else
        }
        ignore(s, others)
        return false
    }

    /** Only the creator and the admins may write the config: the MLS sender is checked. */
    private fun readConfig(s: GroupState) {
        val entry = cloud.list(s.folder).firstOrNull { it.name == "config.bin" } ?: return
        // Not readable at this epoch: it may become so after the next commit, not before.
        val unreadable = "${mark(entry)} ${s.epoch}"
        if (entry.tag == s.configTag || unreadable in s.applied) return
        val data = cloud.get("${s.folder}/config.bin")
        if (hash(data) == s.configSent) {
            synchronized(lock) {
                s.configTag = entry.tag
                store(s)
            }
            return
        }
        val read = attempt("config") {
            change(s) { e ->
                val dec = e.decryptWithSender(data)
                val o = JSONObject(String(dec.content))
                val creator = o.getString("createdBy")
                // The creator founded the group, so sits first in the MLS tree: a member cannot pass for them.
                val ids = e.memberIds()
                if (dec.senderId != creator && dec.senderId !in e.admins().orEmpty() || creator != ids.firstOrNull()) {
                    throw SecurityException("config not written by the group creator or an admin")
                }
                val name = s.newName ?: o.getString("name")
                val a = o.getJSONArray("members")
                val listed = (0 until a.length()).map { a.getJSONObject(it) }.map { Member(it.getString("id"), it.getString("account")) }
                // With admins, its writer may not have known yet of a member another admin let in, or excluded.
                s.members = if (!s.shared) listed else
                    listed.filter { it.id in ids } + s.members.filter { m -> m.id in ids && listed.none { it.id == m.id } }
                s.revoke = o.optJSONArray("revoke")?.let { r -> (0 until r.length()).mapTo(HashSet()) { r.getString(it) } }.orEmpty()
                s.left = s.left.filterTo(HashSet()) { id -> s.members.any { it.id == id } }
                s.name = name
                s.creatorId = creator
                s.configTag = entry.tag
            }
        }
        if (!read) ignore(s, listOf(unreadable))
    }

    /**
     * Creator or admin: excludes a member. New key first, then the share is revoked, so that the excluded
     * phone can neither read what comes next nor reach the folder. Recorded at once: what the network
     * prevents now is done at the next [refresh]. With admins it needs a network, and the creator's phone revokes the
     * share when another one excluded the member.
     */
    fun remove(s: GroupState, memberId: String) {
        require(s.mayExclude(memberId))
        settle(s)
        if (s.shared) {
            follow(s)
            expel(s, memberId, left = false)
            if (s.isCreator) arrangeShares(s)
            return
        }
        change(s) { e -> exclude(s, e, memberId, left = false) }
        flush(s)
    }

    /** Within [change]. Someone who [left] keeps an invitation sent since; someone excluded does not. */
    private fun exclude(s: GroupState, e: MlsKmpEngine, memberId: String, left: Boolean) {
        val commit = e.removeMember(memberId)
        capture(s, e)
        takeAway(s, memberId, left)
        s.outbox += GroupState.Step("${s.folder}/mls/${stamp(s)}-c.bin", commit)
        s.outbox += GroupState.Step("${s.folder}/config.bin", config(s, e))
    }

    /** What goes with a member: their share, and the app's files about them. */
    private fun takeAway(s: GroupState, memberId: String, left: Boolean) {
        val account = s.members.firstOrNull { it.id == memberId }?.account
        s.members = s.members.filter { it.id != memberId }
        // The share is for the account: it stays while another phone of that account is a member.
        val invited = left && s.invites[account]?.let { it.memberId == null } == true
        val invite = if (invited || s.members.any { it.account == account }) null else s.invites.remove(account)
        if (invite?.shareId == GroupState.OWN_ACCOUNT) s.outbox += GroupState.Step(ownInvite(s.groupId))
        else if (invite != null) s.outbox += GroupState.Step("", share = invite.shareId)
        else if (s.shared && account != null && !invited && s.members.none { it.account == account }) s.revokeMine = s.revokeMine + account
        s.left = s.left - memberId
        memberFiles(memberId).forEach { s.outbox += GroupState.Step("${s.folder}/$it") }
    }

    /**
     * Creator or admin: gives the group another name. The members read it with the config, as its first one. Recorded at
     * once: what the network prevents now is done at the next [refresh].
     */
    fun rename(s: GroupState, name: String) {
        require(s.manages)
        val to = name.trim()
        require(to.isNotEmpty())
        if (to == s.name) return
        if (s.shared) {
            synchronized(lock) {
                s.name = to
                s.newName = to
                s.configDue = true
                store(s)
            }
            return sendConfig(s)
        }
        change(s) { e ->
            val before = s.name
            s.name = to
            try {
                s.outbox += GroupState.Step("${s.folder}/config.bin", config(s, e))
            } catch (x: Exception) {
                s.name = before
                throw x
            }
        }
        flush(s)
    }

    /** Creator only: the folder and everything in it, for everyone. */
    fun delete(s: GroupState) {
        require(s.isCreator)
        cloud.delete(s.folder)
        if (s.invites.values.any { it.shareId == GroupState.OWN_ACCOUNT }) runCatching { cloud.delete(ownInvite(s.groupId)) }
        forget(s)
    }

    /**
     * Member: tells the others, takes this phone's own files away and forgets the group. Without a network it
     * fails and the group stays: left in silence, this member would be shown to the others for ever.
     * The folder leaves this account's files at once, unless another phone of the account is a member, or only a
     * request is given up: the invitation can still be accepted.
     */
    fun leave(s: GroupState) {
        if (s.joined) try {
            refresh(s) // the message is to be readable by those who are up to date
            val says = change(s) { it.encryptApplicationMessage(JSONObject().put("left", s.memberId).toString().toByteArray()) }
            cloud.put("${s.folder}/mls/${s.memberId}$DEPARTURE", says)
        } catch (x: IOException) {
            if (x !is GroupGone && x !is FolderMissing) throw x
            PondLog.log("groups", "left a group that was gone")
        }
        val request = if (s.joined || s.request.isEmpty()) emptyList() else listOf("keypackages/${s.request}.bin")
        (request + memberFiles(s.memberId)).forEach { runCatching { cloud.delete("${s.folder}/$it") } }
        for ((_, i) in s.invites) if (i.memberId == null && i.shareId != GroupState.OWN_ACCOUNT) runCatching { cloud.unshare(i.shareId) }
        // Members this phone invited may depend on its share: the creator's phone revokes it, and gives them theirs.
        val inviter = s.invites.values.any { it.memberId != null && it.shareId != GroupState.OWN_ACCOUNT }
        val account = s.members.firstOrNull { it.id == s.memberId }?.account
        if (s.joined && !inviter && account != null && s.members.none { it.id != s.memberId && it.id !in s.left && it.account.equals(account, ignoreCase = true) }) runCatching {
            // The share is given back, never the folder deleted: its files belong to the group.
            // A newer invitation is left there: it was not answered yet.
            cloud.received().filter { it.mount == s.folder && it.id != 0L && (s.request.isEmpty() || answered(s, it)) }.forEach { cloud.unshare(it.id) }
        }.onFailure { PondLog.log("groups", "share not given back: ${it.javaClass.simpleName}") }
        forget(s)
    }

    /** From here on, the [messages] given for this group are refused. */
    fun forget(s: GroupState) {
        synchronized(lock) { engines.remove(s.groupId) }
    }

    /** The group's messages for the app's own files, from any thread. Each call saves the state before it returns. */
    fun messages(s: GroupState): GroupMessages {
        val e = synchronized(lock) { engine(s) }
        return object : GroupMessages {
            private fun <T> use(work: () -> T): T = synchronized(lock) {
                check(engines[s.groupId] === e) { "no longer in this group" }
                work()
            }
            override val groupId = s.groupId
            override val epoch get() = use { e.epoch }
            override fun memberIds() = use { e.memberIds() }
            override fun encryptApplicationMessage(plaintext: ByteArray) = use { e.encryptApplicationMessage(plaintext) }
            override fun decryptWithSender(ciphertext: ByteArray) = use { e.decryptWithSender(ciphertext) }
        }
    }

    /** member id to safety number, to be compared by two people. */
    fun safetyNumbers(s: GroupState): Map<String, String> = synchronized(lock) { numbers(engine(s)) }

    /** The user compared the [shown] numbers: remembered, so that a later change is told. */
    fun confirm(s: GroupState, shown: Map<String, String>) = synchronized(lock) {
        s.confirmed = s.confirmed + (shown - s.memberId)
        s.numbers = safetyNumbers(s)
        store(s)
    }

    fun checkCode(s: GroupState): String? =
        synchronized(lock) { engine(s).epochAuthenticator() }?.let { SafetyNumbers.groupCheckCode(it) }

    companion object {
        private const val DEPARTURE = "-l.bin"
        /** Before the epoch in the name of a commit, with admins: a letter comes after the digits of [stamp]. */
        private const val CLAIM = "e"
        private const val CLAIMS = 5
        /** How long the folder of a member invited by an admin may be missing. */
        private const val MISSING_MS = 3_600_000L

        fun newId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /** [typed] is this account's login, or its address. Only asked once no other account matches. */
        fun isOwnAccount(typed: String, login: String): Boolean = login.isNotEmpty() &&
            (typed.equals(login, ignoreCase = true) || '@' !in login && '@' in typed && typed.substringBefore('@').equals(login, ignoreCase = true))
    }
}
