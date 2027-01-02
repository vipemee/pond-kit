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

    /** The same, refusing more than [maxBytes] with [TooLarge]: a wrong file must not fill the memory. */
    fun get(path: String, maxBytes: Int): ByteArray = get(path).also { if (it.size > maxBytes) throw TooLarge() }

    /**
     * Replaces the version [tag] (as [list] gives it) and no other; null: only if there is no such file yet.
     * Throws [Changed] otherwise. Returns the new tag, or null when the server does not tell.
     */
    fun putIf(path: String, data: ByteArray, tag: String?): String? = throw UnsupportedOperationException()

    /**
     * Throws [NotOwn] when [path] or a folder above it belongs to another account or is shared with anyone:
     * someone may have shared a folder named like the app's. What does not exist yet is fine.
     */
    fun checkOwn(path: String): Unit = throw UnsupportedOperationException()
    /**
     * Moves a file or folder of the app's own, never over something that is there: [Changed] then. [NotFound]
     * when [from] is gone, or the folder [to] should be in.
     */
    fun move(from: String, to: String): Unit = throw UnsupportedOperationException()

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
    /** Everyone one of the account's own group folders is shared with, also by those who received it. */
    fun given(path: String): List<Given> = throw UnsupportedOperationException()
    /** Whether the recipient of this share may share the folder with others in turn. */
    fun allowSharing(shareId: Long, allowed: Boolean): Unit = throw UnsupportedOperationException()
    /** Folders of this app shared with this account by others. Other shares are never returned. */
    fun received(): List<Received>

    /** [modified] is the server's date of last change, in milliseconds since 1970; 0 when it does not tell. */
    class Entry(val name: String, val tag: String, val isFolder: Boolean, val modified: Long = 0)

    /** [path] is the owner's path, [mount] where it appears here, [owner] who shared it, as reported by the server, [id] of the share; [holder] has the files. */
    class Received(val path: String, val mount: String, val owner: String, val note: String, val id: Long = 0, val holder: String = owner)

    /** A share of an own folder, [with] an account that may share it in turn or not. */
    class Given(val id: Long, val with: String, val canShare: Boolean)

    class NotFound(message: String) : IOException(message)
    class Denied(message: String) : IOException(message)
    class Changed : IOException("changed meanwhile")
    class TooLarge : IOException("file too large")
    class NotOwn : IOException("the folder is shared, or belongs to another account")
    /** [detail] is the server's own sentence: for the user, never for a log (it may name an account). */
    class Refused(message: String, val detail: String) : IOException(message)
}

/**
 * Folder confinement. A Nextcloud app password opens the whole account and cannot be limited to a
 * folder, so the app limits itself: only its own root folder, and the exact mount paths recorded for
 * the groups it joined (HopMap's earlier guard accepted any 32-hex folder name). An app may declare more
 * folders of its own ([extra]), each one read-only or not.
 */
class Confinement(
    private val root: String,
    private val mounts: () -> Collection<String>,
    /** Read at each check: it may be a user setting. */
    private val extra: () -> Collection<Folder>,
) {
    constructor(root: String, mounts: () -> Collection<String>) : this(root, mounts, { emptyList() })

    /** An own folder of the app besides its root: "Notes", or "Documents/Notes". */
    class Folder(val path: String, val writable: Boolean = false)

    init {
        require(root.isNotEmpty() && '/' !in root)
    }

    private fun segments(path: String): List<String> {
        val segs = path.trim('/').split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." || '\\' in it || it.any { c -> c.code < 32 } }) refuse(path)
        return segs
    }

    private fun refuse(path: String): Nothing = throw SecurityException("refused: outside the app's folders ($path)")

    /**
     * Throws unless [path] is the app's to reach, and to change when [write] is true. A folder declared
     * read-only is never changed, whatever else would allow it: nor is a folder that holds it.
     */
    fun check(path: String, write: Boolean = true) {
        val segs = segments(path)
        if (segs.first() == root) return
        val folders = extra().mapNotNull { f -> own(f.path)?.let { it to f.writable } }
        if (write && folders.any { (own, writable) -> !writable && (starts(segs, own) || starts(own, segs)) }) refuse(path)
        if (folders.any { (own, writable) -> starts(segs, own) && (!write || writable) }) return
        val inMount = mounts().any { m ->
            val ms = m.trim('/').split('/')
            ms.all { it.isNotEmpty() } && starts(segs, ms)
        }
        if (!inMount) refuse(path)
    }

    private fun starts(path: List<String>, prefix: List<String>) = path.size >= prefix.size && path.subList(0, prefix.size) == prefix

    /** The parts of an extra folder; null, which allows nothing, when it is not a plain folder beside the root. */
    private fun own(path: String): List<String>? =
        path.trim('/').split('/').takeIf { folderName(path) && !it.first().equals(root, ignoreCase = true) }

    /** Only a group's folder can be shared, own or received (then once it was moved there): never the root itself, nor anything else the app keeps in it. */
    fun checkShare(path: String) {
        val segs = segments(path)
        if (segs.size != 2 || segs.first() != root || groupIdOf(segs[1]) != segs[1]) refuse(path)
    }

    /**
     * True for a received share that may be a group folder: its name is 32 hex digits. The server
     * gives the path as the recipient sees it ("/<group id>", or below their share folder), never the
     * owner's "<root>/<group id>". The note of the share then has to name this app and that folder.
     */
    fun isGroupFolder(path: String): Boolean = groupIdOf(path) != null

    companion object {
        /** True when [path] can name a folder: no empty part, no "." or "..", no backslash or control character. */
        fun folderName(path: String): Boolean =
            path.trim('/').split('/').none { it.isEmpty() || it == "." || it == ".." || '\\' in it || it.any { c -> c.code < 32 } }

        private val GROUP_FOLDER = Regex("([0-9a-f]{32})( \\(\\d+\\))?")

        /** The group id a folder is named after; the server adds " (2)" when that name was taken. */
        fun groupIdOf(path: String): String? =
            GROUP_FOLDER.matchEntire(path.trimEnd('/').substringAfterLast('/'))?.groupValues?.get(1)
    }
}
