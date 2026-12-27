package io.github.vipemee.pond

import java.io.IOException

/**
 * The part of a Nextcloud account an app may use. Paths are relative to the account's files
 * ("FrogTick/<groupId>/config.bin", or "<mount>/config.bin" for a folder shared by someone else).
 */
interface Cloud {
    /**
     * The id of this account on the server, which can differ from the name it signs in with (an e-mail
     * address). Asked once. Null when the server does not tell: the name is then the best guess.
     */
    fun userId(): String? = null

    /** What [userId] found so far, without asking; or what it found an earlier time, given back. */
    var knownUserId: String?
        get() = null
        set(_) {}

    /**
     * Throws unless the account's files can be seen. [list] answers "nothing" for a folder that does not exist,
     * but also when the server does not know the account under that name: that must not pass for a deleted group.
     */
    fun checkAccount() {}

    /** Direct children of [path]; empty when it does not exist. */
    fun list(path: String): List<Entry>
    /** Throws [NotFound]. */
    fun get(path: String): ByteArray
    fun put(path: String, data: ByteArray)
    /** No error when it already exists. */
    fun mkdir(path: String)
    /** Recursive; no error when absent. */
    fun delete(path: String)
    /**
     * The account id matching [typed] exactly (id, e-mail or full display name), or null. Nothing
     * approximate: "bob" must never resolve to "bobby".
     */
    fun resolve(typed: String): String?
    /** Shares one of the app's own folders with exactly that account. Returns the share id. */
    fun share(path: String, account: String, note: String): Long
    fun unshare(shareId: Long)
    /** Folders of this app shared with this account by others. Other shares are never returned. */
    fun received(): List<Received>

    class Entry(val name: String, val tag: String, val isFolder: Boolean)

    /** [path] is the owner's path, [mount] where it appears here, [owner] as reported by the server. */
    class Received(val path: String, val mount: String, val owner: String, val note: String)

    class NotFound(message: String) : IOException(message)
    class Denied(message: String) : IOException(message)
    /** [detail] is the server's own sentence: for the user, never for a log (it may name an account). */
    class Refused(message: String, val detail: String) : IOException(message)
}

/**
 * Folder confinement. A Nextcloud app password opens the whole account and cannot be limited to a
 * folder, so the app limits itself: only its own root folder, and the exact mount paths recorded for
 * the groups it joined (HopMap's earlier guard accepted any 32-hex folder name).
 */
class Confinement(private val root: String, private val mounts: () -> Collection<String>) {
    init {
        require(root.isNotEmpty() && '/' !in root)
    }

    private fun segments(path: String): List<String> {
        val segs = path.trim('/').split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." || '\\' in it || it.any { c -> c.code < 32 } }) refuse(path)
        return segs
    }

    private fun refuse(path: String): Nothing = throw SecurityException("refused: outside the app's folders ($path)")

    fun check(path: String) {
        val segs = segments(path)
        if (segs.first() == root) return
        val inMount = mounts().any { m ->
            val ms = m.trim('/').split('/')
            ms.all { it.isNotEmpty() } && segs.size >= ms.size && segs.subList(0, ms.size) == ms
        }
        if (!inMount) refuse(path)
    }

    /** Only folders below the app's own root can be shared, never the root itself. */
    fun checkShare(path: String) {
        val segs = segments(path)
        if (segs.size < 2 || segs.first() != root) refuse(path)
    }

    /**
     * True for a received share that may be a group folder: its name is 32 hex digits. The server
     * gives the path as the recipient sees it ("/<group id>", or below their share folder), never the
     * owner's "<root>/<group id>". The note of the share then has to name this app and that folder.
     */
    fun isGroupFolder(path: String): Boolean = groupIdOf(path) != null

    companion object {
        private val GROUP_FOLDER = Regex("([0-9a-f]{32})( \\(\\d+\\))?")

        /** The group id a folder is named after; the server adds " (2)" when that name was taken. */
        fun groupIdOf(path: String): String? =
            GROUP_FOLDER.matchEntire(path.trimEnd('/').substringAfterLast('/'))?.groupValues?.get(1)
    }
}
