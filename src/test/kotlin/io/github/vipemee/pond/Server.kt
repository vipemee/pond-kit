package io.github.vipemee.pond

import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/** A Nextcloud in memory: each account has files; a user share mounts an owner's folder. */
class Server {
    val files = LinkedHashMap<String, ByteArray>() // "owner:path"
    val folders = HashSet<String>()
    val tags = HashMap<String, Int>()
    var version = 0
    class Share(val id: Long, val owner: String, val path: String, val with: String, val note: String, val by: String = owner) {
        var canShare = false
        /** Where the recipient has it: at the top of their files, until they move it. */
        var mount = path.substringAfterLast('/')
    }
    val shares = ArrayList<Share>()

    /** How many more changes get through before the network fails. */
    var writesLeft = Int.MAX_VALUE
    var movesRefused = false
    /** Taking back the share of someone also takes back what they shared in turn. */
    var resharesGoToo = false
    /** The next [Cloud.putIf] is done, but its answer does not arrive. */
    var answerLost = false
    var moves = 0
    /** Every file downloaded. */
    val reads = ArrayList<String>()

    private fun write() {
        if (writesLeft-- <= 0) throw IOException("offline")
    }

    @Synchronized fun <T> locked(work: () -> T): T = work()

    fun cloud(user: String) = object : Cloud {
        /** Resolves a path of [user] to "owner:path", following a mount; null when not shared (any more). */
        fun real(path: String): String {
            val share = shares.firstOrNull { it.with == user && (path == it.mount || path.startsWith(it.mount + "/")) }
                ?: return if (path.substringBefore('/') == "Pond") "$user:$path" else "nobody:$path"
            return "${share.owner}:${share.path}${path.removePrefix(share.mount)}"
        }

        override fun list(path: String): List<Cloud.Entry> = locked {
            val dir = real(path) + "/"
            val names = (files.keys + folders).filter { it.startsWith(dir) }.map { it.removePrefix(dir).substringBefore('/') }
            names.distinct().map { Cloud.Entry(it, (tags[dir + it] ?: 0).toString(), dir + it in folders) }
        }
        override fun get(path: String) = locked {
            reads.add(path)
            files[real(path)] ?: throw Cloud.NotFound(path)
        }
        override fun put(path: String, data: ByteArray) = locked {
            write()
            val p = real(path)
            if (p.startsWith("nobody:")) throw Cloud.Denied(path)
            files[p] = data
            tags[p] = ++version
        }
        override fun putIf(path: String, data: ByteArray, tag: String?): String = locked {
            val p = real(path)
            if (writesLeft > 0 && (if (tag == null) p in files else tags[p]?.toString() != tag)) throw Cloud.Changed()
            put(path, data)
            if (answerLost) {
                answerLost = false
                throw IOException("no answer")
            }
            version.toString()
        }
        /** Only a received folder, as a whole. */
        override fun move(from: String, to: String) = locked {
            write()
            if (movesRefused) throw Cloud.Denied(from)
            val share = shares.firstOrNull { it.with == user && it.mount == from } ?: throw Cloud.NotFound(from)
            if ("$user:$to" in folders || shares.any { it.with == user && it.mount == to }) throw Cloud.Changed()
            share.mount = to
            moves++
            Unit
        }
        override fun mkdir(path: String) = locked {
            write()
            folders.add(real(path))
            Unit
        }
        override fun delete(path: String) = locked {
            write()
            val p = real(path)
            files.keys.removeAll { it == p || it.startsWith("$p/") }
            folders.removeAll { it == p || it.startsWith("$p/") }
            Unit
        }
        /** As Nextcloud, does not propose the account itself. */
        override fun resolve(typed: String) = typed.trim().lowercase().takeIf { it.substringBefore('@') != user && it != "nobody" }
        override fun share(path: String, account: String, note: String): Long = locked {
            write()
            val id = (++version).toLong()
            val (owner, own) = real(path).split(':', limit = 2)
            if (owner != user && shares.none { it.with == user && it.owner == owner && it.path == own && it.canShare }) throw Cloud.Denied(path)
            if (shares.any { it.owner == owner && it.path == own && it.with == account }) throw Cloud.Refused("share", "already shared")
            shares.add(Share(id, owner, own, account, note, user))
            id
        }
        override fun given(path: String) = locked {
            shares.filter { it.owner == user && it.path == path }.map { Cloud.Given(it.id, it.with, it.canShare) }
        }
        override fun allowSharing(shareId: Long, allowed: Boolean) = locked {
            write()
            shares.single { it.id == shareId && it.owner == user }.canShare = allowed
        }
        override fun unshare(shareId: Long) = locked {
            write()
            val share = shares.firstOrNull { it.id == shareId } ?: return@locked
            if (user !in listOf(share.by, share.owner, share.with)) throw Cloud.Denied("share")
            shares.remove(share)
            // Some versions of the server do this.
            if (resharesGoToo) shares.removeAll { it.by == share.with && it.owner == share.owner && it.path == share.path }
            Unit
        }
        override fun received() = locked {
            shares.filter { it.with == user }
                // As Nextcloud does: the recipient is told where the folder sits in their own files.
                .map { Cloud.Received("/${it.mount}", it.mount, it.by, it.note, it.id, it.owner) }
        }
    }

    companion object {
        /** Written by the code of FrogTick 0.1.0-beta6: this server, and the states of alice (creator), bob (member) and carol (waiting). */
        fun beta6() = stored("/beta6.json")

        /** Written by pond-kit 0.2.0: this server, and `groups.bin` of alice (creator) and bob (member). Carol was invited. */
        fun v020() = stored("/v020.json")

        private fun stored(name: String): Pair<Server, JSONObject> {
            val o = JSONObject(Server::class.java.getResource(name)!!.readText())
            val s = Server()
            o.getJSONObject("files").let { f -> f.keys().forEach { s.files[it] = Base64.getDecoder().decode(f.getString(it)) } }
            o.getJSONObject("tags").let { t -> t.keys().forEach { s.tags[it] = t.getInt(it) } }
            o.getJSONArray("folders").let { f -> (0 until f.length()).forEach { s.folders.add(f.getString(it)) } }
            o.getJSONArray("shares").let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.forEach {
                    s.shares.add(Share(it.getLong("id"), it.getString("owner"), it.getString("path"), it.getString("with"), it.getString("note")))
                }
            }
            s.version = o.getInt("version")
            return s to o
        }
    }
}
