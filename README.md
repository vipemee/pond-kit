# pond-kit

Code shared by the "Pond" apps (FrogTick, HopMap): the Murena account and the groups, with their
screens. AGPLv3.

- MLS encryption, safety numbers, authenticated join requests, a Nextcloud client confined to the
  app's folders (plus any other folder the app declares, read-only or not: `PondHost.otherFolders`),
  group management (`Groups`).
- Someone who accepts an invitation has nothing to wait for but the phone that invited them, which passes on the keys by itself:
  no approval. While someone is expected, both phones look for each other often, also with the app closed
  (`PondHost.context`, a platform job), then sync at once (`PondHost.syncAll`). The keys never pass through the server.
- The folder of a group is in the app's folder for every member: the server puts a received folder at the top of
  the account's files, the app moves it, and finds it again if it was moved by hand. Leaving a group gives the
  share back.
- Listings give the server's date of last change.
- `Pond`: the account and the groups of one app, kept encrypted, safe to use from the screens and a
  background service at once.
- Screens, in English and French: `ui.GroupsActivity`, the "Account and groups" screen of every app (the account
  with sign in and out, then the groups), and `ui.LoginActivity` (sign in, or create a Murena account in the same
  window).
- `ui.Page`, the frame of those screens, for the app's own: pulling it down syncs the groups (`onPull` to do
  something else).
- Files are asked under the account's id, which can differ from its sign-in name. The server is asked for it
  once; it is kept with the groups.
- Signing out pauses the groups, it does not leave them. **Their keys stay on the phone**, encrypted with a key
  of the Android Keystore, bound to the server and the account, and come back when the same account signs in
  again. Another account neither sees nor uses them. Only leaving or deleting a group gives it up (or removing
  the app and its data).

- The creator or an admin can rename a group, on the screen of every app (`Session.rename`). The name is in the group's encrypted
  config: the members get it at their next sync, whatever their version.
- The creator can name admins, as many as wanted (`Session.setAdmin`), who invite, rename the group and exclude the members
  who are not admins. Only the creator names admins and deletes the group. The list is in the MLS group context, and
  every member checks each change against it.
  - From the first admin on, a change of the members only counts once the server took it, so that two phones never split
    the group; it needs a network then.
  - The folder stays in the creator's account. An admin shares it in turn, which the server must allow. Someone an admin
    excludes gets no new key from that moment; if the creator had invited them, their access to the folder ends when the
    creator's phone syncs next.
  - An admin whose group folder was moved by hand out of the app's folder cannot invite.
  - **Every phone of the group needs 0.9.0 or later first.** An older one gets nothing new until it is updated, then
    catches up.
- Each group has a colour on this phone (`GroupView.color`, `groupMark`), given when it is made or joined and changed
  on the screen when the app sets `PondHost.groupColors`. It is never sent: another member may see another one.
- An app may also keep files of its own in the account, outside any group (`PondHost.syncsWithoutGroup`,
  `SyncWork.own`): `Cloud.checkOwn` refuses a folder that belongs to someone else or is shared, and `Cloud.putIf`
  never replaces a version that was not read. Only the folder of a group can be shared by the app.

## Use

```kotlin
class MyApp : Application(), PondOwner {
    override val pond by lazy { Pond(MyHost(this)) }
}

class MyHost(context: Context) : PondHost() {
    override val rootFolder = "MyApp"
    override val linkScheme = "myapp"
    override val userAgent = "MyApp/1.0 (Android)"
    override val storage = FileStorage(context, "myapp-files")
    override val httpTimeoutMs get() = 30_000L
    override val loginPollMs get() = 2_000L
    override val loginAttempts get() = 300
    // Optional: own folders and files, rows in a group's card, joined, memberAdmitted, groupGone, syncWork...
}

startActivity(Intent(context, GroupsActivity::class.java)) // label the menu entry R.string.pond_groups
context.pond.sync()
context.pond.messages(groupId)?.encryptApplicationMessage(data)
```

An app changes a sentence of the screens by defining the same `pond_...` string. One that already keeps its
account elsewhere overrides `loadAccount` and `saveAccount` of `FileStorage`.

Tests: `gradle testDebugUnitTest` (several phones against an in-memory server, and the screens).

Not checked against a real Murena server yet.
