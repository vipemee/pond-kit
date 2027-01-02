package io.github.vipemee.pond

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.concurrent.thread

private class Phone(val server: Server, val account: String, val clock: () -> Long) {
    var saved: String = ""
    var diskFull = false
    private var lastEpoch = 0L
    val groups = Groups(
        server.cloud(account), "Pond", "pondtest", ::save, clock, account, listOf("pos"), { listOf("pos/$it.bin") },
    )

    /** Checks that a phone stopped just after this write could go on: the state is whole. */
    private fun save(s: GroupState) {
        if (diskFull) throw java.io.IOException("disk full")
        val text = s.toJson().toString()
        val read = GroupState.fromJson(JSONObject(text))
        if (read.joined) {
            val engine = MlsKmpEngine().apply { importState(read.mls) }
            assertEquals(read.epoch, engine.epoch)
            assertTrue(read.epoch in read.keys)
            // A creator never records a new epoch without what the others need to follow.
            if (read.isCreator && read.epoch > lastEpoch) assertTrue(read.outbox.any { it.path.endsWith("-c.bin") })
        }
        lastEpoch = read.epoch
        saved = text
    }

    /** The app was stopped and started again: only what was saved is left. */
    fun restart(): Pair<Phone, GroupState> = Phone(server, account, clock).let { again ->
        again.saved = saved
        val s = GroupState.fromJson(JSONObject(saved))
        again.lastEpoch = s.epoch
        again to s
    }
}

class GroupsTest {
    private var t = 1000L
    private val server = Server()
    private val alice = Phone(server, "alice") { t++ }
    private val bob = Phone(server, "bob") { t++ }
    private val carol = Phone(server, "carol") { t++ }

    private fun join(who: Phone, creator: GroupState): GroupState {
        alice.groups.invite(creator, who.account)
        val invitation = who.groups.invitations(emptySet()).single()
        assertEquals("alice", invitation.inviter)
        val s = who.groups.requestJoin(invitation)
        who.groups.refresh(s)
        assertFalse(s.joined)
        assertEquals(listOf(who.account), alice.groups.approve(creator))
        who.groups.refresh(s)
        assertTrue(s.joined)
        return s
    }

    @Test fun joinGivesTheSameKeyNameAndSafetyNumbers() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        assertEquals("Family", b.name)
        assertEquals(listOf("alice", "bob"), b.members.map { it.account })
        assertEquals(a.epoch, b.epoch)
        assertArrayEquals(a.keys[a.epoch], b.keys[b.epoch])
        assertEquals(alice.groups.safetyNumbers(a), bob.groups.safetyNumbers(b))
        assertEquals(alice.groups.checkCode(a), bob.groups.checkCode(b))
        assertFalse(server.files.values.any { String(it, Charsets.ISO_8859_1).contains("Family") })
    }

    @Test fun theCreatorRenamesTheGroupForEveryone() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        alice.groups.rename(a, "Draft")
        alice.groups.rename(a, " Holidays ")
        bob.groups.refresh(b)
        assertEquals(listOf("Holidays", "Holidays"), listOf(a.name, b.name))
        assertEquals(listOf("alice", "bob"), b.members.map { it.account })
        assertEquals("no new key for a name", a.epoch, b.epoch)
        assertFalse(server.files.values.any { String(it, Charsets.ISO_8859_1).contains("Holidays") })
        // Someone who comes in later gets it too, and it stays for the one who was there.
        val c = join(carol, a)
        bob.groups.refresh(b)
        assertEquals(listOf("Holidays", "Holidays"), listOf(b.name, c.name))
        assertThrows(IllegalArgumentException::class.java) { alice.groups.rename(a, " ") }
        assertThrows(IllegalArgumentException::class.java) { bob.groups.rename(b, "Mine") }
        assertEquals("Holidays", b.name)
    }

    @Test fun aNameGivenWithoutANetworkIsSentLater() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        server.writesLeft = 0
        assertThrows(IOException::class.java) { alice.groups.rename(a, "Holidays") }
        bob.groups.refresh(b)
        assertEquals("Family", b.name)
        val (again, restored) = alice.restart()
        assertEquals("Holidays", restored.name)
        server.writesLeft = Int.MAX_VALUE
        again.groups.refresh(restored)
        assertTrue(restored.outbox.isEmpty())
        bob.groups.refresh(b)
        assertEquals("Holidays", b.name)
    }

    @Test fun anEarlierMemberFollowsALaterJoin() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        join(carol, a)
        bob.groups.refresh(b)
        assertEquals(a.epoch, b.epoch)
        assertArrayEquals(a.keys[a.epoch], b.keys[b.epoch])
        assertEquals(3, b.members.size)
    }

    @Test fun anExcludedMemberGetsNoNewKeyAndNoFolder() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val c = join(carol, a)
        bob.groups.refresh(b)
        alice.groups.remove(a, b.memberId)
        carol.groups.refresh(c)
        assertArrayEquals(a.keys[a.epoch], c.keys[c.epoch])
        assertNotEquals(a.epoch, b.epoch)
        assertThrows(GroupGone::class.java) { bob.groups.refresh(b) }
        assertEquals(2, c.members.size)
    }

    @Test fun aReceivedShareIsRecognisedByTheRecipientsPath() {
        val guard = Confinement("Pond") { emptyList() }
        val id = "0123456789abcdef0123456789abcdef"
        assertTrue(guard.isGroupFolder("/$id"))
        assertTrue(guard.isGroupFolder("/Shares/$id/"))
        assertFalse(guard.isGroupFolder("/Photos"))
    }

    @Test fun anotherAppsInvitationIsNotOffered() {
        server.cloud("alice").share("Pond/0123456789abcdef0123456789abcdef", "bob", "hopmap://join#g=0123456789abcdef0123456789abcdef")
        assertTrue(bob.groups.invitations(emptySet()).isEmpty())
    }

    @Test fun aRequestWithoutTheSecretIsRefused() {
        val a = alice.groups.create("Family", "alice")
        alice.groups.invite(a, "bob")
        val real = bob.groups.invitations(emptySet()).single()
        val forged = Invitation(real.groupId, JoinAuth.newSecret(), real.inviter, real.folder)
        bob.groups.requestJoin(forged)
        assertTrue(alice.groups.approve(a).isEmpty())
        assertEquals(1, a.members.size)
    }

    @Test fun theStateSurvivesARestart() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val (again, restored) = bob.restart()
        join(carol, a)
        again.groups.refresh(restored)
        assertEquals(a.epoch, restored.epoch)
        assertEquals(b.memberId, restored.memberId)
    }

    @Test fun theGuardKeepsTheAppInItsFolders() {
        val guard = Confinement("FrogTick") { listOf("0123456789abcdef0123456789abcdef", "Shared/x") }
        guard.check("FrogTick")
        guard.check("FrogTick/g/config.bin")
        guard.check("0123456789abcdef0123456789abcdef/mls")
        guard.check("Shared/x/config.bin")
        for (bad in listOf(
            "Documents", "HopMap/solo/pos.bin", "FrogTickX/a", "FrogTick/../Documents", "FrogTick//a", "",
            "ffffffffffffffffffffffffffffffff/pos", "Shared", "Shared/y", "FrogTick/a\\..\\b",
        )) assertThrows(bad, SecurityException::class.java) { guard.check(bad) }
        guard.checkShare("FrogTick/0123456789abcdef0123456789abcdef")
        for (bad in listOf("FrogTick", "FrogTick/backup", "FrogTick/0123456789abcdef0123456789abcdef/mls", "Documents/x", "0123456789abcdef0123456789abcdef")) {
            assertThrows(bad, SecurityException::class.java) { guard.checkShare(bad) }
        }
        assertTrue(guard.isGroupFolder("/FrogTick/0123456789abcdef0123456789abcdef"))
    }

    @Test fun listingsAreParsedAndOnlyHttpsIsAccepted() {
        val xml = """<d:multistatus xmlns:d="DAV:">
            <d:response><d:href>/remote.php/dav/files/me/FrogTick/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
            <d:response><d:href>/remote.php/dav/files/me/FrogTick/a%20b.bin</d:href><d:propstat><d:prop><d:getetag>&quot;abc&quot;</d:getetag></d:prop></d:propstat></d:response>
            </d:multistatus>"""
        val e = MurenaCloud.parseList(xml, 5).single()
        assertEquals("a b.bin", e.name)
        assertEquals("abc", e.tag)
        assertEquals("https://murena.io", LoginFlow.normalizeServerUrl("murena.io/"))
        assertThrows(java.io.IOException::class.java) { LoginFlow.normalizeServerUrl("http://murena.io") }
        assertTrue(LoginFlow.isAllowedLoginHost("sso.murena.io", "murena.io"))
        assertFalse(LoginFlow.isAllowedLoginHost("murena.io.example.com", "murena.io"))
    }

    /** All phones are at the same epoch, with the same members and numbers. */
    private fun assertTogether(a: GroupState, vararg others: GroupState) = others.forEach {
        assertEquals(a.epoch, it.epoch)
        assertArrayEquals(a.keys[a.epoch], it.keys[it.epoch])
        assertEquals(a.members.map { m -> m.id }, it.members.map { m -> m.id })
        assertEquals(a.numbers, it.numbers)
    }

    @Test fun aNetworkFailureWhileAdmittingStrandsNobody() {
        for (writes in 0..4) {
            val a = alice.groups.create("Family", "alice")
            val b = join(bob, a)
            alice.groups.invite(a, "carol")
            val c = carol.groups.requestJoin(carol.groups.invitations(setOf()).single { it.groupId == a.groupId })
            server.writesLeft = writes
            // Commit, welcome, config and the request to delete: the fifth write is one too many.
            if (writes < 4) assertThrows(IOException::class.java) { alice.groups.approve(a) } else alice.groups.approve(a)
            // Another failure, then the app is stopped, before the network is back.
            server.writesLeft = 0
            if (writes < 4) assertThrows(IOException::class.java) { alice.groups.refresh(a) }
            val (again, restored) = alice.restart()
            server.writesLeft = Int.MAX_VALUE
            again.groups.refresh(restored)
            assertTrue(again.groups.approve(restored).isEmpty())
            assertTrue(restored.outbox.isEmpty())
            bob.groups.refresh(b)
            carol.groups.refresh(c)
            assertEquals(3, restored.members.size)
            assertTogether(restored, b, c)
            server.shares.clear()
        }
    }

    @Test fun aNetworkFailureWhileExcludingIsFinishedLater() {
        for (writes in 0..4) {
            val a = alice.groups.create("Family", "alice")
            val b = join(bob, a)
            val c = join(carol, a)
            bob.groups.refresh(b)
            server.cloud("bob").put("${b.folder}/pos/${b.memberId}.bin", ByteArray(3))
            server.writesLeft = writes
            // Share, the app's file, commit, config.
            if (writes < 4) assertThrows(IOException::class.java) { alice.groups.remove(a, b.memberId) } else alice.groups.remove(a, b.memberId)
            val (again, restored) = alice.restart()
            assertEquals(2, restored.members.size)
            server.writesLeft = Int.MAX_VALUE
            again.groups.refresh(restored)
            assertTrue(restored.outbox.isEmpty())
            assertTrue(server.shares.none { it.with == "bob" })
            assertTrue(server.files.keys.none { it.endsWith("${b.memberId}.bin") })
            carol.groups.refresh(c)
            assertTogether(restored, c)
            assertThrows(GroupGone::class.java) { bob.groups.refresh(b) }
            server.shares.clear()
        }
    }

    @Test fun nothingIsSentThatIsNotOnDisk() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val files = server.files.keys.toSet()
        val epoch = a.epoch
        alice.diskFull = true
        assertThrows(MlsStateNotSavedException::class.java) { alice.groups.remove(a, b.memberId) }
        assertThrows(MlsStateNotSavedException::class.java) { alice.groups.refresh(a) }
        assertThrows(MlsStateNotSavedException::class.java) { alice.groups.messages(a).encryptApplicationMessage(ByteArray(1)) }
        assertEquals(files, server.files.keys)
        assertEquals(1, server.shares.size)
        // Stopped here, the phone would still be where the others are.
        assertEquals(epoch, alice.restart().second.epoch)
        alice.diskFull = false
        alice.groups.refresh(a)
        assertThrows(GroupGone::class.java) { bob.groups.refresh(b) }
    }

    @Test fun aFileThatNeverAppliesIsDownloadedOnce() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val junk = "${b.folder}/mls/000000000000001-junk-c.bin"
        server.cloud("bob").put(junk, "junk".toByteArray())
        alice.groups.invite(a, "carol")
        val c = carol.groups.requestJoin(carol.groups.invitations(emptySet()).single())
        server.reads.clear()
        repeat(3) {
            bob.groups.refresh(b)
            carol.groups.refresh(c) // bob's welcome is not hers
        }
        assertEquals(1, server.reads.count { it == junk })
        assertEquals(server.reads.toSet().size, server.reads.size)
        // It does not hide what comes next, nor another version of itself.
        alice.groups.approve(a)
        server.cloud("bob").put(junk, "other".toByteArray())
        bob.groups.refresh(b)
        carol.groups.refresh(c)
        assertTogether(a, b, c)
        assertEquals(2, server.reads.count { it == junk })
    }

    @Test fun anUnreadableConfigIsReadAgainOnlyAfterTheNextCommit() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        // bob rewrites the config: refused, he is not the creator.
        val forged = bob.groups.messages(b).encryptApplicationMessage(JSONObject().put("createdBy", b.memberId).toString().toByteArray())
        val c = join(carol, a)
        server.cloud("bob").put("${b.folder}/config.bin", forged)
        server.reads.clear()
        repeat(3) { carol.groups.refresh(c) }
        assertEquals(1, server.reads.count { it.endsWith("config.bin") })
        assertEquals("Family", c.name)
        alice.groups.remove(a, b.memberId)
        carol.groups.refresh(c)
        assertTogether(a, c)
    }

    @Test fun commitsApplyWhateverTheCreatorsClock() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        // An earlier version named its files after a clock that had gone back.
        join(carol, a)
        join(Phone(server, "dave") { t++ }, a)
        val (first, second) = server.files.keys.filter { it.endsWith("-c.bin") }.sorted().takeLast(2)
        server.files[first] = server.files.getValue(second).also { server.files[second] = server.files.getValue(first) }
        bob.groups.refresh(b)
        assertTogether(a, b)
        // This one keeps them in order.
        t = 5
        join(Phone(server, "erin") { t++ }, a)
        t = 1
        alice.groups.remove(a, a.members[2].id)
        assertEquals(server.files.keys.filter { it.endsWith("-c.bin") }, server.files.keys.filter { it.endsWith("-c.bin") }.sorted())
        bob.groups.refresh(b)
        assertTogether(a, b)
    }

    @Test fun oneCanInviteOnesOwnOtherPhone() {
        val a = alice.groups.create("Family", "alice")
        assertFalse(alice.groups.invite(a, "bob"))
        assertTrue(alice.groups.invite(a, "Alice@murena.io"))
        assertTrue(alice.groups.invite(a, "alice"))
        assertThrows(UnknownAccount::class.java) { alice.groups.invite(a, "nobody") }
        assertEquals(1, server.shares.size)
        val second = Phone(server, "alice") { t++ }
        assertTrue(alice.groups.invitations(setOf(a.groupId)).isEmpty())
        val s = second.groups.requestJoin(second.groups.invitations(emptySet()).single())
        assertEquals(listOf("alice"), alice.groups.approve(a))
        second.groups.refresh(s)
        assertTogether(a, s)
        assertFalse(s.isCreator)
        assertTrue(server.files.keys.none { "/invites/" in it })
        // The folder stays within reach of that phone, which must notice its exclusion by itself.
        alice.groups.remove(a, s.memberId)
        assertThrows(GroupGone::class.java) { second.groups.refresh(s) }
        assertFalse(a.keys[a.epoch].contentEquals(s.keys[s.epoch]))
    }

    @Test fun oneIsRecognisedByIdAndBySignInName() {
        val cloud = object : Cloud by server.cloud("alice") {
            override fun userId() = "alice"
        }
        val groups = Groups(cloud, "Pond", "pondtest", {}, { t++ }, "a.smith@example.org")
        val a = groups.create("Family", "a.smith@example.org")
        for (name in listOf("alice", "Alice@murena.io", "a.smith@example.org")) assertTrue(name, groups.invite(a, name))
        assertEquals("one invitation, under one name", setOf("a.smith@example.org"), a.invites.keys)
        assertTrue(server.shares.isEmpty())
        assertFalse(groups.invite(a, "bob"))
        groups.delete(a)
        assertTrue(server.files.keys.none { "/invites/" in it })
    }

    @Test fun theInvitationOfADeletedGroupIsNotOffered() {
        val a = alice.groups.create("Family", "alice")
        alice.groups.invite(a, "alice")
        server.cloud("alice").delete(a.folder)
        assertTrue(alice.groups.invitations(emptySet()).isEmpty())
    }

    @Test fun aUsedInvitationIsNotOfferedAgain() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val share = server.shares.single()
        bob.groups.leave(b)
        server.shares.add(share) // it could not be given back
        assertEquals(1, bob.groups.invitations(emptySet()).size)
        assertTrue(bob.groups.invitations(emptySet(), setOf(b.request)).isEmpty())
        alice.groups.invite(a, "bob")
        assertEquals(1, bob.groups.invitations(emptySet(), setOf(b.request)).size)
    }

    private fun departures() = server.files.keys.filter { it.endsWith("-l.bin") }

    @Test fun whoLeavesIsSeenAsGoneThenExcludedByTheCreatorsPhone() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val c = join(carol, a) // bob does not know of carol yet: his message must still be readable
        bob.groups.leave(b)

        carol.groups.refresh(c)
        assertEquals(setOf(b.memberId), c.left)
        assertEquals("bob could still read", 3, c.members.size)
        assertEquals(setOf(b.memberId), carol.restart().second.left)
        val reads = server.reads.size
        carol.groups.refresh(c)
        assertEquals("read once", reads, server.reads.size)

        val before = a.epoch
        alice.groups.refresh(a)
        assertEquals(listOf("alice", "carol"), a.members.map { it.account })
        assertEquals(before + 1, a.epoch)
        assertTrue("bob's access is gone", server.shares.none { it.with == "bob" })
        assertTrue(departures().isEmpty())
        carol.groups.refresh(c)
        assertEquals(listOf("alice", "carol"), c.members.map { it.account })
        assertTrue(c.left.isEmpty())
        assertArrayEquals(a.keys[a.epoch], c.keys[c.epoch])
        alice.groups.refresh(a)
        assertEquals("only once", before + 1, a.epoch)

        // Invited again, bob is someone new.
        alice.groups.invite(a, "bob")
        val again = bob.groups.requestJoin(bob.groups.invitations(emptySet(), setOf(b.request)).single())
        alice.groups.approve(a)
        bob.groups.refresh(again)
        carol.groups.refresh(c)
        assertEquals(listOf("alice", "carol", "bob"), c.members.map { it.account })
        assertNotEquals(b.memberId, again.memberId)
    }

    @Test fun nobodyCanSayThatSomeoneElseLeft() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val c = join(carol, a)
        bob.groups.refresh(b)
        fun say(what: String) = carol.groups.messages(c).encryptApplicationMessage(what.toByteArray())
        val path = "${b.folder}/mls/${b.memberId}-l.bin"
        for (forged in listOf(say("""{"left":"${b.memberId}"}"""), "x".toByteArray())) {
            server.cloud("carol").put(path, forged)
            alice.groups.refresh(a)
            bob.groups.refresh(b)
            assertEquals(3, a.members.size)
            assertTrue(b.left.isEmpty())
        }
        // Another message of bob is not a departure either.
        server.cloud("carol").put(path, bob.groups.messages(b).encryptApplicationMessage("here".toByteArray()))
        alice.groups.refresh(a)
        assertEquals(3, a.members.size)
        // Nor does it hide the real one.
        bob.groups.leave(b)
        alice.groups.refresh(a)
        assertEquals(listOf("alice", "carol"), a.members.map { it.account })
    }

    @Test fun invitedAgainBeforeTheCreatorSawTheDeparture() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        bob.groups.leave(b)
        alice.groups.invite(a, "bob")
        alice.groups.refresh(a)
        assertEquals(listOf("alice"), a.members.map { it.account })
        assertEquals(1, server.shares.size)
        assertEquals(1, bob.groups.invitations(emptySet(), setOf(b.request)).size)
        assertTrue(a.outbox.isEmpty())
    }

    @Test fun anInvitationSentBeforeTheDepartureStays() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        alice.groups.invite(a, "bob")
        bob.groups.leave(b)
        alice.groups.refresh(a)
        assertEquals(listOf("alice"), a.members.map { it.account })
        assertEquals(1, server.shares.size)
        assertEquals(1, bob.groups.invitations(emptySet(), setOf(b.request)).size)
    }

    @Test fun anInvitationIsTakenBack() {
        val a = alice.groups.create("Family", "alice")
        alice.groups.invite(a, "carol")
        val used = carol.groups.requestJoin(carol.groups.invitations(emptySet()).single())
        alice.groups.uninvite(a, "carol")
        assertTrue(server.shares.isEmpty() && a.invites.isEmpty() && a.outbox.isEmpty())
        assertTrue("too late", alice.groups.approve(a).isEmpty())
        assertThrows(GroupGone::class.java) { carol.groups.refresh(used) }

        // A second phone of a member's account is no longer awaited; the first keeps its access.
        val b = join(bob, a)
        alice.groups.invite(a, "bob")
        alice.groups.uninvite(a, "bob")
        assertEquals(1, server.shares.size)
        bob.groups.refresh(b)
        alice.groups.remove(a, b.memberId)
        assertTrue("and loses it when excluded", server.shares.isEmpty())
    }

    @Test fun oneOfTwoPhonesOfAnAccountLeaves() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val second = Phone(server, "bob") { t++ }
        val b2 = join(second, a)
        bob.groups.refresh(b)
        bob.groups.leave(b)
        alice.groups.refresh(a)
        second.groups.refresh(b2)
        assertEquals(listOf(a.memberId, b2.memberId), b2.members.map { it.id })
        assertEquals("the other phone keeps its access", listOf("bob"), server.shares.map { it.with })
    }

    @Test fun leavingWithoutANetworkFailsAndTheGroupStays() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        server.writesLeft = 0
        assertThrows(IOException::class.java) { bob.groups.leave(b) }
        server.writesLeft = Int.MAX_VALUE
        bob.groups.refresh(b)
        bob.groups.leave(b)
        // The network fails in the middle of what the creator then does: it is finished later.
        server.writesLeft = 2
        assertThrows(IOException::class.java) { alice.groups.refresh(a) }
        server.writesLeft = Int.MAX_VALUE
        val (again, restored) = alice.restart()
        again.groups.refresh(restored)
        assertEquals(1, restored.members.size)
        assertTrue(restored.outbox.isEmpty() && server.shares.isEmpty() && departures().isEmpty())
    }

    @Test fun aGroupThatIsGoneCanStillBeLeft() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        alice.groups.delete(a)
        bob.groups.leave(b)
    }

    @Test fun aReceivedFolderGoesIntoTheAppsFolder() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        assertEquals("Pond/${a.groupId}", b.folder)
        assertEquals(b.folder, server.shares.single().mount)
        assertEquals(b.folder, bob.restart().second.folder)
        join(carol, a)
        bob.groups.refresh(b)
        assertTogether(a, b)
        assertEquals(2, server.moves) // once each
    }

    @Test fun aFolderTheServerWillNotMoveStaysAndWorks() {
        server.movesRefused = true
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        assertEquals(a.groupId, b.folder)
        server.movesRefused = false
        val (phone, s) = bob.restart() // asked again at the next start
        phone.groups.refresh(s)
        assertEquals("Pond/${a.groupId}", s.folder)
        assertTogether(a, s)
    }

    @Test fun aFolderMovedMeanwhileIsFoundAgain() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        for (place in listOf("Private/${a.groupId}", "Pond/${a.groupId}")) {
            server.shares.single().mount = place
            bob.groups.refresh(b)
            assertEquals(place, b.folder)
        }
        // A share of the same name that is not the invitation this phone answered is no substitute.
        server.shares.clear()
        server.cloud("carol").share("Pond/${a.groupId}", "bob", "pondtest://join#g=${a.groupId}&s=${"A".repeat(22)}")
        assertThrows(GroupGone::class.java) { bob.groups.refresh(b) }
    }

    @Test fun aMemberInvitedAgainStaysInTheGroup() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        alice.groups.invite(a, "bob") // the former share is replaced: the new one is at the top again
        assertEquals(a.groupId, server.shares.single().mount)
        val (phone, s) = bob.restart()
        repeat(2) { phone.groups.refresh(s) }
        assertEquals("Pond/${a.groupId}", s.folder)
        assertTogether(a, s)
    }

    @Test fun onlyAReceivedShareIsMoved() {
        val a = alice.groups.create("Family", "alice")
        server.movesRefused = true
        val b = join(bob, a)
        server.movesRefused = false
        val share = server.shares.single()
        server.shares.clear() // whatever has that name now is not a share
        val (phone, s) = bob.restart()
        assertThrows(GroupGone::class.java) { phone.groups.refresh(s) }
        assertEquals(0, server.moves)
        server.shares.add(share)
        phone.groups.refresh(s)
        assertEquals("Pond/${a.groupId}", s.folder)
    }

    @Test fun leavingGivesTheShareBackAndDeletesNothingElse() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val before = server.files.keys.toSet()
        bob.groups.leave(b)
        assertTrue(server.shares.isEmpty())
        assertEquals(before, server.files.keys - departures().toSet())
        alice.groups.refresh(a) // the share is already gone: no error
        assertEquals(listOf("alice"), a.members.map { it.account })
        alice.groups.invite(a, "bob")
        assertEquals(1, bob.groups.invitations(emptySet(), setOf(b.request)).size)
    }

    @Test fun leavingKeepsTheShareForTheAccountsOtherPhone() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        b.members = b.members + Member("other", "Bob")
        bob.groups.leave(b)
        assertEquals(1, server.shares.size)
    }

    @Test fun aChangedSafetyNumberIsTold() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        assertTrue(a.verified.isEmpty() && a.changed.isEmpty())
        alice.groups.confirm(a, alice.groups.safetyNumbers(a))
        join(carol, a)
        val restored = alice.restart().second
        assertEquals(setOf(b.memberId), restored.verified) // neither oneself nor who came later
        assertTrue(restored.changed.isEmpty())
        restored.numbers = restored.numbers + (b.memberId to "00000")
        assertEquals(setOf(b.memberId), restored.changed)
        assertTrue(restored.verified.isEmpty())
    }

    @Test fun theAppsOwnMessagesNameTheirSender() {
        val a = alice.groups.create("Family", "alice")
        assertTrue("alice:${a.folder}/pos" in server.folders)
        val b = join(bob, a)
        val sent = bob.groups.messages(b).encryptApplicationMessage("here".toByteArray())
        val read = alice.groups.messages(a).decryptWithSender(sent)
        assertEquals("here", String(read.content))
        assertEquals(b.memberId, read.senderId)
        val old = bob.groups.messages(b)
        bob.groups.leave(b)
        assertThrows(IllegalStateException::class.java) { old.encryptApplicationMessage(ByteArray(1)) }
    }

    @Test fun aServiceMayWriteWhileTheGroupChanges() {
        val a = alice.groups.create("Family", "alice")
        val b = join(bob, a)
        val messages = alice.groups.messages(a)
        val sent = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        var failure: Throwable? = null
        val service = thread {
            try { repeat(40) { sent.add(messages.encryptApplicationMessage("$it".toByteArray())) } } catch (e: Throwable) { failure = e }
        }
        val c = join(carol, a)
        alice.groups.remove(a, c.memberId)
        service.join()
        assertEquals(null, failure)
        // Each message has its own key: a state saved too late would have used one twice.
        bob.groups.refresh(b)
        val read = sent.map { String(bob.groups.messages(b).decryptWithSender(it).content) }
        assertEquals((0 until 40).map { "$it" }, read)
        assertTogether(a, b)
        assertEquals(a.epoch, alice.restart().second.epoch)
    }

    @Test fun groupsOfBeta6GoOn() {
        val (old, states) = Server.beta6()
        fun phone(name: String) = Phone(old, name) { 2_000_000L + t++ } to GroupState.fromJson(states.getJSONObject(name))
        val (alice, a) = phone("alice")
        val (bob, b) = phone("bob")
        val (carol, c) = phone("carol")
        assertEquals("Family", b.name)
        assertEquals(listOf("alice", "bob"), a.members.map { it.account })
        alice.groups.refresh(a)
        bob.groups.refresh(b)
        carol.groups.refresh(c)
        assertFalse(c.joined)
        assertEquals(listOf("carol"), alice.groups.approve(a))
        bob.groups.refresh(b)
        carol.groups.refresh(c)
        assertTogether(a, b, c)
        alice.groups.remove(a, b.memberId)
        carol.groups.refresh(c)
        assertTogether(a, c)
        assertThrows(GroupGone::class.java) { bob.groups.refresh(b) }
    }

    @Test fun extraSignInSitesAreOnlyTheOnesAdded() {
        assertFalse(LoginFlow.isAllowedLoginHost("sso.example.org", "murena.io"))
        assertTrue(LoginFlow.isAllowedLoginHost("sso.example.org", "murena.io", listOf("sso.example.org")))
        assertTrue(LoginFlow.isAllowedLoginHost("a.example.org", "murena.io", listOf(".example.org")))
        assertFalse(LoginFlow.isAllowedLoginHost("badexample.org", "murena.io", listOf(".example.org", "sso.example.org")))
    }
}
