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
    /** Creator only: invitee account to its join secret and share id. */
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
) {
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
            s.left = o.optJSONArray("left")?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.getString(it) } }.orEmpty()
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
 * `mls/` (welcomes and commits, applied in name order; `<memberId>-l.bin` from a member who left), and the
 * app's own [folders]. Next to the
 * groups, `<root>/invites/<groupId>.txt` invites the other phones of the creator's own account.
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
        return e.encryptApplicationMessage(json.toString().toByteArray())
    }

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
     * Creator: shares the folder with [account]; the invitation travels as the note of that share. For
     * this very account (a second phone) it is a file in the account's own folder: true is then returned.
     */
    fun invite(s: GroupState, account: String): Boolean = synchronized(sending) {
        require(s.isCreator)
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
        val note = "$linkScheme://join#g=${s.groupId}&s=$secret"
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

    /** Creator: sends the invitations of [GroupState.asked]. What the server refuses is noted there; without a network, it is thrown. */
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

    /** Creator: takes back an invitation that was not accepted yet. */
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
        fun read(note: String, groupId: String?, inviter: String, folder: String): Invitation? {
            val secret = secretIn(note, groupId)
            if (groupId == null || secret == null) {
                withoutNote++
                return null
            }
            if (groupId in known || requestName(secret) in used) {
                already++
                return null
            }
            return Invitation(groupId, secret, inviter, folder)
        }
        val received = cloud.received().mapNotNull { read(it.note, Confinement.groupIdOf(it.path), it.owner, it.mount) }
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

    /** Invitee accepts: publishes an authenticated join request. The creator's phone answers it by itself, with the keys. */
    fun requestJoin(invitation: Invitation): GroupState {
        val name = requestName(invitation.secret)
        val s = GroupState(invitation.groupId, newId(), false, invitation.folder, request = name, since = now(), owner = invitation.inviter)
        val keyPackage = synchronized(lock) {
            engines.remove(s.groupId)
            val e = engine(s)
            e.prepareJoin(s.memberId).also { s.pending = e.exportPendingBundle() }
        }
        cloud.put("${s.folder}/keypackages/$name.bin", JoinAuth.seal(invitation.secret, s.groupId, name, keyPackage))
        store(s)
        PondLog.log("groups", "join request sent, waiting for the creator's phone")
        return s
    }

    /** Creator: admits the join requests that carry their invitee's secret. Returns the accounts admitted. */
    fun approve(s: GroupState): List<String> {
        require(s.isCreator)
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
            if (s.isCreator || !find(s)) throw GroupGone("the group folder is gone")
            messages = relayed(s)
        }
        if (s.isCreator) { // wrote every commit and already applied it
            flush(s)
            readDepartures(s, messages)
            return flush(s)
        }
        if (!s.joined && !completeJoin(s, messages)) return
        applyCommits(s, messages)
        if (synchronized(lock) { !engine(s).isMember }) throw GroupGone("excluded from the group")
        readConfig(s)
        readDepartures(s, messages)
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
                    if (s.isCreator) {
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
        if ('/' in s.folder.trim('/') || s.groupId in tidied) return
        try {
            // Only what the server says is a share of someone else is moved.
            val share = cloud.received().firstOrNull { it.mount == s.folder } ?: return
            tidied.add(s.groupId)
            if (s.owner.isEmpty()) s.owner = share.owner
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
                (answered(s, r) || s.owner.isNotEmpty() && r.owner == s.owner)
        } ?: return false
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
            if (!m.name.endsWith("-c.bin") || m.name in s.applied || mark(m) in s.applied) continue
            val data = cloud.get("${s.folder}/mls/${m.name}")
            if (!apply(m, data)) left[m] = data
        }
        // A creator whose clock went back misnamed them: they apply once the others did.
        while (left.entries.removeAll { (m, data) -> apply(m, data) }) Unit
        ignore(s, left.keys.map { mark(it) })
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

    /** Only the creator may write the config: the MLS sender is checked. */
    private fun readConfig(s: GroupState) {
        val entry = cloud.list(s.folder).firstOrNull { it.name == "config.bin" } ?: return
        // Not readable at this epoch: it may become so after the next commit, not before.
        val unreadable = "${mark(entry)} ${s.epoch}"
        if (entry.tag == s.configTag || unreadable in s.applied) return
        val data = cloud.get("${s.folder}/config.bin")
        val read = attempt("config") {
            change(s) { e ->
                val dec = e.decryptWithSender(data)
                val o = JSONObject(String(dec.content))
                val creator = o.getString("createdBy")
                // The creator founded the group, so sits first in the MLS tree: a member cannot pass for them.
                if (dec.senderId != creator || creator != e.memberIds().firstOrNull()) {
                    throw SecurityException("config not written by the group creator")
                }
                val name = o.getString("name")
                val a = o.getJSONArray("members")
                s.members = (0 until a.length()).map { a.getJSONObject(it) }.map { Member(it.getString("id"), it.getString("account")) }
                s.left = s.left.filterTo(HashSet()) { id -> s.members.any { it.id == id } }
                s.name = name
                s.creatorId = creator
                s.configTag = entry.tag
            }
        }
        if (!read) ignore(s, listOf(unreadable))
    }

    /**
     * Creator: excludes a member. New key first, then the share is revoked, so that the excluded
     * phone can neither read what comes next nor reach the folder. Recorded at once: what the network
     * prevents now is done at the next [refresh].
     */
    fun remove(s: GroupState, memberId: String) {
        require(s.isCreator && memberId != s.memberId)
        change(s) { e -> exclude(s, e, memberId, left = false) }
        flush(s)
    }

    /** Within [change]. Someone who [left] keeps an invitation sent since; someone excluded does not. */
    private fun exclude(s: GroupState, e: MlsKmpEngine, memberId: String, left: Boolean) {
        val commit = e.removeMember(memberId)
        capture(s, e)
        val account = s.members.firstOrNull { it.id == memberId }?.account
        s.members = s.members.filter { it.id != memberId }
        // The share is for the account: it stays while another phone of that account is a member.
        val invited = left && s.invites[account]?.let { it.memberId == null } == true
        val invite = if (invited || s.members.any { it.account == account }) null else s.invites.remove(account)
        if (invite?.shareId == GroupState.OWN_ACCOUNT) s.outbox += GroupState.Step(ownInvite(s.groupId))
        else if (invite != null) s.outbox += GroupState.Step("", share = invite.shareId)
        memberFiles(memberId).forEach { s.outbox += GroupState.Step("${s.folder}/$it") }
        s.outbox += GroupState.Step("${s.folder}/mls/${stamp(s)}-c.bin", commit)
        s.outbox += GroupState.Step("${s.folder}/config.bin", config(s, e))
    }

    /**
     * Creator: gives the group another name. The members read it with the config, as its first one. Recorded at
     * once: what the network prevents now is done at the next [refresh].
     */
    fun rename(s: GroupState, name: String) {
        require(s.isCreator)
        val to = name.trim()
        require(to.isNotEmpty())
        if (to == s.name) return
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
        } catch (x: GroupGone) {
            PondLog.log("groups", "left a group that was gone")
        }
        val request = if (s.joined || s.request.isEmpty()) emptyList() else listOf("keypackages/${s.request}.bin")
        (request + memberFiles(s.memberId)).forEach { runCatching { cloud.delete("${s.folder}/$it") } }
        val account = s.members.firstOrNull { it.id == s.memberId }?.account
        if (s.joined && account != null && s.members.none { it.id != s.memberId && it.id !in s.left && it.account.equals(account, ignoreCase = true) }) runCatching {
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

        fun newId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /** [typed] is this account's login, or its address. Only asked once no other account matches. */
        fun isOwnAccount(typed: String, login: String): Boolean = login.isNotEmpty() &&
            (typed.equals(login, ignoreCase = true) || '@' !in login && '@' in typed && typed.substringBefore('@').equals(login, ignoreCase = true))
    }
}
