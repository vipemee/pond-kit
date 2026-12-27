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
    class Share(val id: Long, val owner: String, val path: String, val with: String, val note: String)
    val shares = ArrayList<Share>()

    /** How many more changes get through before the network fails. */
    var writesLeft = Int.MAX_VALUE
    /** Every file downloaded. */
    val reads = ArrayList<String>()

    private fun write() {
        if (writesLeft-- <= 0) throw IOException("offline")
    }

    @Synchronized fun <T> locked(work: () -> T): T = work()

    fun cloud(user: String) = object : Cloud {
        /** Resolves a path of [user] to "owner:path", following a mount; null when not shared (any more). */
        fun real(path: String): String {
            val first = path.substringBefore('/')
            if (first == "Pond") return "$user:$path"
            val share = shares.firstOrNull { it.with == user && it.path.substringAfterLast('/') == first }
                ?: return "nobody:$path"
            return "${share.owner}:${share.path}${path.removePrefix(first)}"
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
            shares.add(Share(id, user, path, account, note))
            id
        }
        override fun unshare(shareId: Long) = locked {
            write()
            shares.removeAll { it.id == shareId }
            Unit
        }
        override fun received() = locked {
            shares.filter { it.with == user }
                // As Nextcloud does: the recipient is told where the folder sits in their own files.
                .map { it to it.path.substringAfterLast('/') }
                .map { (share, name) -> Cloud.Received("/$name", name, share.owner, share.note) }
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
