package io.github.vipemee.pond

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The account and the groups of an app: one instance per process, owned by the Application, used by its
 * screens and its background service alike. It alone holds the state of the groups. Server operations run
 * one at a time on its own thread ([run], [sync]); [views], [cloud] and [messages] work from any thread.
 */
class Pond(val host: PondHost) {
    private val io = Executors.newSingleThreadExecutor()
    /** For what must not wait for the end of a long exchange of the app: see [run]. */
    private val aside = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    /** Replaced in tests. */
    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    @Volatile var account: LoginFlow.Account? = host.storage.loadAccount()
        private set

    /** Guards all that follows; never held during a network exchange. */
    private val lock = Any()
    private val groups = LinkedHashMap<String, GroupState>()
    /** What the app remembers about each group ([data]). */
    private val extras = HashMap<String, JSONObject>()
    /** Requests of the groups this phone was in: the server may still show their invitations. */
    private val used = LinkedHashSet<String>()
    private var service: Groups? = null
    private var connected: Cloud? = null
    @Volatile private var joining: String? = null
    /** See [Cloud.userId]. */
    private var userId: String? = null

    /** The groups of the accounts this phone signed out of, one object for each, written as [section]. */
    private val kept = ArrayList<JSONObject>()

    /** False from a sign-in until the server told which account it is, when groups are kept that may be its own. */
    @Volatile var ready = false
        private set

    /** Copies for the screens, refreshed after each change. */
    @Volatile var views: List<GroupView> = emptyList()
        private set

    private val listeners = LinkedHashSet<() -> Unit>()

    init {
        PondLog.sink = host::log
        val o = JSONObject(host.storage.loadGroups() ?: "{}")
        val old = LOGIN !in o // written by 0.2.0 or before: it can only be the account signed in
        o.optJSONArray(KEPT)?.let { a -> (0 until a.length()).forEach { kept.add(a.getJSONObject(it)) } }
        o.remove(KEPT)
        val a = account
        if (a != null) {
            ready = if (old) kept.isEmpty() else o.getString(LOGIN) == a.login && o.getString(SERVER) == a.server
            if (ready) attach(listOf(o))
        }
        if (!ready && !old) kept.add(o)
        // From now on the file says whose groups they are.
        if (ready && old && groups.isNotEmpty()) runCatching { write() }.onFailure { host.failed("group", it) }
        publish()
    }

    /** Called on the main thread after each change. Main thread only, as [unlisten]. */
    fun listen(listener: () -> Unit) {
        listeners.add(listener)
        expect()
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun changed() {
        listeners.toList().forEach { it() }
        expect()
    }

    /** What this phone keeps for the account signed in: its groups by id, and the names below. */
    private fun section(a: LoginFlow.Account): JSONObject {
        val o = JSONObject().put(SERVER, a.server).put(LOGIN, a.login)
        groups.forEach { (id, s) ->
            val group = JSONObject().put("state", s.toJson())
            extras[id]?.let { e -> e.keys().forEach { group.put(it, e.get(it)) } }
            o.put(id, group)
        }
        if (used.isNotEmpty()) o.put(USED, JSONArray(used))
        userId = connected?.knownUserId ?: userId
        userId?.let { o.put(USER_ID, it) }
        return o
    }

    private fun write() {
        val o = account?.takeIf { ready }?.let { section(it) } ?: JSONObject()
        if (kept.isNotEmpty()) o.put(KEPT, JSONArray(kept))
        host.storage.saveGroups(if (o.length() == 0) null else o.toString())
    }

    private fun save() = synchronized(lock) { if (account != null && ready) write() }

    /** Takes the groups of these [sections] up again. All or nothing: they are read before anything changes. */
    private fun attach(sections: List<JSONObject>) {
        val states = LinkedHashMap<String, GroupState>()
        val data = HashMap<String, JSONObject>()
        for (section in sections) {
            val o = JSONObject(section.toString())
            for (id in o.keys().asSequence().filter { it !in NAMES && it !in states }) {
                val group = o.getJSONObject(id)
                states[id] = GroupState.fromJson(group.remove("state") as JSONObject)
                data[id] = group
            }
            o.optJSONArray(USED)?.let { a -> (0 until a.length()).forEach { used.add(a.getString(it)) } }
            if (userId == null) userId = o.optString(USER_ID).ifEmpty { null }
        }
        groups.putAll(states)
        extras.putAll(data)
    }

    /** Puts the groups of the account aside. Whatever still runs with them can no longer save, so ends in an error. */
    private fun detach() {
        val a = account
        if (a != null && ready && (groups.isNotEmpty() || used.isNotEmpty())) kept.add(section(a))
        ready = false
        service = null
        connected = null
        userId = null
        groups.clear()
        extras.clear()
        used.clear()
    }

    /**
     * After a sign-in: brings back what the phone kept for this very account. The server is asked which one it
     * is, because the same account can sign in under two names, and a name can pass to another account.
     */
    private fun identify() {
        while (!ready) {
            val a = account ?: return
            val c = cloud ?: return
            val id = c.userId()
            synchronized(lock) {
                if (account === a && connected === c && !ready) {
                    // The surest first: it wins if two hold the same group.
                    val own = kept.filter { isOf(it, a, id) }.sortedBy { USER_ID !in it }
                    userId = id
                    attach(own)
                    kept.removeAll(own.toSet())
                    if (id == null) c.knownUserId = userId
                    publish() // before anyone reads "ready, and no group"
                    ready = true
                    save()
                }
            }
        }
    }

    private fun isOf(section: JSONObject, a: LoginFlow.Account, id: String?): Boolean {
        if (!section.getString(SERVER).equals(a.server, ignoreCase = true)) return false
        val known = section.optString(USER_ID)
        if (id != null && known.isNotEmpty()) return known.equals(id, ignoreCase = true)
        return listOf(section.getString(LOGIN), known).any { it.isNotEmpty() && (it.equals(a.login, ignoreCase = true) || it.equals(id, ignoreCase = true)) }
    }

    private operator fun JSONObject.contains(name: String) = has(name)

    /** Whether this phone still has its part of a group, also when signed out of the account that is in it. */
    fun keeps(groupId: String): Boolean = synchronized(lock) { groupId in groups || kept.any { groupId in it } }

    private fun view(s: GroupState) = GroupView(
        s.groupId, s.name, s.folder, s.joined, s.isCreator, s.memberId, s.members,
        s.invites.filter { it.value.memberId == null }.keys.toList(), s.verified, s.changed, s.outbox.isNotEmpty() || s.trial != null || s.configDue, s.left, LinkedHashMap(s.asked), s.color,
        s.admins.orEmpty(), s.manages,
    )

    private fun publish() = synchronized(lock) {
        // Saved with the next change of a group; until then a restart finds the same colours again.
        for (s in groups.values) if (s.color !in GroupColors.ALL) s.color = GroupColors.pick(s.groupId, groups.values.map { it.color })
        views = groups.values.map { view(it) }
    }

    /** The user chose the [color] of a group, one of [GroupColors]. Main thread only. */
    fun setColor(groupId: String, color: Int) {
        require(color in GroupColors.ALL)
        synchronized(lock) { groups[groupId]?.color = color }
        publish()
        io.execute { runCatching { save() }.onFailure { host.failed("group", it) } }
        changed()
    }

    /** Outside the app's own folder: only the groups this phone joined, or is asking to join. */
    private fun mounts() = synchronized(lock) { groups.values.filter { !it.isCreator }.map { it.folder } + listOfNotNull(joining) }

    /** The account's files, confined to the app's folder and its groups. Null when signed out. */
    val cloud: Cloud?
        get() = synchronized(lock) {
            connected ?: account?.let { host.connect(it, Confinement(host.rootFolder, ::mounts) { host.otherFolders }).also { c -> c.knownUserId = userId } }
                .also { connected = it }
        }

    private fun service(): Groups = synchronized(lock) {
        service?.let { return it }
        val a = account ?: throw IllegalStateException("not signed in")
        lateinit var made: Groups
        made = Groups(
            cloud!!, host.rootFolder, host.linkScheme,
            save = { s ->
                check(service === made) { "signed out" }
                groups[s.groupId] = s
                save()
            },
            now = { clock() }, login = a.login, folders = host.groupFolders, memberFiles = host::memberFiles, lock = lock,
        )
        service = made
        made
    }

    /**
     * To encrypt and read the app's own files in the folder of a group. Null when this phone is not (yet,
     * or any more) in it; the calls of an older answer throw once the group is gone.
     */
    fun messages(groupId: String): GroupMessages? = synchronized(lock) {
        groups[groupId]?.takeIf { it.joined }?.let { service().messages(it) }
    }

    /** What the app remembers about a group: stored encrypted with it (any name but "state"), forgotten with it. */
    fun data(groupId: String): JSONObject? = synchronized(lock) { extras[groupId] }

    /** Written with the next change of a group, at the latest at the end of a round. Give a new object each time. */
    fun setData(groupId: String, data: JSONObject) = synchronized(lock) {
        if (groupId in groups) extras[groupId] = data
    }

    /**
     * Invites [who] as soon as possible: kept with the group, so that it is sent at a later round when the
     * network or the app stops now. [GroupView.asked], then [GroupView.invited], tell what became of it.
     */
    fun invite(groupId: String, who: String, done: (Result<Unit>) -> Unit = {}) {
        val typed = who.trim()
        if (typed.isEmpty()) return
        synchronized(lock) {
            val s = groups[groupId]?.takeIf { it.manages } ?: return
            s.asked[typed] = ""
            runCatching { save() }.onFailure { host.failed("group", it) }
        }
        publish()
        changed()
        run({ sendInvitations(groupId) }, soon = true, done)
    }

    /**
     * Runs a server operation in the background, one at a time; [done] gets the result on the main thread.
     * [soon]: beside a round that is under way, which may be long. Only for [Session.create], [Session.rename],
     * [Session.invitations], [Session.join], [Session.invite], [Session.sendInvitations] and [Session.uninvite].
     */
    fun <T> run(work: Session.() -> T, done: (Result<T>) -> Unit = {}) = run(work, false, done)

    fun <T> run(work: Session.() -> T, soon: Boolean, done: (Result<T>) -> Unit = {}) {
        (if (soon) aside else io).execute {
            val result = runCatching {
                identify()
                Session(service()).work()
            }
            result.onFailure { host.failed("group", it) }
            runCatching { synchronized(lock) { if (connected?.knownUserId != userId) save() } }.onFailure { host.failed("group", it) }
            publish()
            main.post {
                done(result)
                changed()
            }
        }
    }

    /** What an operation can do. Only for the time it runs. */
    inner class Session internal constructor(private val service: Groups) {
        val cloud: Cloud get() = this@Pond.cloud ?: throw IllegalStateException("not signed in")

        /** The same for each sign-in to one account, whatever the name typed. Not for a log. */
        val accountKey: String get() = account!!.let { "${it.server} ${cloud.userId() ?: it.login}".lowercase() }

        private fun state(id: String) = synchronized(lock) { groups[id] } ?: throw GroupGone("no such group")

        /** Returns the group's id. */
        fun create(name: String): String = service.create(name, account!!.login).groupId

        /** Creator or admin: the new name reaches the members at their next sync. */
        fun rename(id: String, name: String) = service.rename(state(id), name)

        fun invitations(): List<Invitation> {
            val (known, before) = synchronized(lock) { groups.keys.toSet() to used.toSet() }
            return service.invitations(known, before)
        }

        fun join(invitation: Invitation) {
            joining = invitation.folder
            try {
                service.requestJoin(invitation)
            } finally {
                joining = null
            }
        }

        /** True when [who] is this very account: the invitation is then for another phone of its owner. */
        fun invite(id: String, who: String): Boolean = service.invite(state(id), who)

        /** Sends the invitations of [Pond.invite]. */
        fun sendInvitations(id: String) = service.sendAsked(state(id))

        /** Takes back an invitation that was not accepted, or not even sent. */
        fun uninvite(id: String, account: String) = service.uninvite(state(id), account)

        fun exclude(id: String, memberId: String) = service.remove(state(id), memberId)

        /** Creator only: an admin invites, renames the group, and excludes those who are not admins. */
        fun setAdmin(id: String, memberId: String, admin: Boolean) = service.setAdmin(state(id), memberId, admin)

        /** Leaves the group or gives the request up; for the creator, deletes the group for everyone. */
        fun leave(id: String) {
            val s = state(id)
            if (s.isCreator) service.delete(s) else service.leave(s)
            drop(s, left = true)
        }

        fun safetyNumbers(id: String): Map<String, String> = service.safetyNumbers(state(id))
        fun checkCode(id: String): String? = service.checkCode(state(id))
        /** The user compared the [shown] numbers. */
        fun confirm(id: String, shown: Map<String, String>) = service.confirm(state(id), shown)

        /** Admits (creator, admin), follows key changes, sends what is waiting. Gives the last failure: the other groups are done. */
        internal fun refreshAll(each: (GroupState) -> Unit): Throwable? {
            var failure: Throwable? = null
            for (s in synchronized(lock) { groups.values.toList() }) {
                try {
                    refresh(s)
                    if (s.joined) each(s)
                } catch (e: GroupGone) {
                    service.forget(s)
                    drop(s, left = false)
                } catch (e: Exception) {
                    if (account == null) break
                    host.failed("sync", e)
                    failure = e
                }
            }
            return failure
        }

        /** Only the groups where someone is expected ([expects]); true when it calls for a whole sync. */
        internal fun look(): Boolean {
            var news = false
            for (s in synchronized(lock) { groups.values.filter { expects(it) } }) {
                val members = s.members.map { it.id }
                try {
                    if (s.manages || !s.joined) refresh(s)
                } catch (e: GroupGone) {
                    news = true // the sync tells it
                }
                if (s.joined && !s.isCreator && !awaits(s) || s.members.map { it.id } != members) news = true
            }
            return news
        }

        private fun refresh(s: GroupState) {
            val wasJoined = s.joined
            val before = s.members.map { it.id }
            val folder = s.folder
            try {
                service.refresh(s)
                if (s.manages) {
                    service.approve(s)
                    service.sendAsked(s)
                }
            } finally {
                if (s.folder != folder) publish() // the app's service writes there meanwhile
                if (!wasJoined && s.joined) tell(s) { host.joined(it) }
                else if (before.isNotEmpty() && s.members.any { it.id !in before }) tell(s) { host.memberAdmitted(it) }
            }
        }

        private fun tell(s: GroupState, what: (GroupView) -> Unit) {
            val view = synchronized(lock) { view(s) }
            publish()
            main.post { what(view) }
        }

        /** The app is told before this is saved: if it is stopped in between, the group is found gone again. */
        private fun drop(s: GroupState, left: Boolean) {
            synchronized(lock) {
                if (groups[s.groupId] !== s) return // signed out meanwhile
                groups.remove(s.groupId)
                extras.remove(s.groupId)
                if (s.joined && s.request.isNotEmpty()) used.add(s.request)
            }
            tell(s) {
                host.groupGone(it, left)
                io.execute { runCatching { save() }.onFailure { e -> host.failed("group", e) } }
            }
        }
    }

    private fun age(s: GroupState) = (clock() - s.since).coerceAtLeast(0)

    /**
     * Whether another phone has its part to do, soon: accept an invitation, let this phone in, or, once it is in,
     * send again what it could not read before. Not for ever: after that the app's own syncs do it.
     */
    private fun expects(s: GroupState): Boolean = when {
        !s.joined || awaits(s) -> age(s) < EXPECT_MS
        else -> !s.isCreator && age(s) < SETTLE_MS
    }

    /** This phone invited someone, and is to let them in. */
    private fun awaits(s: GroupState) = s.manages && s.invites.values.any { it.memberId == null }

    private var checking = false
    private var failing = false
    /** When [tick] is set for; 0 when it is not. */
    private var tickAt = 0L
    private val tick = Runnable {
        tickAt = 0
        if (listeners.isNotEmpty()) check()
    }

    /** Sets the next [check] if one is needed: often at first, then less and less. Main thread only. */
    internal fun expect(again: Boolean = false) {
        val age = synchronized(lock) { if (account == null) null else groups.values.filter { expects(it) }.minOfOrNull { age(it) } }
        if (age == null) {
            main.removeCallbacks(tick)
            tickAt = 0
            host.context?.let { JoinJob.cancel(it) }
            return
        }
        if (listeners.isNotEmpty() && !checking) {
            val most = maxOf(host.joinCheckScreenMs, SCREEN_MOST_MS)
            val at = SystemClock.uptimeMillis() + if (failing) most else (age / 60).coerceIn(host.joinCheckScreenMs, most)
            if (tickAt == 0L || at < tickAt) {
                main.removeCallbacks(tick)
                main.postAtTime(tick, at)
                tickAt = at
            }
        }
        host.context?.let { JoinJob.schedule(it, (age / 20).coerceIn(host.joinCheckClosedMs, maxOf(host.joinCheckClosedMs, CLOSED_MOST_MS)), again) }
    }

    /**
     * Asks the server, in a few small requests, whether someone expected, or this phone, can come in; if so a whole
     * sync follows, so that they get at once what the group shares. Main thread only, as [done].
     */
    internal fun check(done: () -> Unit = {}) {
        val a = account
        if (a == null || checking) return done()
        checking = true
        fun end() {
            checking = false
            expect()
            done()
        }
        io.execute {
            val looked = runCatching {
                identify()
                account === a && Session(service()).look()
            }
            looked.onFailure { host.failed("join", it) }
            main.post {
                failing = looked.isFailure
                if (account === a && looked.getOrDefault(false)) {
                    changed()
                    host.syncAll(this, ::end)
                } else {
                    end()
                }
            }
        }
    }

    /** Signed in, but in no group, and the app has nothing of its own to sync. */
    val nothingToSync: Boolean get() = ready && views.isEmpty() && !host.syncsWithoutGroup

    private var syncing = false
    private var again = false
    private val waiting = ArrayList<(Throwable?) -> Unit>()

    /**
     * One round for every group, with the app's [SyncWork]. [done] gets null on success, on the main thread.
     * Only one round runs at a time: calls made meanwhile ask for a single other one, so that slow networks do
     * not pile rounds up, and are answered at its end.
     */
    fun sync(done: (Throwable?) -> Unit = {}) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { sync(done) }
            return
        }
        if (account == null || nothingToSync) return done(null)
        waiting.add(done)
        if (syncing) {
            again = true
            return
        }
        syncing = true
        round()
    }

    private fun finished(served: List<(Throwable?) -> Unit>, failure: Throwable?) {
        syncing = again && account != null
        again = false
        // Signed out: nobody else will answer those who asked for another round.
        val callbacks = if (syncing) served else served + takeWaiting()
        if (syncing) round()
        callbacks.forEach { it(failure) }
    }

    private fun takeWaiting() = waiting.toList().also { waiting.clear() }

    private fun round() {
        val served = takeWaiting()
        val work = host.syncWork()
        val a = account
        io.execute {
            var failure: Throwable? = null
            fun step(what: Session.() -> Unit) {
                if (a != null && account === a) runCatching {
                    identify()
                    Session(service()).what()
                }.onFailure {
                    host.failed("sync", it)
                    failure = it
                }
            }
            step { failure = refreshAll { work?.exchange(this, it) } }
            val ofGroups = failure
            step { work?.own(this) }
            failure = ofGroups ?: failure
            main.post {
                if (account !== a) return@post finished(served, null) // signed out meanwhile
                work?.merge()
                io.execute {
                    step {
                        work?.remember(this)
                        save()
                    }
                    publish()
                    main.post {
                        changed()
                        finished(served, failure)
                    }
                }
            }
        }
    }

    /** The groups this phone kept for that account come back once the server has told which one it is. Main thread only, as [signOut]. */
    fun signedIn(a: LoginFlow.Account) {
        synchronized(lock) {
            // Maybe another account, without a sign-out: first on disk, nothing goes on with the former one.
            detach()
            write()
            host.storage.saveAccount(a)
            account = a
            ready = kept.isEmpty()
        }
        publish()
        host.signedIn()
        changed()
        if (!ready) run({})
    }

    /**
     * Forgets the account and pauses its groups at once: they stay on this phone, encrypted, until the same
     * account signs in again. [done] then tells whether the server revoked the app password.
     */
    fun signOut(done: (revoked: Boolean) -> Unit = {}) {
        val a = account ?: return
        val left = views
        synchronized(lock) {
            detach()
            // If this fails, the file keeps the last state saved, and says whose it is.
            runCatching { write() }.onFailure { host.failed("sign-out", it) }
            account = null
            host.storage.saveAccount(null)
        }
        publish()
        host.signedOut(left)
        io.execute {
            runCatching { host.beforeRevoke(a) }.onFailure { host.failed("sign-out", it) }
            val revoked = LoginFlow(host.httpTimeoutMs, host.userAgent).revoke(a)
            main.post { done(revoked) }
        }
        changed()
    }

    private companion object {
        /** How long someone is expected, and how long a newcomer looks for what the others send again. */
        const val EXPECT_MS = 7 * 24 * 3_600_000L
        const val SETTLE_MS = 15 * 60_000L
        /** The longest time between two checks. */
        const val SCREEN_MOST_MS = 60_000L
        const val CLOSED_MOST_MS = 15 * 60_000L

        const val USED = "used"
        const val USER_ID = "userId"
        const val SERVER = "server"
        const val LOGIN = "login"
        const val KEPT = "kept"
        val NAMES = setOf(USED, USER_ID, SERVER, LOGIN, KEPT)
    }
}
