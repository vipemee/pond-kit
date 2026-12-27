package io.github.vipemee.pond

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Nextcloud in memory: each account has files; a user share mounts an owner's folder. */
private class Server {
    val files = LinkedHashMap<String, ByteArray>() // "owner:path"
    val folders = HashSet<String>()
    val tags = HashMap<String, Int>()
    var version = 0
    class Share(val id: Long, val owner: String, val path: String, val with: String, val note: String)
    val shares = ArrayList<Share>()

    fun cloud(user: String) = object : Cloud {
        /** Resolves a path of [user] to "owner:path", following a mount; null when not shared (any more). */
        fun real(path: String): String {
            val first = path.substringBefore('/')
            if (first == "Pond") return "$user:$path"
            val share = shares.firstOrNull { it.with == user && it.path.substringAfterLast('/') == first }
                ?: return "nobody:$path"
            return "${share.owner}:${share.path}${path.removePrefix(first)}"
        }

        override fun list(path: String): List<Cloud.Entry> {
            val dir = real(path) + "/"
            val names = (files.keys + folders).filter { it.startsWith(dir) }.map { it.removePrefix(dir).substringBefore('/') }
            return names.distinct().map { Cloud.Entry(it, (tags[dir + it] ?: 0).toString(), dir + it in folders) }
        }
        override fun get(path: String) = files[real(path)] ?: throw Cloud.NotFound(path)
        override fun put(path: String, data: ByteArray) {
            val p = real(path)
            if (p.startsWith("nobody:")) throw Cloud.Denied(path)
            files[p] = data
            tags[p] = ++version
        }
        override fun mkdir(path: String) { folders.add(real(path)) }
        override fun delete(path: String) {
            val p = real(path)
            files.keys.removeAll { it == p || it.startsWith("$p/") }
            folders.removeAll { it == p || it.startsWith("$p/") }
        }
        override fun resolve(typed: String) = typed.trim().lowercase()
        override fun share(path: String, account: String, note: String): Long {
            val id = (++version).toLong()
            shares.add(Share(id, user, path, account, note))
            return id
        }
        override fun unshare(shareId: Long) { shares.removeAll { it.id == shareId } }
        override fun received() = shares.filter { it.with == user }
            // As Nextcloud does: the recipient is told where the folder sits in their own files.
            .map { it to it.path.substringAfterLast('/') }
            .map { (share, name) -> Cloud.Received("/$name", name, share.owner, share.note) }
    }
}

private class Phone(server: Server, val account: String, clock: () -> Long) {
    var saved: String = ""
    val groups = Groups(server.cloud(account), "Pond", "pondtest", { saved = it.toJson().toString() }, clock)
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
        val again = Phone(server, "bob") { t++ }
        val restored = GroupState.fromJson(org.json.JSONObject(bob.saved))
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
        guard.checkShare("FrogTick/g")
        for (bad in listOf("FrogTick", "Documents/x", "0123456789abcdef0123456789abcdef")) {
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
}
