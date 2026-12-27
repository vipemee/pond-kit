package io.github.vipemee.pond

import android.os.Handler
import android.os.Looper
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
    private val main = Handler(Looper.getMainLooper())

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

    /** Copies for the screens, refreshed after each change. */
    @Volatile var views: List<GroupView> = emptyList()
        private set

    private val listeners = LinkedHashSet<() -> Unit>()

    init {
        PondLog.sink = host::log
        if (account != null) host.storage.loadGroups()?.let { text ->
            val o = JSONObject(text)
            o.keys().asSequence().filter { it != USED && it != USER_ID }.forEach { id ->
                val group = o.getJSONObject(id)
                groups[id] = GroupState.fromJson(group.remove("state") as JSONObject)
                extras[id] = group
            }
            userId = o.optString(USER_ID).ifEmpty { null }
            o.optJSONArray(USED)?.let { a -> (0 until a.length()).forEach { used.add(a.getString(it)) } }
        }
        publish()
    }

    /** Called on the main thread after each change. Main thread only, as [unlisten]. */
    fun listen(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun changed() = listeners.toList().forEach { it() }

    private fun save() = synchronized(lock) {
        if (account == null) return@synchronized
        val o = JSONObject()
        groups.forEach { (id, s) ->
            val group = JSONObject().put("state", s.toJson())
            extras[id]?.let { e -> e.keys().forEach { group.put(it, e.get(it)) } }
            o.put(id, group)
        }
        if (used.isNotEmpty()) o.put(USED, JSONArray(used))
        userId = connected?.knownUserId ?: userId
        userId?.let { o.put(USER_ID, it) }
        host.storage.saveGroups(o.toString())
    }

    private fun view(s: GroupState) = GroupView(
        s.groupId, s.name, s.folder, s.joined, s.isCreator, s.memberId, s.members,
        s.invites.filter { it.value.memberId == null }.keys.toList(), s.verified, s.changed, s.outbox.isNotEmpty(),
    )

    private fun publish() = synchronized(lock) { views = groups.values.map { view(it) } }

    /** Outside the app's own folder: only the groups this phone joined, or is asking to join. */
    private fun mounts() = synchronized(lock) { groups.values.filter { !it.isCreator }.map { it.folder } + listOfNotNull(joining) }

    /** The account's files, confined to the app's folder and its groups. Null when signed out. */
    val cloud: Cloud?
        get() = synchronized(lock) {
            connected ?: account?.let { host.connect(it, Confinement(host.rootFolder, ::mounts)).also { c -> c.knownUserId = userId } }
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
            login = a.login, folders = host.groupFolders, memberFiles = host::memberFiles, lock = lock,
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

    /** Runs a server operation in the background, one at a time; [done] gets the result on the main thread. */
    fun <T> run(work: Session.() -> T, done: (Result<T>) -> Unit = {}) {
        io.execute {
            val result = runCatching { Session(service()).work() }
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

        private fun state(id: String) = synchronized(lock) { groups[id] } ?: throw GroupGone("no such group")

        /** Returns the group's id. */
        fun create(name: String): String = service.create(name, account!!.login).groupId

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

        fun exclude(id: String, memberId: String) = service.remove(state(id), memberId)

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

        /** Admits (creator), follows key changes, sends what is waiting. Gives the last failure: the other groups are done. */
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

        private fun refresh(s: GroupState) {
            val wasJoined = s.joined
            val before = s.members.map { it.id }
            try {
                service.refresh(s)
                if (s.isCreator) service.approve(s)
            } finally {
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
                groups.remove(s.groupId) ?: return // signed out meanwhile
                extras.remove(s.groupId)
                if (s.joined && s.request.isNotEmpty()) used.add(s.request)
            }
            tell(s) {
                host.groupGone(it, left)
                io.execute { runCatching { save() }.onFailure { e -> host.failed("group", e) } }
            }
        }
    }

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
        if (account == null || views.isEmpty()) return done(null)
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
                if (a != null && account === a) runCatching { Session(service()).what() }.onFailure {
                    host.failed("sync", it)
                    failure = it
                }
            }
            step { failure = refreshAll { work?.exchange(this, it) } }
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

    /** Main thread only, as [signOut]. */
    fun signedIn(a: LoginFlow.Account) {
        host.storage.saveAccount(a)
        synchronized(lock) {
            // Signed in again: nothing goes on with the former password.
            service = null
            connected = null
            account = a
            if (userId != null) {
                userId = null
                save() // nor with the former account's id after a restart
            }
        }
        host.signedIn()
        changed()
    }

    /** Forgets the account and the groups at once; [done] then tells whether the server revoked the app password. */
    fun signOut(done: (revoked: Boolean) -> Unit = {}) {
        val a = account ?: return
        val left = views
        // An operation still running can no longer save anything, so ends in an error.
        synchronized(lock) {
            account = null
            service = null
            connected = null
            userId = null
            groups.clear()
            extras.clear()
            used.clear()
            host.storage.saveAccount(null)
            host.storage.saveGroups(null)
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
        const val USED = "used"
        const val USER_ID = "userId"
    }
}
