package io.github.vipemee.pond.ui

import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.vipemee.pond.GroupState
import io.github.vipemee.pond.GroupColors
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

    /** Syncs and looks for invitations, which do not wait for the sync: it may be long. [done] once both ended. */
    private fun refresh(done: () -> Unit = {}) {
        if (pond.account == null) return done()
        var left = 2
        fun ended() {
            if (--left == 0) done()
        }
        pond.run({ invitations() }, soon = true) { r ->
            if (pond.account != null) {
                r.onSuccess {
                    invitations = it
                    checked = true
                }.onFailure { failed(it) }
                render()
            }
            ended()
        }
        pond.sync { error ->
            error?.let { toast(getString(R.string.pond_sync_failed, reason(it))) }
            ended()
        }
    }

    /** One server operation with its result; the other buttons only say so while it runs. [soon]: see [Pond.run]. */
    private fun <T> run(work: Pond.Session.() -> T, soon: Boolean = false, done: (T) -> Unit = {}) {
        toast(getString(R.string.pond_working))
        if (busy) return
        busy = true
        pond.run(work, soon) { r ->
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
        val waiting = invitations.filter { i -> pond.views.none { it.id == i.groupId } }
        if (waiting.isNotEmpty()) {
            page.heading(getString(R.string.pond_invitations))
            for (i in waiting) {
                val join = button(getString(R.string.pond_join)) {
                    run({ join(i) }, soon = true) { invitations = invitations - i }
                }
                page.add(card(getString(R.string.pond_invitation_from, i.inviter), end = join))
            }
        }
        if (checked && waiting.isEmpty()) page.note(getString(R.string.pond_no_invitation))
        for (g in pond.views) group(g)
        page.button(getString(R.string.pond_create_group)) {
            ask(getString(R.string.pond_create_group), getString(R.string.pond_group_name)) { name ->
                if (name.isNotBlank()) run({ create(name) }, soon = true)
            }
        }
        page.button(getString(R.string.pond_sync_now), outlined = true) { refresh() }
    }

    private fun group(g: GroupView) {
        page.heading(g.name.ifEmpty { getString(R.string.pond_joining) })
        if (!g.joined) {
            page.note(getString(R.string.pond_joining_explain))
            page.button(getString(R.string.pond_cancel), outlined = true) { run({ leave(g.id) }) }
            return
        }
        if (pond.host.groupColors) {
            page.add(card(getString(R.string.pond_group_color), groupColorName(g.color), start = groupMark(g.color)) { chooseColor(g) })
        }
        g.members.filter { it.id in g.changed }.forEach {
            page.add(label(getString(R.string.pond_number_changed, it.account)).apply { setTextColor(color(R.color.hm_error)) })
        }
        val own = g.members.firstOrNull { it.id == g.memberId }?.account
        g.members.forEachIndexed { index, m ->
            val tags = listOfNotNull(
                getString(R.string.pond_you).takeIf { m.id == g.memberId },
                getString(R.string.pond_creator).takeIf { index == 0 },
                getString(R.string.pond_admin).takeIf { m.id in g.admins },
                getString(R.string.pond_verified).takeIf { m.id in g.verified },
                getString(R.string.pond_left).takeIf { m.id in g.left },
            ).joinToString(", ")
            val exclude = if (!g.mayExclude(m.id)) null else button(getString(R.string.pond_exclude), outlined = true) {
                val warning = getString(R.string.pond_exclude_text, m.account) + if (m.account == own) "\n\n" + getString(R.string.pond_exclude_own) else ""
                confirm(warning, getString(R.string.pond_exclude)) { run({ exclude(g.id, m.id) }) }
            }
            page.add(card(m.account, tags, animal(index), exclude))
            if (g.isCreator && m.id != g.memberId && m.id !in g.left) {
                val admin = m.id !in g.admins
                val does = getString(if (admin) R.string.pond_make_admin else R.string.pond_remove_admin)
                page.button(does, outlined = true) {
                    val text = getString(if (admin) R.string.pond_make_admin_text else R.string.pond_remove_admin_text, m.account)
                    confirm(text, does) { run({ setAdmin(g.id, m.id, admin) }) }
                }
            }
        }
        for (account in g.invited) {
            val mine = account == pond.account?.login
            pending(g, account, if (mine) getString(R.string.pond_invited_own, appName) else getString(R.string.pond_invited_waiting))
        }
        for ((typed, refused) in g.asked) {
            pending(
                g, typed,
                when (refused) {
                    "" -> getString(R.string.pond_invite_sending)
                    GroupState.UNKNOWN -> getString(R.string.pond_unknown_account)
                    else -> getString(R.string.pond_invite_failed, refused)
                },
            )
        }
        if (g.unsent) page.note(getString(R.string.pond_unsent))
        pond.host.groupRows(this, g).forEach { page.add(it) }
        if (g.manages) {
            page.button(getString(R.string.pond_invite)) {
                ask(getString(R.string.pond_invite), getString(R.string.pond_invite_account), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) { who ->
                    pond.invite(g.id, who) { r -> r.onFailure { failed(it) } } // the group's card tells the rest
                }
            }
        }
        if (g.manages) {
            page.button(getString(R.string.pond_rename_group), outlined = true) {
                ask(getString(R.string.pond_rename_group), getString(R.string.pond_group_name), g.name) { name ->
                    if (name.isNotBlank() && name.trim() != g.name) run({ rename(g.id, name) }, soon = true)
                }
            }
        }
        page.button(getString(R.string.pond_verify), outlined = true) { verify(g) }
        val leave = getString(if (g.isCreator) R.string.pond_delete_group else R.string.pond_leave_group)
        page.button(leave, outlined = true) {
            confirm(getString(if (g.isCreator) R.string.pond_leave_text else R.string.pond_leave_member_text), leave) { run({ leave(g.id) }) }
        }
    }

    /** Someone invited, who is not a member yet. */
    private fun pending(g: GroupView, account: String, says: String) =
        page.add(card(account, says, end = button(getString(R.string.pond_cancel), outlined = true) { run({ uninvite(g.id, account) }, soon = true) }))

    /** Every colour, with the other groups that have it. */
    private fun chooseColor(g: GroupView) {
        val rows = object : ArrayAdapter<Int>(this, 0, GroupColors.ALL.toList()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val others = pond.views.filter { it.id != g.id && it.color == position }.map { it.name }.filter { it.isNotEmpty() }
                val text = (listOf(groupColorName(position)) + others).joinToString(" · ")
                return LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(24), 0, dp(24), 0)
                    addView(groupMark(position), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
                    addView(label(text).apply { if (position == g.color) setTypeface(typeface, Typeface.BOLD) })
                }
            }
        }
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.pond_group_color_of, g.name))
            .setAdapter(rows) { _, color -> pond.setColor(g.id, color) }
            .setNegativeButton(R.string.pond_cancel, null).show()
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
