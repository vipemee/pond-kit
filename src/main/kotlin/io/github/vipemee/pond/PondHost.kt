package io.github.vipemee.pond

import android.app.Activity
import android.content.Context
import android.view.View

/** What each app gives the library, and what it wants to be told. Values are read at each use: they may be user settings. */
abstract class PondHost {
    /** The app's folder in the account; also shown to the user. */
    abstract val rootFolder: String
    /** Of the invitations: `<scheme>://join#...`. */
    abstract val linkScheme: String
    abstract val userAgent: String
    abstract val storage: PondStorage

    abstract val httpTimeoutMs: Long
    abstract val loginPollMs: Long
    abstract val loginAttempts: Int
    /** Sites the sign-in window may show besides the server's own domain (see [LoginFlow.isAllowedLoginHost]). */
    open val loginExtraHosts: Collection<String> get() = emptyList()

    /**
     * Folders of the account the app uses besides [rootFolder], such as a folder of notes. The app password
     * opens the whole account: this list is the app's own limit, so it stays exact. Read at each request.
     */
    open val otherFolders: List<Confinement.Folder> get() = emptyList()

    /** The app's own folders in each new group. */
    open val groupFolders: List<String> get() = emptyList()
    /** The app's own files about a member, as paths in the group folder: deleted when that member is excluded or leaves. */
    open fun memberFiles(memberId: String): List<String> = emptyList()

    /** Never receives names, keys or contents. Tag "state": said again at each sync, worth keeping only when it changes. */
    open fun log(tag: String, message: String) {}
    open fun failed(where: String, e: Throwable) = log(where, "${e.javaClass.simpleName}: ${e.message}")

    /** Replaced in tests. */
    open fun connect(account: LoginFlow.Account, guard: Confinement): Cloud =
        MurenaCloud(account.server, account.login, account.appPassword, guard, { httpTimeoutMs }, userAgent)

    /** For the checks of [Pond.check] while the app is closed; without it there are none. */
    open val context: Context? get() = null
    /** While someone is expected in a group: the time between two checks at first, with a screen open and with the app closed. */
    open val joinCheckScreenMs: Long get() = 10_000L
    open val joinCheckClosedMs: Long get() = 60_000L

    // From here on, called on the main thread unless said otherwise.

    open fun signedIn() {}
    /** The account is no longer usable; [groups] are paused: what the app keeps for them will serve again (see [Pond.keeps]). */
    open fun signedOut(groups: List<GroupView>) {}
    /** In the background, just before the app password is revoked: the last possible use of [account]. */
    open fun beforeRevoke(account: LoginFlow.Account) {}
    /** This phone's request was accepted. */
    open fun joined(group: GroupView) {}
    /** Someone else came in, who can only read what is encrypted from now on. */
    open fun memberAdmitted(group: GroupView) {}
    /** [left]: the user left or deleted it. Else its creator deleted it, or this phone was excluded. */
    open fun groupGone(group: GroupView, left: Boolean) {}

    /** What the app adds to each round of [Pond.sync]. */
    open fun syncWork(): SyncWork? = null
    /** A whole sync, wanted by the library when someone came in: more than [Pond.sync] for an app that has more to do. */
    open fun syncAll(pond: Pond, done: () -> Unit) = pond.sync { done() }
    /** The app has files of its own to sync ([SyncWork.own]), so there is something to do without a group too. */
    open val syncsWithoutGroup: Boolean get() = false
    /** In the user's words, for the screens; null to show the error's own. */
    open fun explain(e: Throwable): String? = null
    /** Each group shows its colour on the Account and groups screen, where it can be changed ([GroupView.color]). */
    open val groupColors: Boolean get() = false
    /** The app's own rows in a group's card on the Account and groups screen. */
    open fun groupRows(activity: Activity, group: GroupView): List<View> = emptyList()
}

/** The app's part of one round: made when the round starts, on the main thread. */
interface SyncWork {
    /** In the background, for each joined group once it is up to date. A failure is reported and does not stop the other groups. */
    fun exchange(session: Pond.Session, group: GroupState)
    /** In the background after the groups, also when there is none: files that belong to the account alone. A failure is reported. */
    fun own(session: Pond.Session) {}
    /** Then on the main thread, unless signed out meanwhile. */
    fun merge() {}
    /** Last, in the background: [Pond.setData] for what was read, now that it is merged. */
    fun remember(session: Pond.Session) {}
}

/** What the screens show of a group. */
class GroupView(
    val id: String,
    val name: String,
    /** Where it is in the account's files. */
    val folder: String,
    val joined: Boolean,
    val isCreator: Boolean,
    /** This phone's own. */
    val memberId: String,
    /** The creator comes first. */
    val members: List<Member>,
    /** Accounts invited that have not accepted yet. */
    val invited: List<String>,
    /** Member ids whose safety number the user confirmed, and those whose number changed since. */
    val verified: Set<String>,
    val changed: Set<String>,
    /** A change of the members or of the name still has to be sent. */
    val unsent: Boolean,
    /** Member ids of those who said they left; they stay in [members] until the phone of the creator or an admin has seen it. */
    val left: Set<String> = emptySet(),
    /** Invitations not sent yet: see [GroupState.asked]. */
    val asked: Map<String, String> = emptyMap(),
    /** One of [GroupColors], on this phone only: the other members may see another one. */
    val color: Int = 0,
    /** Member ids of the admins the creator named. */
    val admins: Set<String> = emptySet(),
    /** This phone invites, excludes and renames: the creator's, or an admin's. */
    val manages: Boolean = isCreator,
) {
    /** See [GroupState.mayExclude]. */
    fun mayExclude(id: String) = id != memberId && id != members.firstOrNull()?.id && (isCreator || manages && id !in admins)
}

/** Implemented by the Application of each app. */
interface PondOwner {
    val pond: Pond
}

val Context.pond: Pond get() = (applicationContext as PondOwner).pond
