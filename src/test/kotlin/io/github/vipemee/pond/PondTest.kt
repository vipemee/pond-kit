package io.github.vipemee.pond

import android.app.Activity
import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.test.core.app.ApplicationProvider
import io.github.vipemee.pond.ui.GroupsActivity
import io.github.vipemee.pond.ui.LoginActivity
import io.github.vipemee.pond.ui.Page
import io.github.vipemee.pond.ui.label
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.IOException
import java.util.concurrent.CountDownLatch

/** An app on one phone, with its storage in memory. */
class TestHost(private val server: Server) : PondHost(), PondStorage {
    val told = ArrayList<String>()
    val logged = ArrayList<String>()
    var savedAccount: LoginFlow.Account? = null
    var savedGroups: String? = null
    var guard: Confinement? = null
    var work: SyncWork? = null
    /** What the server tells of the account's id, how often it was asked, and with which password. */
    var id: String? = null
    var asked = 0
    var passwords = ArrayList<String>()
    @Volatile var offline = false
    /** Accounts that sign in under another name than their id. */
    var names: Map<String, String> = emptyMap()
    /** The server answers, but shows nothing of the account. */
    @Volatile var unknown = false
    var fullDisk = false
    /** Requests wait while it is closed. */
    @Volatile var gate = CountDownLatch(0)

    var phone: android.content.Context? = null
    override val context get() = phone
    override val rootFolder get() = "Pond"
    override val linkScheme get() = "pondtest"
    override val userAgent get() = "test"
    override val storage: PondStorage get() = this
    override val httpTimeoutMs get() = 1000L
    override val loginPollMs get() = 10L
    override val loginAttempts get() = 2
    override val groupFolders get() = listOf("pos")
    override fun memberFiles(memberId: String) = listOf("pos/$memberId.bin")
    override fun connect(account: LoginFlow.Account, guard: Confinement): Cloud {
        this.guard = guard
        passwords.add(account.appPassword)
        val files = server.cloud(names[account.login] ?: account.login)
        return object : Cloud by files {
            override var knownUserId: String? = null
            override fun userId(): String? {
                gate.await()
                if (offline) throw IOException("offline")
                if (knownUserId == null) {
                    asked++
                    knownUserId = names[account.login] ?: id
                }
                return knownUserId
            }
            override fun list(path: String): List<Cloud.Entry> {
                userId()
                return if (unknown) emptyList() else files.list(path)
            }
            override fun checkAccount() {
                if (unknown) throw IOException("account: HTTP 404")
            }
        }
    }

    override fun loadAccount() = savedAccount
    override fun saveAccount(account: LoginFlow.Account?) { savedAccount = account }
    override fun loadGroups() = savedGroups
    override fun saveGroups(text: String?) {
        if (fullDisk) throw IOException("disk full")
        savedGroups = text
    }

    /** The app is started again. */
    fun restarted() = TestHost(server).also {
        it.savedAccount = savedAccount
        it.savedGroups = savedGroups
        it.names = names
        it.id = id
    }

    override fun log(tag: String, message: String) { synchronized(logged) { logged.add("$tag: $message") } }
    override fun signedIn() { told.add("signed in") }
    override fun signedOut(groups: List<GroupView>) { told.add("signed out of ${groups.size}") }
    override fun beforeRevoke(account: LoginFlow.Account) { log("test", "before revoke") }
    override fun joined(group: GroupView) { told.add("joined ${group.name}") }
    override fun memberAdmitted(group: GroupView) { told.add("admitted, now ${group.members.size}") }
    override fun groupGone(group: GroupView, left: Boolean) { told.add(if (left) "left" else "gone") }
    override fun syncWork() = work
    override var groupColors = false
    override fun groupRows(activity: Activity, group: GroupView) = listOf(activity.label("own row of ${group.name}"))
}

/** A screen of an app made with [Page]. */
class PageActivity : androidx.appcompat.app.AppCompatActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        setTheme(R.style.Theme_Pond)
        super.onCreate(savedInstanceState)
        Page(this, "Page", back = true).note("short")
    }
}

class TestApp : Application(), PondOwner {
    val server = Server()
    val host = TestHost(server)
    override val pond get() = current ?: Pond(host).also { current = it }
    var current: Pond? = null
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class)
class PondTest {
    private val app: TestApp get() = ApplicationProvider.getApplicationContext()
    private val server get() = app.server

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.currentTimeMillis() > end) throw AssertionError("still waiting: $what")
            Thread.sleep(5)
        }
    }

    private fun <T> Pond.now(work: Pond.Session.() -> T): T {
        var result: Result<T>? = null
        run(work) { result = it }
        waitFor("operation") { result != null }
        return result!!.getOrThrow()
    }

    private fun Pond.syncNow(): Throwable? {
        var ended = false
        var failure: Throwable? = null
        sync {
            failure = it
            ended = true
        }
        waitFor("sync") { ended }
        return failure
    }

    private fun account(login: String) = LoginFlow.Account("https://127.0.0.1:1", login, "secret")

    private fun phone(login: String) = Pond(TestHost(server)).also { it.signedIn(account(login)) }
    private val Pond.told get() = (host as TestHost).told

    /** alice's group, which bob joined. */
    private fun together(): Triple<Pond, Pond, String> {
        val alice = app.pond.also { it.signedIn(account("alice")) }
        val bob = phone("bob")
        val id = alice.now { create("Family") }
        assertFalse(alice.now { invite(id, "bob") })
        assertEquals(listOf("bob"), alice.views.single().invited)
        bob.now { join(invitations().single()) }
        assertNull(bob.messages(id))
        assertNull(alice.syncNow())
        assertNull(bob.syncNow())
        return Triple(alice, bob, id)
    }

    @Test fun theAppIsToldWhoCameAndWent() {
        val (alice, bob, id) = together()
        assertEquals(listOf("signed in", "admitted, now 2"), alice.told)
        assertEquals(listOf("signed in", "joined Family"), bob.told)
        assertEquals("Pond/$id", bob.views.single().folder)
        // The guard opens that folder and no other.
        (bob.host as TestHost).guard!!.let {
            it.check("Pond/$id/pos/x.bin")
            assertThrows(SecurityException::class.java) { it.check("$id/pos/x.bin") } // where it was before
            assertThrows(SecurityException::class.java) { it.check("Documents/x") }
        }
        alice.now { exclude(id, bob.views.single().memberId) }
        val messages = bob.messages(id)!!
        assertNull(bob.syncNow())
        assertEquals("gone", bob.told.last())
        assertTrue(bob.views.isEmpty())
        assertNull(bob.messages(id))
        assertThrows(IllegalStateException::class.java) { messages.encryptApplicationMessage(ByteArray(1)) }
        alice.now { leave(id) }
        waitFor("saved") { id !in (alice.host as TestHost).savedGroups!! }
        assertEquals("left", alice.told.last())
        assertTrue(server.files.isEmpty())
    }

    @Test fun leavingTakesOnesFilesAwayAndTheInvitationIsNotOfferedAgain() {
        val (_, bob, id) = together()
        val me = bob.views.single()
        bob.cloud!!.put("${me.folder}/pos/${me.memberId}.bin", bob.messages(id)!!.encryptApplicationMessage("x".toByteArray()))
        bob.now { leave(id) }
        assertTrue(server.files.keys.none { "/pos/" in it })
        assertTrue(bob.now { invitations() }.isEmpty())
        // Also after a restart.
        val host = TestHost(server).apply { savedAccount = account("bob") }
        waitFor("saved") { "used" in (bob.host as TestHost).savedGroups!! }
        host.savedGroups = (bob.host as TestHost).savedGroups
        assertTrue(Pond(host).now { invitations() }.isEmpty())
    }

    @Test fun theOthersNoLongerSeeWhoLeft() {
        val (alice, bob, id) = together()
        val carol = phone("carol")
        alice.now { invite(id, "carol") }
        carol.now { join(invitations().single()) }
        alice.syncNow()
        carol.syncNow()
        bob.now { leave(id) }
        assertNull(carol.syncNow())
        val seen = carol.views.single()
        assertEquals(listOf("bob"), seen.members.filter { it.id in seen.left }.map { it.account })
        assertNull(alice.syncNow())
        assertNull(carol.syncNow())
        for (p in listOf(alice, carol)) assertEquals(listOf("alice", "carol"), p.views.single().members.map { it.account })
        assertTrue(carol.views.single().left.isEmpty())
    }

    @Test fun oneFailingGroupDoesNotStopTheOthersAndWhatTheAppReadIsKept() {
        val (alice, _, id) = together()
        val other = alice.now { create("Work") }
        val seen = ArrayList<String>()
        val host = alice.host as TestHost
        host.work = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) {
                assertNotNull(session.cloud)
                seen.add(group.groupId)
                if (group.groupId == id) throw IOException("lost")
            }
            override fun merge() { seen.add("merge") }
            override fun remember(session: Pond.Session) = alice.setData(other, JSONObject().put("seen", "yes"))
        }
        assertEquals("lost", alice.syncNow()?.message)
        assertEquals(listOf(id, other, "merge"), seen)
        val restarted = Pond(TestHost(server).apply { savedAccount = host.savedAccount; savedGroups = host.savedGroups })
        assertEquals("yes", restarted.data(other)!!.getString("seen"))
        assertEquals(setOf("seen"), restarted.data(other)!!.keys().asSequence().toSet())
        assertEquals(2, restarted.views.size)
        assertNull(restarted.data(id)?.opt("seen"))
    }

    private val Pond.test get() = host as TestHost

    private fun Pond.out(): Pond {
        var ended = false
        signOut { ended = true }
        waitFor("signed out") { ended }
        return this
    }

    private fun Pond.back(name: String): Pond {
        signedIn(LoginFlow.Account("https://127.0.0.1:1", name, "new"))
        waitFor("groups looked for") { ready }
        return this
    }

    private fun says(from: Pond, to: Pond, id: String) {
        val sent = from.messages(id)!!.encryptApplicationMessage("hello".toByteArray())
        assertEquals("hello", String(to.messages(id)!!.decryptWithSender(sent).content))
    }

    @Test fun aMemberWhoSignsInAgainGoesOnWithTheChangesMadeMeanwhile() {
        val (alice, bob, id) = together()
        bob.now { confirm(id, safetyNumbers(id)) }
        bob.setData(id, JSONObject().put("seen", "a file"))
        assertNull(bob.syncNow())
        val member = bob.views.single().memberId
        bob.out()
        assertTrue(bob.views.isEmpty())
        assertNull(bob.messages(id))
        assertNull(bob.data(id))
        assertNull(bob.syncNow())
        assertTrue(bob.keeps(id))

        // Someone comes in: a new key. And the app is started twice while signed out.
        val carol = phone("carol")
        alice.now { invite(id, "carol") }
        carol.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        assertNull(carol.syncNow())
        val again = Pond(Pond(bob.test.restarted()).test.restarted())
        assertTrue(again.views.isEmpty())
        assertNull(again.cloud)
        assertTrue(again.keeps(id))

        again.back("bob")
        assertEquals("a file", again.data(id)!!.getString("seen"))
        assertNull(again.syncNow())
        again.views.single().let {
            assertEquals(member, it.memberId)
            assertEquals(3, it.members.size)
            assertTrue(alice.views.single().memberId in it.verified)
        }
        says(alice, again, id)
        says(again, carol, id)
        assertTrue(again.now { invitations() }.isEmpty())
        assertEquals(listOf("signed in", "admitted, now 3"), again.told)
        // And it stays so at the next start, without a network.
        val next = Pond(again.test.restarted().apply { offline = true })
        assertEquals("Family", next.views.single().name)
        assertNotNull(next.messages(id))
    }

    @Test fun theCreatorWhoSignsInAgainStillManagesTheGroup() {
        val (alice, bob, id) = together()
        val carol = phone("carol")
        alice.now { invite(id, "carol") }
        carol.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        assertNull(carol.syncNow())
        assertNull(bob.syncNow())
        // The exclusion is decided, but nothing of it can be sent before the sign-out.
        server.writesLeft = 0
        assertThrows(IOException::class.java) { alice.now { exclude(id, carol.views.single().memberId) } }
        alice.out()
        server.writesLeft = Int.MAX_VALUE
        assertNull(carol.syncNow())
        assertEquals(1, carol.views.size)

        val again = Pond(alice.test.restarted()).back("alice")
        assertTrue(again.views.single().let { it.isCreator && it.unsent })
        assertNull(again.syncNow())
        assertFalse(again.views.single().unsent)
        assertNull(carol.syncNow())
        assertTrue(carol.views.isEmpty())
        assertNull(bob.syncNow())
        says(again, bob, id)
        val dan = phone("dan")
        again.now { invite(id, "dan") }
        dan.now { join(invitations().single()) }
        assertNull(again.syncNow())
        assertNull(dan.syncNow())
        says(dan, again, id)
    }

    @Test fun aGroupLostWhileSignedOutIsTold() {
        val (alice, bob, id) = together()
        val carol = phone("carol")
        alice.now { invite(id, "carol") }
        carol.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        assertNull(carol.syncNow())
        val excluded = carol.views.single().memberId
        bob.out()
        carol.out()
        alice.now { exclude(id, excluded) }
        carol.back("carol")
        assertNull(carol.syncNow())
        assertEquals("gone", carol.told.last())
        alice.now { leave(id) }
        bob.back("bob")
        assertEquals(1, bob.views.size)
        assertNull(bob.syncNow())
        assertEquals("gone", bob.told.last())
        waitFor("forgotten") { !bob.keeps(id) && id !in bob.test.savedGroups!! }
    }

    @Test fun anotherAccountNeitherSeesNorHarmsTheGroups() {
        val (alice, bob, id) = together()
        val phone = bob.out().back("eve")
        assertTrue(phone.views.isEmpty())
        assertNull(phone.messages(id))
        assertNull(phone.data(id))
        assertNull(phone.syncNow())
        assertThrows(SecurityException::class.java) { phone.test.guard!!.check("$id/config.bin") }
        val own = phone.now { create("Eve's") }
        // Even in the same group: each account has its own part.
        alice.now { invite(id, "eve") }
        phone.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        assertNull(phone.syncNow())
        assertEquals(setOf(own, id), phone.views.map { it.id }.toSet())
        phone.now { leave(id) }
        assertTrue("bob's", phone.keeps(id))

        // From one account to the other without signing out, and a restart in between.
        phone.back("bob")
        assertEquals("Family", phone.views.single().name)
        assertNull(phone.syncNow())
        says(alice, phone, id)
        val again = Pond(phone.test.restarted())
        assertEquals(listOf(id), again.views.map { it.id })
        assertTrue(again.keeps(own))
        again.out().back("eve")
        assertEquals(listOf(own), again.views.map { it.id })
        assertTrue(again.views.single().isCreator)
    }

    @Test fun theAccountIsRecognisedByItsIdWhateverTheNameItSignsInWith() {
        val alice = Pond(TestHost(server).apply { names = mapOf("alice@example.org" to "alice", "alice" to "alice") })
        alice.back("alice@example.org")
        val id = alice.now { create("Family") }
        assertNull(alice.syncNow())
        for (name in listOf("alice", "alice@example.org", "alice")) {
            assertEquals(name, listOf(id), alice.out().back(name).views.map { it.id })
        }
        // The address now belongs to someone else: the name is not enough.
        alice.out().back("alice@example.org").out()
        alice.test.names = mapOf("alice@example.org" to "other", "alice" to "alice")
        alice.back("alice@example.org")
        assertTrue(alice.views.isEmpty())
        assertNull(alice.syncNow())
        assertEquals(listOf(id), alice.out().back("alice").views.map { it.id })
        // Nor is the same name on another server.
        alice.out().signedIn(LoginFlow.Account("https://localhost:1", "alice", "new"))
        waitFor("groups looked for") { alice.ready }
        assertTrue(alice.views.isEmpty())
    }

    @Test fun withoutAnAnswerTheGroupsWaitAndNothingIsLost() {
        val (_, bob, id) = together()
        bob.out()
        bob.test.offline = true
        bob.signedIn(account("bob"))
        assertEquals("offline", bob.syncNow()?.message)
        assertFalse(bob.ready)
        assertTrue(bob.views.isEmpty())
        val again = Pond(bob.test.restarted().apply { offline = true })
        assertEquals("offline", again.syncNow()?.message)
        assertTrue(again.keeps(id))
        // Signed out and in again before any answer.
        again.out()
        again.test.offline = false
        again.back("bob")
        assertEquals(listOf(id), again.views.map { it.id })
        assertNull(again.syncNow())
    }

    @Test fun aServerThatShowsNothingDoesNotDeleteTheGroups() {
        val (alice, bob, id) = together()
        for (phone in listOf(alice, bob)) {
            phone.test.unknown = true
            assertEquals("account: HTTP 404", phone.syncNow()?.message)
            assertEquals(1, phone.views.size)
            assertEquals(1, Pond(phone.test.restarted()).views.size)
            phone.test.unknown = false
            assertNull(phone.syncNow())
        }
        says(alice, bob, id)
    }

    @Test fun aSignOutCutShortLosesNothing() {
        val (alice, bob, id) = together()
        // The groups are put aside, the account is still there.
        val before = bob.test.restarted()
        bob.out()
        val between = Pond(bob.test.restarted().apply { savedAccount = before.savedAccount })
        assertNull(between.syncNow())
        assertEquals(listOf(id), between.views.map { it.id })
        // The groups cannot be written: the last state stays.
        between.test.fullDisk = true
        between.out()
        assertNull(between.test.savedAccount)
        val again = Pond(between.test.restarted())
        assertTrue(again.views.isEmpty())
        again.back("bob")
        assertNull(again.syncNow())
        says(alice, again, id)
    }

    @Test fun whatTheVersion020WroteIsKept() {
        val (old, o) = Server.v020()
        val id = o.getString("id")
        fun phone(name: String) = TestHost(old).apply {
            savedAccount = account(name)
            savedGroups = o.getString(name)
        }
        // Read as it is, without a network, then through a sign-out.
        val alice = Pond(phone("alice").apply { offline = true })
        assertEquals("a file", alice.data(id)!!.getString("seen"))
        assertEquals(listOf("carol"), alice.views.single().invited)
        val bob = Pond(phone("bob"))
        assertEquals(1, bob.views.single().verified.size)
        assertNull(bob.syncNow())
        alice.out()
        alice.test.offline = false
        val again = Pond(alice.test.restarted()).back("alice")
        bob.out().back("bob")
        assertNull(again.syncNow())
        assertNull(bob.syncNow())
        says(again, bob, id)
        val carol = Pond(TestHost(old)).back("carol")
        carol.now { join(invitations().single()) }
        assertNull(again.syncNow())
        assertNull(carol.syncNow())
        says(again, carol, id)
    }

    @Test fun theAppsOwnFilesAreSyncedWithoutAGroup() {
        val seen = ArrayList<String>()
        fun host(own: Boolean) = object : PondHost() {
            val inner = TestHost(server).apply { id = "Ann" }
            override val rootFolder get() = inner.rootFolder
            override val linkScheme get() = inner.linkScheme
            override val userAgent get() = inner.userAgent
            override val storage get() = inner.storage
            override val httpTimeoutMs get() = inner.httpTimeoutMs
            override val loginPollMs get() = inner.loginPollMs
            override val loginAttempts get() = inner.loginAttempts
            override val syncsWithoutGroup get() = own
            override fun connect(account: LoginFlow.Account, guard: Confinement) = inner.connect(account, guard)
            override fun syncWork() = object : SyncWork {
                override fun exchange(session: Pond.Session, group: GroupState) { seen.add("group") }
                override fun own(session: Pond.Session) {
                    seen.add("own " + session.accountKey)
                    if (seen.size == 1) throw IOException("full")
                }
                override fun merge() { seen.add("merged") }
            }
        }
        val none = Pond(host(own = false)).also { it.signedIn(account("ann@example.org")) }
        assertNull(none.syncNow())
        assertTrue(none.nothingToSync && seen.isEmpty())
        val some = Pond(host(own = true)).also { it.signedIn(account("ann@example.org")) }
        assertEquals("full", some.syncNow()?.message)
        assertNull(some.syncNow())
        some.now { create("Family") }
        assertNull(some.syncNow())
        val own = "own https://127.0.0.1:1 ann"
        assertEquals(listOf(own, "merged", own, "merged", "group", own, "merged"), seen)
        some.signOut()
        val before = seen.size
        assertNull(some.syncNow())
        assertEquals(before, seen.size)
    }

    @Test fun signingOutStopsEverythingAtOnce() {
        val (alice, _, id) = together()
        val messages = alice.messages(id)!!
        var revoked: Boolean? = null
        alice.signOut { revoked = it }
        val host = alice.host as TestHost
        assertNull(host.savedAccount)
        assertNull(alice.cloud)
        assertTrue(alice.views.isEmpty())
        assertThrows(IllegalStateException::class.java) { messages.encryptApplicationMessage(ByteArray(1)) }
        waitFor("revocation") { revoked != null }
        assertEquals(false, revoked) // no such server
        assertTrue("test: before revoke" in host.logged)
        assertEquals("signed out of 1", alice.told.last())
        // The log names nobody and gives no secret.
        assertTrue(host.logged.toString(), host.logged.none { l -> listOf("alice", "bob", "Family", "secret").any { it in l } })
    }

    @Test fun theAccountsIdIsAskedOnceAndRemembered() {
        val host = TestHost(server).apply { id = "alice-7" }
        val alice = Pond(host).also { it.signedIn(account("alice")) }
        alice.now { invitations() } // no group yet
        assertEquals("alice-7", JSONObject(host.savedGroups!!).getString("userId"))
        alice.now { create("Family") }
        assertNull(alice.syncNow())
        assertEquals(1, host.asked)

        // The next start, first without a network.
        val next = TestHost(server).apply { id = "alice-7"; savedAccount = host.savedAccount; savedGroups = host.savedGroups; offline = true }
        val again = Pond(next)
        assertEquals("Family", again.views.single().name)
        assertEquals("offline", again.syncNow()?.message)
        next.offline = false
        assertNull(again.syncNow())
        assertEquals(0, next.asked)

        // Signed in again, maybe to another account: asked again, with the new password.
        next.gate = CountDownLatch(1) // the server answers only after the check below
        again.signedIn(LoginFlow.Account("https://127.0.0.1:1", "alice", "new"))
        assertFalse("not even after a restart", JSONObject(next.savedGroups!!).has("userId"))
        next.gate.countDown()
        assertNull(again.syncNow())
        assertEquals(1, next.asked)
        assertEquals(listOf("secret", "new"), next.passwords)
        assertEquals("Family", again.views.single().name)
    }

    @Test fun anAccountStoredWithoutItsIdGoesOn() {
        val (alice, _, id) = together()
        val host = alice.host as TestHost
        assertFalse("userId" in host.savedGroups!!)
        val next = TestHost(server).apply { this.id = "alice-7"; savedAccount = host.savedAccount; savedGroups = host.savedGroups; offline = true }
        val updated = Pond(next)
        assertEquals(2, updated.now { safetyNumbers(id) }.size)
        assertEquals("offline", updated.syncNow()?.message)
        next.offline = false
        assertNull(updated.syncNow())
        assertEquals("alice-7", JSONObject(next.savedGroups!!).getString("userId"))
    }

    @Test fun callsMadeDuringARoundShareOneMoreAndAreAnsweredAtItsEnd() {
        val (alice, _, _) = together()
        val gate = CountDownLatch(1)
        var rounds = 0
        (alice.host as TestHost).work = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) {
                gate.await()
                rounds++
            }
        }
        val answers = ArrayList<String>()
        alice.sync { answers.add("first after $rounds") }
        repeat(4) { alice.sync { answers.add("other") } }
        gate.countDown()
        waitFor("answers") { answers.size == 5 }
        assertEquals("other", answers.last())
        assertTrue(answers.first().startsWith("first"))
        assertEquals(2, rounds)
        // Signed out during a round: everybody is answered.
        var ended = 0
        repeat(3) { alice.sync { ended++ } }
        alice.signOut()
        waitFor("answers") { ended == 3 }
    }

    // The shared screens.

    private fun puller(root: View) = views(root).filterIsInstance<SwipeRefreshLayout>().single()

    /** A finger going down the content, then the end of the circle's animation, which only drawing would bring. */
    private fun pull(root: View) {
        val circle = views(puller(root)).filterIsInstance<ImageView>().first { it.parent === puller(root) }
        val place = IntArray(2).also { puller(root).getLocationInWindow(it) }
        val start = SystemClock.uptimeMillis()
        fun touch(action: Int, dy: Float) = MotionEvent.obtain(start, start + 20, action, place[0] + 150f, place[1] + 10 + dy, 0)
            .let { root.dispatchTouchEvent(it); it.recycle() }
        touch(MotionEvent.ACTION_DOWN, 0f)
        for (i in 1..10) touch(MotionEvent.ACTION_MOVE, 30f * i)
        touch(MotionEvent.ACTION_UP, 300f)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        View::class.java.getDeclaredMethod("onAnimationEnd").apply { isAccessible = true }.invoke(circle)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun pullingTheGroupsScreenSyncsAndLooksForInvitations() {
        val root = screen()
        pull(root)
        assertFalse(puller(root).isRefreshing)
        assertEquals("Nothing to update: you are not signed in to Murena.", ShadowToast.getTextOfLatestToast())
        val host = app.host
        assertTrue(host.passwords.isEmpty())

        val bob = phone("bob")
        val id = bob.now { create("Bobs") }
        app.pond.signedIn(account("alice"))
        waitFor("quiet") { "Create a group" in texts(root) }
        pull(root) // in no group yet
        waitFor("stopped") { !puller(root).isRefreshing }
        assertTrue("No invitation received." in texts(root))
        bob.now { invite(id, "alice") }
        app.host.gate = CountDownLatch(1)
        pull(root)
        assertTrue(puller(root).isRefreshing)
        app.host.gate.countDown()
        waitFor("stopped") { !puller(root).isRefreshing }
        assertTrue(texts(root).toString(), "Join" in texts(root))

        app.pond.now { create("Family") }
        host.offline = true
        ShadowToast.reset()
        pull(root)
        waitFor("stopped after a failure") { !puller(root).isRefreshing }
        assertTrue(ShadowToast.showedToast("Sync failed: offline"))
    }

    @Test fun anotherScreenSyncsWhenPulled() {
        together()
        val activity = Robolectric.buildActivity(PageActivity::class.java).setup()
        val root = activity.get().window.decorView
        var rounds = 0
        app.host.work = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) { rounds++ }
        }
        app.host.gate = CountDownLatch(1)
        pull(root)
        assertTrue(puller(root).isRefreshing)
        app.host.gate.countDown()
        waitFor("stopped") { !puller(root).isRefreshing }
        assertEquals(1, rounds)
        // Left before the end: the circle stops, and nothing is said elsewhere.
        app.host.offline = true
        app.host.gate = CountDownLatch(1)
        pull(root)
        assertTrue(puller(root).isRefreshing)
        activity.pause().stop()
        assertFalse(puller(root).isRefreshing)
        app.host.gate.countDown()
        app.pond.syncNow()
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    private fun views(root: View): List<View> =
        listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()

    private fun texts(root: View) = views(root).filterIsInstance<TextView>().map { it.text.toString() }
    private fun tap(root: View, text: String) {
        views(root).filterIsInstance<TextView>().first { it.text.toString() == text }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun screen() = Robolectric.buildActivity(GroupsActivity::class.java).setup().get().window.decorView
    private fun dialog() = ShadowDialog.getLatestDialog() as AlertDialog
    private fun accept() {
        dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun theScreenAsksToSignIn() {
        val shown = texts(screen())
        assertTrue(shown.toString(), "Sign in with Murena" in shown)
        assertTrue(shown.any { it.startsWith("Only needed for groups.\n\nThe app receives its own app password") && "Pond folder" in it })
    }

    @Test fun theSignInWindowRefusesAnUnsafeServer() {
        val intent = android.content.Intent(app, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_SERVER, "http://murena.io")
        assertTrue(Robolectric.buildActivity(LoginActivity::class.java, intent).setup().get().isFinishing)
        val https = android.content.Intent(app, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_SERVER, "https://127.0.0.1:1")
        assertTrue("Sign in to 127.0.0.1" in texts(Robolectric.buildActivity(LoginActivity::class.java, https).setup().get().window.decorView))
    }

    @Test fun anAccountIsCreatedInTheSameWindow() {
        LoginActivity.ask(Robolectric.buildActivity(GroupsActivity::class.java).setup().get())
        dialog().getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val asked = shadowOf(app).nextStartedActivity
        assertEquals("https://murena.io", asked.getStringExtra(LoginActivity.EXTRA_SERVER))
        asked.putExtra(LoginActivity.EXTRA_SERVER, "https://127.0.0.1:1")
        val root = Robolectric.buildActivity(LoginActivity::class.java, asked).setup().get().window.decorView
        val web = views(root).filterIsInstance<WebView>().single()
        assertEquals("https://127.0.0.1:1/signup/", shadowOf(web).lastLoadedUrl)
        assertTrue("Create your account on 127.0.0.1" in texts(root))
        tap(root, "Account created, sign in")
        assertTrue("Sign in to 127.0.0.1" in texts(root))
        assertFalse("Account created, sign in" in texts(root))
    }

    private fun Pond.colors() = views.associate { it.id to it.color }

    @Test fun eachGroupHasItsOwnColourAndKeepsIt() {
        val alice = app.pond.also { it.signedIn(account("alice")) }
        (1..8).forEach { n -> alice.now { create("Group $n") } }
        assertEquals(GroupColors.ALL.toSet(), alice.colors().values.toSet())
        assertNull(alice.syncNow())
        assertEquals(alice.colors(), Pond(alice.test.restarted()).colors())
        // One more than there are colours still gets one.
        val ninth = alice.now { create("Group 9") }
        assertTrue(alice.colors()[ninth]!! in GroupColors.ALL)

        val id = alice.views.first().id
        val chosen = (alice.views.first().color + 3) % 8
        alice.setColor(id, chosen)
        assertEquals(chosen, alice.colors()[id])
        assertNull(alice.syncNow())
        assertEquals(chosen, Pond(alice.test.restarted()).colors()[id])
        assertEquals(chosen, alice.out().back("alice").colors()[id])
        assertThrows(IllegalArgumentException::class.java) { alice.setColor(id, 8) }
    }

    @Test fun groupsMadeBeforeTheColoursGetOneThatStays() {
        val alice = app.pond.also { it.signedIn(account("alice")) }
        val ids = listOf("Family", "Work").map { name -> alice.now { create(name) } }
        assertNull(alice.syncNow())
        val file = JSONObject(alice.test.savedGroups!!)
        ids.forEach { file.getJSONObject(it).getJSONObject("state").remove("color") }
        val updated = Pond(alice.test.restarted().apply { savedGroups = file.toString() })
        val colors = updated.colors()
        assertEquals(2, colors.values.toSet().size)
        assertNull(updated.syncNow())
        assertEquals(colors, Pond(updated.test.restarted()).colors())
    }

    @Test fun theColourIsChosenOnTheScreenOfTheAppsThatShowIt() {
        app.pond.signedIn(account("alice"))
        val id = app.pond.now { create("Family") }
        val other = app.pond.now { create("Work") }
        assertFalse("Group colour" in texts(screen()))
        app.host.groupColors = true
        app.pond.setColor(id, 0)
        app.pond.setColor(other, 1)
        val root = screen()
        assertEquals(2, texts(root).count { it == "Group colour" })
        fun card() = views(root).filterIsInstance<TextView>().first { it.text.toString() == "Group colour" }.parent.parent as ViewGroup
        assertTrue("Green" in texts(card()))
        card().performClick()
        val list = dialog().listView
        assertEquals(listOf("Green", "Blue · Work", "Orange"), (0..2).map { texts(list.adapter.getView(it, null, list)).single() })
        shadowOf(list).performItemClick(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, app.pond.colors()[id])
        assertTrue("Orange" in texts(card()))
    }

    @Test fun aGroupIsMadeAndSomeoneInvitedOnTheScreen() {
        app.pond.signedIn(account("alice"))
        val root = screen()
        tap(root, "Create a group")
        views(dialog().window!!.decorView).filterIsInstance<EditText>().single().setText("Family")
        accept()
        waitFor("group") { "Family" in texts(root) }
        assertTrue("own row of Family" in texts(root))
        waitFor("idle") { app.pond.views.isNotEmpty() && "No invitation received." in texts(root) }
        tap(root, "Invite a Murena account")
        views(dialog().window!!.decorView).filterIsInstance<EditText>().single().setText("bob")
        accept()
        waitFor("invited") { "Invited, waiting for their answer" in texts(root) && "bob" in texts(root) }
        val bob = phone("bob")
        bob.now { join(invitations().single()) }
        tap(root, "Sync now")
        waitFor("member") { "Exclude" in texts(root) }
        // Renamed by its creator, whose name for it is there to be changed.
        assertNull(bob.syncNow())
        assertEquals("Family", bob.views.single().name)
        tap(root, "Rename group")
        val field = views(dialog().window!!.decorView).filterIsInstance<EditText>().single()
        assertEquals("Family", field.text.toString())
        field.setText("Holidays")
        accept()
        waitFor("renamed") { "Holidays" in texts(root) && "Family" !in texts(root) }
        waitFor("sent") { app.pond.views.single().let { it.name == "Holidays" && !it.unsent } }
        assertNull(bob.syncNow())
        assertEquals("Holidays", bob.views.single().name)
    }

    /** Only the creator writes the name: the others are not offered what would fail. */
    @Test fun aMemberIsNotOfferedToRename() {
        val alice = phone("alice")
        val id = alice.now { create("Family") }
        alice.now { invite(id, "bob") }
        app.pond.signedIn(account("bob"))
        app.pond.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        assertNull(app.pond.syncNow())
        val root = screen()
        assertTrue("Family" in texts(root))
        assertTrue("Leave group" in texts(root))
        assertFalse("Rename group" in texts(root))
    }

    private fun members(root: View) = texts(root).filter { it.startsWith("you") || it in setOf("creator", "admin") }

    @Test fun theCreatorNamesAnAdminOnTheScreen() {
        val (_, bob, id) = together()
        val root = screen()
        waitFor("idle") { "Make admin" in texts(root) && "No invitation received." in texts(root) }
        assertEquals("only for the other member", 1, texts(root).count { it == "Make admin" })
        tap(root, "Make admin")
        assertTrue(texts(dialog().window!!.decorView).any { "update the app on every phone" in it })
        accept()
        waitFor("named") { "admin" in members(root) && "Remove as admin" in texts(root) }
        assertNull(bob.syncNow())
        assertTrue(bob.views.single().manages)
        // The admin lets someone in while the creator does nothing.
        val carol = phone("carol")
        bob.now { invite(id, "carol") }
        carol.now { join(invitations().single()) }
        assertNull(bob.syncNow())
        assertNull(carol.syncNow())
        assertEquals(listOf("alice", "bob", "carol"), carol.views.single().members.map { it.account })
        waitFor("idle again") { "No invitation received." in texts(root) }
        tap(root, "Remove as admin")
        accept()
        waitFor("a member again") { "admin" !in members(root) && texts(root).count { it == "Make admin" } == 2 }
        assertNull(bob.syncNow())
        assertFalse(bob.views.single().manages)
    }

    @Test fun anAdminIsOfferedWhatTheyMayDo() {
        val alice = phone("alice")
        val id = alice.now { create("Family") }
        alice.now { invite(id, "carol") }
        val carol = phone("carol").also { it.now { join(invitations().single()) } }
        assertNull(alice.syncNow())
        alice.now { invite(id, "bob") }
        app.pond.signedIn(account("bob"))
        app.pond.now { join(invitations().single()) }
        assertNull(alice.syncNow())
        alice.now { setAdmin(id, alice.views.single().members.single { it.account == "bob" }.id, true) }
        assertNull(app.pond.syncNow())
        val root = screen()
        assertTrue(texts(root).containsAll(listOf("you, admin", "creator", "Invite a Murena account", "Rename group", "Leave group")))
        assertEquals("carol, not the creator", 1, texts(root).count { it == "Exclude" })
        assertFalse("Make admin" in texts(root) || "Delete group" in texts(root))
        waitFor("idle") { "No invitation received." in texts(root) }
        tap(root, "Exclude")
        accept()
        waitFor("excluded") { "carol" !in texts(root) }
        assertEquals(1, app.pond.views.size)
        carol.syncNow()
        assertTrue(carol.views.isEmpty())
    }

    private val scheduler get() = app.getSystemService(android.app.job.JobScheduler::class.java)
    private val nextCheck get() = scheduler.getPendingJob(JoinJob.ID)?.minLatencyMillis

    /** Android starts the check set for later. */
    private fun runJob() {
        val service = Robolectric.buildService(JoinJob::class.java).create().get()
        val params = org.robolectric.shadow.api.Shadow.newInstanceOf(android.app.job.JobParameters::class.java)
        assertTrue(service.onStartJob(params))
        waitFor("job") { shadowOf(service).isJobFinished }
    }

    private var later = 0L

    private fun pass(seconds: Long) {
        later += seconds * 1000
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(seconds))
    }

    private fun Pond.withClock() = also { it.clock = { System.currentTimeMillis() + later } }

    @Test fun withTheCreatorsAppClosedTheInvitedPersonComesInAndGetsTheContent() {
        app.host.phone = app
        val alice = app.pond.also { it.signedIn(account("alice")) }
        assertNull("nobody is expected", nextCheck)
        val id = alice.now { create("Family") }
        assertNull(nextCheck)
        val sent = ArrayList<Long>()
        app.host.work = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) { sent.add(group.epoch) }
        }
        alice.invite(id, "bob")
        waitFor("invited") { alice.views.single().invited == listOf("bob") && nextCheck != null }
        assertEquals(60_000L, nextCheck)

        runJob()
        assertEquals("not accepted: a small check, no exchange", 0, sent.size)
        assertEquals("the next one is set", 60_000L, nextCheck)

        val bob = phone("bob")
        bob.now { join(invitations().single()) }
        runJob()
        assertEquals(2, alice.views.single().members.size)
        assertEquals("the content is sent with the new key", listOf(1L), sent)
        assertNull("nobody is expected any more", nextCheck)

        assertNull(bob.syncNow())
        assertTrue(bob.views.single().joined)
    }

    @Test fun withTheScreensOpenNobodyHasToSync() {
        val alice = app.pond.also { it.signedIn(account("alice")) }.withClock()
        val bob = phone("bob").withClock()
        val id = alice.now { create("Family") }
        alice.invite(id, "bob")
        waitFor("invited") { alice.views.single().invited == listOf("bob") }
        var rounds = 0
        bob.test.work = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) { rounds++ }
        }
        val screen = {}
        alice.listen(screen)
        bob.listen(screen)
        bob.now { join(invitations().single()) }
        assertFalse(bob.views.single().joined)
        for (i in 1..4) {
            pass(11)
            waitFor("checks") { Thread.sleep(50); true }
        }
        waitFor("joined") { bob.views.single().joined }
        assertTrue("the newcomer looks for what is sent again", rounds >= 1)
        assertEquals(2, alice.views.single().members.size)

        // Then it stops.
        pass(16 * 60)
        waitFor("last") { Thread.sleep(100); true }
        val then = rounds
        for (i in 1..5) {
            pass(120)
            waitFor("quiet") { Thread.sleep(20); true }
        }
        assertEquals(then, rounds)
        alice.unlisten(screen)
        bob.unlisten(screen)
    }

    @Test fun checksGetRarerThenStop() {
        app.host.phone = app
        val alice = app.pond.also { it.signedIn(account("alice")) }.withClock()
        val id = alice.now { create("Family") }
        alice.invite(id, "bob")
        waitFor("invited") { nextCheck != null }
        pass(2 * 3600)
        runJob()
        assertEquals("a twentieth of the time gone by", 6L, nextCheck!! / 60_000)
        alice.invite(id, "carol")
        waitFor("often again") { nextCheck == 60_000L }
        pass(24 * 3600)
        runJob()
        assertEquals(15 * 60_000L, nextCheck)
        pass(7 * 24 * 3600)
        runJob()
        assertNull(nextCheck)
        alice.invite(id, "dave")
        waitFor("again") { nextCheck != null }
        alice.out()
        assertNull("signed out", nextCheck)
    }

    @Test fun whoAcceptedIsNotToldToWaitForAnApproval() {
        val alice = phone("alice")
        val id = alice.now { create("Family") }
        assertFalse(alice.now { invite(id, "bob") })
        app.pond.signedIn(account("bob"))
        val root = screen()
        waitFor("invitation") { "Join" in texts(root) }
        tap(root, "Join")
        waitFor("joining") { "Joining the group…" in texts(root) }
        assertTrue(texts(root).any { "nobody has anything to approve" in it })
    }

    /** Sending a shared folder may take minutes. */
    @Test fun anInvitationDoesNotWaitForALongExchange() {
        val alice = app.pond.also { it.signedIn(account("alice")) }
        val bob = phone("bob")
        val busy = bob.now { create("Bob's own") }
        val id = alice.now { create("Family") }
        val end = CountDownLatch(1)
        val begun = CountDownLatch(2)
        val long = object : SyncWork {
            override fun exchange(session: Pond.Session, group: GroupState) {
                begun.countDown()
                end.await()
            }
        }
        for (p in listOf(alice, bob)) {
            p.test.work = long
            p.sync()
        }
        waitFor("exchanges") { begun.count == 0L }
        try {
            alice.invite(id, " bob ")
            assertEquals("shown at once", setOf("bob"), alice.views.single().run { asked.keys + invited })
            waitFor("sent") { alice.views.single().invited == listOf("bob") && alice.views.single().asked.isEmpty() }
            val found = ArrayList<Invitation>()
            bob.run({ invitations() }, soon = true) { found.addAll(it.getOrThrow()) }
            waitFor("received") { found.size == 1 }
            var joined = false
            bob.run({ join(found.single()) }, soon = true) { joined = it.isSuccess }
            waitFor("asked to join") { joined }
        } finally {
            end.countDown()
        }
        assertNull(alice.syncNow())
        assertNull(bob.syncNow())
        assertEquals(setOf(busy, id), bob.views.filter { it.joined }.map { it.id }.toSet())
        assertEquals(2, alice.views.single().members.size)
    }

    @Test fun anInvitationWithoutANetworkIsSentLater() {
        val alice = app.pond.also { it.signedIn(account("alice")) }
        val id = alice.now { create("Family") }
        server.writesLeft = 0
        var failed: Throwable? = null
        alice.invite(id, "bob") { failed = it.exceptionOrNull() }
        waitFor("failure") { failed != null }
        assertEquals(mapOf("bob" to ""), alice.views.single().asked)
        server.writesLeft = Int.MAX_VALUE
        val again = Pond(alice.test.restarted())
        assertEquals("the app was stopped meanwhile", mapOf("bob" to ""), again.views.single().asked)
        assertNull(again.syncNow())
        assertEquals(listOf("bob"), again.views.single().invited)
        assertEquals(1, server.shares.size)
        assertNull(again.syncNow())
        assertEquals("only once", 1, server.shares.size)
    }

    @Test fun anUnknownAccountIsShownUntilItIsTakenAway() {
        app.pond.signedIn(account("alice"))
        val id = app.pond.now { create("Family") }
        val root = screen()
        app.pond.invite(id, "nobody")
        val says = "No Murena account matches"
        waitFor("said") { texts(root).any { it.startsWith(says) } }
        assertNull(app.pond.syncNow())
        assertEquals(mapOf("nobody" to GroupState.UNKNOWN), app.pond.views.single().asked)
        waitFor("idle") { "No invitation received." in texts(root) }
        tap(root, "Cancel")
        waitFor("gone") { texts(root).none { it.startsWith(says) } }
        assertTrue(app.pond.views.single().asked.isEmpty())
    }

    @Test fun comparedNumbersAreMarkedAndAChangeIsTold() {
        val (alice, _, id) = together()
        val root = screen()
        assertTrue(texts(root).toString(), "you, creator" in texts(root))
        waitFor("idle") { "No invitation received." in texts(root) }
        tap(root, "Verify members")
        waitFor("numbers") { ShadowDialog.getLatestDialog() != null }
        assertTrue(texts(dialog().window!!.decorView).any { "Group check code" in it && "bob\n" in it })
        accept()
        waitFor("verified") { "verified" in texts(root) }
        // Someone put another key in bob's place.
        val host = alice.host as TestHost
        val o = JSONObject(host.savedGroups!!)
        val confirmed = o.getJSONObject(id).getJSONObject("state").getJSONObject("confirmed")
        confirmed.put(confirmed.keys().next(), "00000")
        host.savedGroups = o.toString()
        app.current = Pond(host)
        val after = texts(screen())
        assertTrue(after.toString(), "Safety number changed: bob. Compare it again before trusting this member." in after)
        assertFalse("verified" in after)
    }

    @Config(qualifiers = "fr-night")
    @Test fun theScreenSpeaksFrench() {
        together()
        val shown = texts(screen())
        assertTrue(shown.toString(), "Vérifier les membres" in shown && "vous, créateur" in shown)
    }
}
