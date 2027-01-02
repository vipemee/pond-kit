package io.github.vipemee.pond

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Several admins in one group: alice creates it, bob is an admin. */
class AdminsTest {
    private var t = 1000L
    private val server = Server()

    private inner class Phone(val account: String) {
        lateinit var s: GroupState
        private var saved = ""
        var groups = make()

        private fun make() = Groups(
            server.cloud(account), "Pond", "pondtest", { saved = it.toJson().toString() }, { t++ }, account, listOf("pos"), { listOf("pos/$it.bin") },
        )

        fun restart() {
            groups = make()
            s = GroupState.fromJson(JSONObject(saved))
        }

        fun sync() {
            groups.refresh(s)
            if (s.manages) groups.approve(s)
        }

        fun accepts() {
            s = groups.requestJoin(groups.invitations(emptySet()).single())
        }

        val id get() = s.memberId
        val accounts get() = s.members.map { it.account }
    }

    private val alice = Phone("alice")
    private val bob = Phone("bob")
    private val carol = Phone("carol")
    private val dave = Phone("dave")

    private fun join(who: Phone, by: Phone) {
        by.groups.invite(by.s, who.account)
        who.accepts()
        by.sync()
        who.sync()
        assertTrue(who.s.joined)
    }

    /** Alice, bob who is an admin, and carol. */
    private fun family() {
        alice.s = alice.groups.create("Family", "alice")
        join(bob, alice)
        join(carol, alice)
        alice.groups.setAdmin(alice.s, bob.id, true)
        sync(bob, carol)
        assertTrue(bob.s.manages)
        assertFalse(carol.s.manages)
    }

    private fun sync(vararg phones: Phone) = phones.forEach { it.sync() }

    private fun together(vararg phones: Phone) = phones.forEach {
        assertEquals(alice.s.epoch, it.s.epoch)
        assertArrayEquals(alice.s.keys[alice.s.epoch], it.s.keys[it.s.epoch])
        assertEquals(alice.s.name, it.s.name)
        assertEquals(alice.accounts, it.accounts)
        assertEquals(alice.s.admins, it.s.admins)
        assertFalse(it.s.configDue)
        assertTrue(it.s.outbox.isEmpty())
    }

    @Test fun anAdminInvitesWhileTheCreatorIsAway() {
        family()
        join(dave, bob)
        assertEquals(listOf("alice", "bob", "carol", "dave"), dave.accounts)
        assertEquals("Family", dave.s.name)
        sync(carol, alice, bob)
        together(bob, carol, dave)
        assertEquals("the files stay with the creator", setOf("alice"), server.shares.map { it.owner }.toSet())
    }

    @Test fun anAdminExcludesAndTheCreatorsPhoneRevokesTheShare() {
        family()
        val old = carol.s.epoch
        bob.groups.remove(bob.s, carol.id)
        assertTrue("only the creator can revoke this share", server.shares.any { it.with == "carol" })
        assertThrows(GroupGone::class.java) { carol.sync() }
        assertNull("no new key", carol.s.keys[old + 1])
        sync(alice)
        assertFalse(server.shares.any { it.with == "carol" })
        sync(bob)
        together(bob)
        assertEquals(listOf("alice", "bob"), alice.accounts)
        assertTrue(alice.s.revoke.isEmpty() && bob.s.revoke.isEmpty())
        // She can come back, and is not revoked again.
        join(carol, bob)
        sync(alice, bob, carol, alice)
        together(bob, carol)
    }

    @Test fun anAdminRevokesTheirOwnShareAtOnce() {
        family()
        join(dave, bob)
        bob.groups.remove(bob.s, dave.id)
        assertFalse(server.shares.any { it.with == "dave" })
    }

    @Test fun anAdminRenames() {
        family()
        bob.groups.rename(bob.s, "Holidays")
        sync(alice, carol)
        assertEquals("Holidays", alice.s.name)
        together(bob, carol)
        alice.groups.rename(alice.s, "Winter")
        sync(bob, carol)
        together(bob, carol)
    }

    @Test fun twoChangesAtOnceDoNotSplitTheGroup() {
        family()
        // Both start from the same epoch.
        alice.groups.invite(alice.s, "dave")
        dave.accepts()
        bob.groups.remove(bob.s, carol.id)
        bob.groups.rename(bob.s, "Holidays")
        alice.groups.approve(alice.s)
        sync(dave, bob, alice)
        assertEquals(listOf("alice", "bob", "dave"), alice.accounts)
        assertEquals("Holidays", alice.s.name)
        together(bob, dave)
    }

    @Test fun aChangeWhoseAnswerIsLostIsNotMadeTwice() {
        family()
        server.answerLost = true
        assertThrows(IOException::class.java) { bob.groups.remove(bob.s, carol.id) }
        assertNotNull(bob.s.trial)
        bob.restart()
        sync(bob, alice, bob)
        assertEquals(listOf("alice", "bob"), bob.accounts)
        together(bob)
    }

    @Test fun aChangeNotSentLosesAgainstAnotherPhones() {
        family()
        server.writesLeft = 0
        assertThrows(IOException::class.java) { bob.groups.remove(bob.s, carol.id) }
        server.writesLeft = Int.MAX_VALUE
        alice.groups.setAdmin(alice.s, carol.id, true)
        bob.restart()
        sync(bob, carol)
        assertEquals("carol is an admin now", listOf("alice", "bob", "carol"), bob.accounts)
        together(bob, carol)
    }

    @Test fun anAdminNamedWithoutANetworkIsNamedLater() {
        alice.s = alice.groups.create("Family", "alice")
        join(bob, alice)
        server.writesLeft = 0
        assertThrows(IOException::class.java) { alice.groups.setAdmin(alice.s, bob.id, true) }
        server.writesLeft = Int.MAX_VALUE
        alice.restart()
        sync(alice, bob)
        assertTrue(bob.s.manages)
        together(bob)
        assertTrue(server.shares.single { it.with == "bob" }.canShare)
    }

    @Test fun everyFailureOfTheNetworkIsMadeGood() {
        for (n in 0..8) {
            server.files.clear(); server.folders.clear(); server.shares.clear(); server.tags.clear()
            family()
            bob.groups.invite(bob.s, "dave")
            dave.accepts()
            server.writesLeft = n
            runCatching { bob.sync() }
            server.writesLeft = Int.MAX_VALUE
            bob.restart()
            sync(bob, dave, carol, alice)
            assertEquals("after $n writes", listOf("alice", "bob", "carol", "dave"), alice.accounts)
            together(bob, carol, dave)
        }
    }

    @Test fun whatAnAdminMayNotDo() {
        family()
        alice.groups.setAdmin(alice.s, carol.id, true)
        sync(bob, carol)
        assertThrows(IllegalArgumentException::class.java) { bob.groups.remove(bob.s, carol.id) }
        assertThrows(IllegalArgumentException::class.java) { bob.groups.remove(bob.s, alice.id) }
        assertThrows(IllegalArgumentException::class.java) { bob.groups.setAdmin(bob.s, carol.id, false) }
        assertThrows(IllegalArgumentException::class.java) { bob.groups.delete(bob.s) }
        // Nor by going round the app: the engine refuses it, when it is sent as when it is received.
        fun engine(p: Phone) = MlsKmpEngine().apply { importState(p.s.mls) }
        assertThrows(Exception::class.java) { engine(bob).removeMember(alice.id) }
        assertThrows(Exception::class.java) { engine(bob).removeMember(carol.id) }
        assertThrows(Exception::class.java) { engine(bob).setAdmins(setOf(bob.id)) }
        alice.groups.setAdmin(alice.s, carol.id, false)
        sync(carol)
        assertThrows(Exception::class.java) { engine(carol).removeMember(bob.id) }
        assertThrows(Exception::class.java) { engine(carol).setAdmins(setOf(carol.id)) }
    }

    @Test fun anAdminNoLongerOneStaysAsAMember() {
        family()
        join(dave, bob)
        bob.groups.invite(bob.s, "erin")
        sync(alice)
        alice.groups.setAdmin(alice.s, bob.id, false)
        sync(bob, carol, dave, alice)
        assertFalse(bob.s.manages)
        assertFalse(server.shares.any { it.with == "erin" })
        assertFalse(server.shares.single { it.with == "bob" }.canShare)
        together(bob, carol, dave)
        // The creator goes on alone.
        alice.groups.remove(alice.s, carol.id)
        sync(bob, dave)
        together(bob, dave)
    }

    @Test fun theMembersAnAdminInvitedStayWhenTheAdminIsExcluded() {
        server.resharesGoToo = true
        family()
        join(dave, bob)
        sync(alice)
        alice.groups.remove(alice.s, bob.id)
        assertEquals("alice", server.shares.single { it.with == "dave" }.by)
        assertEquals(emptySet<String>(), alice.s.admins)
        sync(dave, carol)
        together(carol, dave)
    }

    @Test fun anAdminLeaves() {
        server.resharesGoToo = true
        family()
        join(dave, bob)
        sync(carol, alice)
        bob.groups.leave(bob.s)
        sync(carol, dave)
        assertEquals(setOf(bob.id), carol.s.left)
        sync(alice, carol, dave)
        assertEquals(listOf("alice", "carol", "dave"), alice.accounts)
        assertFalse(server.shares.any { it.with == "bob" })
        together(carol, dave)
    }

    @Test fun anAdminExcludesWhoLeft() {
        family()
        carol.groups.leave(carol.s)
        sync(bob)
        assertEquals(listOf("alice", "bob"), bob.accounts)
        sync(alice, bob)
        together(bob)
    }

    @Test fun aFolderTakenAwayForAMomentDoesNotEndTheGroup() {
        family()
        join(dave, bob)
        sync(alice)
        server.shares.removeAll { it.with == "dave" }
        assertThrows(FolderMissing::class.java) { dave.sync() }
        sync(alice, dave)
        together(bob, dave)
        server.shares.removeAll { it.with == "dave" }
        assertThrows(GroupGone::class.java) { dave.sync() } // the creator shares it now: it was taken away for good
    }

    @Test fun aPhoneThatCouldNotFollowDoesOnceUpdated() {
        alice.s = alice.groups.create("Family", "alice")
        join(bob, alice)
        val before = bob.s.toJson()
        alice.groups.setAdmin(alice.s, bob.id, true)
        // As an earlier version leaves it: the commit was refused for good, and "admins" is not known.
        val name = server.files.keys.single { "/mls/e" in it }
        before.getJSONArray("applied").put("${name.substringAfterLast('/')} ${server.tags[name]}")
        before.remove("admins")
        bob.s = GroupState.fromJson(JSONObject(before.toString()))
        sync(bob)
        together(bob)
        assertTrue(bob.s.manages)
    }
}
