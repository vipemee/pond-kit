package io.github.vipemee.pond

import android.app.Activity
import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import io.github.vipemee.pond.ui.GroupsActivity
import io.github.vipemee.pond.ui.LoginActivity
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
import java.io.IOException

/** An app on one phone, with its storage in memory. */
class TestHost(private val server: Server) : PondHost(), PondStorage {
    val told = ArrayList<String>()
    val logged = ArrayList<String>()
    var savedAccount: LoginFlow.Account? = null
    var savedGroups: String? = null
    var guard: Confinement? = null
    var work: SyncWork? = null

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
        return server.cloud(account.login)
    }

    override fun loadAccount() = savedAccount
    override fun saveAccount(account: LoginFlow.Account?) { savedAccount = account }
    override fun loadGroups() = savedGroups
    override fun saveGroups(text: String?) { savedGroups = text }

    override fun log(tag: String, message: String) { synchronized(logged) { logged.add("$tag: $message") } }
    override fun signedIn() { told.add("signed in") }
    override fun signedOut(groups: List<GroupView>) { told.add("signed out of ${groups.size}") }
    override fun beforeRevoke(account: LoginFlow.Account) { log("test", "before revoke") }
    override fun joined(group: GroupView) { told.add("joined ${group.name}") }
    override fun memberAdmitted(group: GroupView) { told.add("admitted, now ${group.members.size}") }
    override fun groupGone(group: GroupView, left: Boolean) { told.add(if (left) "left" else "gone") }
    override fun syncWork() = work
    override fun groupRows(activity: Activity, group: GroupView) = listOf(activity.label("own row of ${group.name}"))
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
        assertEquals(id, bob.views.single().folder)
        // The guard opens that folder and no other.
        (bob.host as TestHost).guard!!.let {
            it.check("$id/pos/x.bin")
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
        waitFor("saved") { (alice.host as TestHost).savedGroups == "{}" }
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

    @Test fun signingOutForgetsEverythingAtOnce() {
        val (alice, _, id) = together()
        val messages = alice.messages(id)!!
        var revoked: Boolean? = null
        alice.signOut { revoked = it }
        val host = alice.host as TestHost
        assertNull(host.savedAccount)
        assertNull(host.savedGroups)
        assertNull(alice.cloud)
        assertTrue(alice.views.isEmpty())
        assertThrows(IllegalStateException::class.java) { messages.encryptApplicationMessage(ByteArray(1)) }
        waitFor("revocation") { revoked != null }
        assertEquals(false, revoked) // no such server
        assertTrue("test: before revoke" in host.logged)
        assertEquals("signed out of 1", alice.told.last())
        assertNull(host.savedGroups)
        // The log names nobody and gives no secret.
        assertTrue(host.logged.toString(), host.logged.none { l -> listOf("alice", "bob", "Family", "secret").any { it in l } })
    }

    // The shared screens.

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
        waitFor("invited") { "bob: invited, has not accepted yet." in texts(root) }
        val bob = phone("bob")
        bob.now { join(invitations().single()) }
        tap(root, "Sync now")
        waitFor("member") { "Exclude" in texts(root) }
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
