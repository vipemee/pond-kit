package io.github.vipemee.pond.ui

import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.vipemee.pond.GroupView
import io.github.vipemee.pond.Invitation
import io.github.vipemee.pond.Pond
import io.github.vipemee.pond.R
import io.github.vipemee.pond.UnknownAccount
import io.github.vipemee.pond.pond

/**
 * "Account and groups", the same in every app: the account (sign in and out), then the groups, invitations and
 * members. An app words the account's sentences with strings of the same name, and adds its own rows to a
 * group's card with [io.github.vipemee.pond.PondHost.groupRows].
 */
class GroupsActivity : AppCompatActivity() {
    private lateinit var page: Page
    private var invitations: List<Invitation> = emptyList()
    private var busy = false
    private var checked = false
    private val redraw: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = Page(this, getString(R.string.pond_groups), back = true)
        page.onPull = ::refresh
    }

    override fun onStart() {
        super.onStart()
        pond.listen(redraw)
        render()
        refresh()
    }

    override fun onStop() {
        pond.unlisten(redraw)
        super.onStop()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun failed(e: Throwable) =
        toast(if (e is UnknownAccount) getString(R.string.pond_unknown_account) else getString(R.string.pond_error, reason(e)))

    /** Syncs, then looks for invitations; [done] once both ended. */
    private fun refresh(done: () -> Unit = {}) {
        if (pond.account == null) return done()
        pond.sync { error ->
            error?.let { toast(getString(R.string.pond_sync_failed, reason(it))) }
            if (pond.account == null) return@sync done()
            pond.run({ invitations() }) { r ->
                r.onSuccess {
                    invitations = it
                    checked = true
                }.onFailure { failed(it) }
                render()
                done()
            }
        }
    }

    /** One server operation with its result; buttons are ignored while it runs. */
    private fun <T> run(work: Pond.Session.() -> T, done: (T) -> Unit = {}) {
        if (busy) return
        busy = true
        toast(getString(R.string.pond_working))
        pond.run(work) { r ->
            busy = false
            r.onSuccess(done).onFailure { failed(it) }
            refresh()
        }
    }

    private fun render() {
        page.clear()
        val account = pond.account
        page.heading(getString(R.string.pond_account))
        if (account == null) {
            page.note(getString(R.string.pond_sign_in_why) + "\n\n" + getString(R.string.pond_sign_in_password, appName, pond.host.rootFolder))
            page.button(getString(R.string.pond_sign_in)) { LoginActivity.ask(this) }
            return
        }
        page.note(getString(R.string.pond_signed_in_as, account.login))
        page.button(getString(R.string.pond_sign_out), outlined = true) {
            confirm(getString(R.string.pond_sign_out_text), getString(R.string.pond_sign_out)) {
                invitations = emptyList()
                checked = false
                val words = applicationContext
                pond.signOut { revoked -> if (!revoked) Toast.makeText(words, words.getString(R.string.pond_not_revoked), Toast.LENGTH_LONG).show() }
            }
        }
        page.heading(getString(R.string.pond_groups_heading))
        if (!pond.ready) page.note(getString(R.string.pond_identifying))
        if (invitations.isNotEmpty()) {
            page.heading(getString(R.string.pond_invitations))
            for (i in invitations) {
                val join = button(getString(R.string.pond_join)) {
                    run({ join(i) }) { invitations = invitations - i }
                }
                page.add(card(getString(R.string.pond_invitation_from, i.inviter), end = join))
            }
        }
        if (checked && invitations.isEmpty()) page.note(getString(R.string.pond_no_invitation))
        for (g in pond.views) group(g)
        page.button(getString(R.string.pond_create_group)) {
            ask(getString(R.string.pond_create_group), getString(R.string.pond_group_name)) { name ->
                if (name.isNotBlank()) run({ create(name) })
            }
        }
        page.button(getString(R.string.pond_sync_now), outlined = true) { refresh() }
    }

    private fun group(g: GroupView) {
        page.heading(g.name.ifEmpty { getString(R.string.pond_waiting_approval) })
        if (!g.joined) {
            page.note(getString(R.string.pond_waiting_approval))
            page.button(getString(R.string.pond_cancel), outlined = true) { run({ leave(g.id) }) }
            return
        }
        g.members.filter { it.id in g.changed }.forEach {
            page.add(label(getString(R.string.pond_number_changed, it.account)).apply { setTextColor(color(R.color.hm_error)) })
        }
        val own = g.members.firstOrNull { it.id == g.memberId }?.account
        g.members.forEachIndexed { index, m ->
            val tags = listOfNotNull(
                getString(R.string.pond_you).takeIf { m.id == g.memberId },
                getString(R.string.pond_creator).takeIf { index == 0 },
                getString(R.string.pond_verified).takeIf { m.id in g.verified },
                getString(R.string.pond_left).takeIf { m.id in g.left },
            ).joinToString(", ")
            val exclude = if (!g.isCreator || m.id == g.memberId) null else button(getString(R.string.pond_exclude), outlined = true) {
                val warning = getString(R.string.pond_exclude_text, m.account) + if (m.account == own) "\n\n" + getString(R.string.pond_exclude_own) else ""
                confirm(warning, getString(R.string.pond_exclude)) { run({ exclude(g.id, m.id) }) }
            }
            page.add(card(m.account, tags, animal(index), exclude))
        }
        g.invited.forEach { page.note(getString(R.string.pond_invited_waiting, it)) }
        if (g.unsent) page.note(getString(R.string.pond_unsent))
        pond.host.groupRows(this, g).forEach { page.add(it) }
        if (g.isCreator) {
            page.button(getString(R.string.pond_invite)) {
                ask(getString(R.string.pond_invite), getString(R.string.pond_invite_account), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) { who ->
                    if (who.isNotBlank()) run({ invite(g.id, who) }) { mine ->
                        toast(getString(if (mine) R.string.pond_invited_own else R.string.pond_invited, appName))
                    }
                }
            }
        }
        page.button(getString(R.string.pond_verify), outlined = true) { verify(g) }
        val leave = getString(if (g.isCreator) R.string.pond_delete_group else R.string.pond_leave_group)
        page.button(leave, outlined = true) {
            confirm(getString(if (g.isCreator) R.string.pond_leave_text else R.string.pond_leave_member_text), leave) { run({ leave(g.id) }) }
        }
    }

    private fun verify(g: GroupView) {
        run({ safetyNumbers(g.id) to checkCode(g.id) }) { (numbers, code) ->
            val lines = g.members.joinToString("\n\n") { "${it.account}\n${numbers[it.id] ?: "?"}" }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.pond_verify)
                .setMessage(getString(R.string.pond_verify_explain) + "\n\n" + getString(R.string.pond_check_code, code ?: "?") + "\n\n" + lines)
                .setPositiveButton(R.string.pond_numbers_match) { _, _ ->
                    // Only what was on screen: a member who came in meanwhile was not compared.
                    val shown = numbers.filterKeys { id -> g.members.any { it.id == id } }
                    run({ confirm(g.id, shown) })
                }
                .setNegativeButton(R.string.pond_close, null)
                .show()
        }
    }
}
