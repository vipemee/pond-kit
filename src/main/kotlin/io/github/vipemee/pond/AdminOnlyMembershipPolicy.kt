package io.github.vipemee.pond

import com.vitorpamplona.mls.group.GroupView
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.PendingProposal
import com.vitorpamplona.mls.messages.Proposal
import com.vitorpamplona.mls.tree.Extension
import com.vitorpamplona.mls.tree.LeafNode

/**
 * Strict MLS policy (work plan A1-8), replacing `MlsGroupPolicy.Permissive`.
 *
 * Permissive keeps the library defaults, which let ANY member propose or commit Add/Remove/ReInit.
 * Here only the group's creator and the admins they named manage membership. The creator is always leaf 0
 * (the group is created with them as its single member, and they are never removed: deleting the group is
 * how it ends). The admins are listed in an extension of the group context: it is part of what every member
 * agrees on at each epoch, and only the creator may change it. An admin may add members, and remove those who
 * are neither the creator nor an admin. Every member enforces it when processing the commit, so a malicious
 * member cannot add a device of their own, evict someone, name themselves an admin or swap the group's
 * parameters. Updates of one's own leaf (key rotation) stay allowed.
 */
object AdminOnlyMembershipPolicy : MlsGroupPolicy {

    const val ADMIN_LEAF = 0

    /** In the range RFC 9420 leaves to private use. Its content: the member ids, 16 bytes each. */
    const val ADMINS_EXTENSION = 0xF0AD
    private const val ID_BYTES = 16

    /** Members who joined with an earlier version do not advertise it. */
    override val knownExtensionTypes: Set<Int> get() = setOf(ADMINS_EXTENSION)

    /** Member ids of the admins; null when the creator never named any. */
    fun admins(extensions: List<Extension>): Set<String>? {
        val data = extensions.firstOrNull { it.extensionType == ADMINS_EXTENSION }?.extensionData ?: return null
        return data.toList().chunked(ID_BYTES).filter { it.size == ID_BYTES }
            .mapTo(LinkedHashSet()) { id -> id.joinToString("") { "%02x".format(it) } }
    }

    fun extension(admins: Set<String>): Extension {
        require(admins.all { it.length == 2 * ID_BYTES })
        return Extension(ADMINS_EXTENSION, admins.sorted().joinToString("").chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    }

    private fun isMembershipChange(p: Proposal): Boolean =
        p is Proposal.Add || p is Proposal.Remove || p is Proposal.ReInit || p is Proposal.GroupContextExtensions

    private fun isAdmin(group: GroupView, leaf: Int) =
        group.memberIdentityHex(leaf).let { it != null && it in admins(group.extensions).orEmpty() }

    private fun adminMay(group: GroupView, p: Proposal) =
        p is Proposal.Add || p is Proposal.Remove && p.removedLeafIndex != ADMIN_LEAF && !isAdmin(group, p.removedLeafIndex)

    /** The app always sends its changes as commits, never as a proposal for someone else to commit. */
    override fun authorizeProposal(group: GroupView, proposal: PendingProposal) {
        if (isMembershipChange(proposal.proposal) && proposal.senderLeafIndex != ADMIN_LEAF) {
            throw SecurityException("membership change proposed by a non-creator member (leaf ${proposal.senderLeafIndex}) refused")
        }
        super.authorizeProposal(group, proposal)
    }

    override fun authorizeCommit(group: GroupView, proposals: List<PendingProposal>, committerLeafIndex: Int) {
        if (committerLeafIndex != ADMIN_LEAF) {
            val admin = isAdmin(group, committerLeafIndex)
            if (proposals.any { isMembershipChange(it.proposal) && !(admin && adminMay(group, it.proposal)) }) {
                throw SecurityException("membership change committed by a non-admin member, or beyond an admin (leaf $committerLeafIndex) refused")
            }
        }
        super.authorizeCommit(group, proposals, committerLeafIndex)
    }

    /** Nobody comes in by themselves, nor in the place of a member. */
    override fun authorizeExternalCommit(group: GroupView, joiner: LeafNode, resynced: LeafNode?): Unit =
        throw SecurityException("external commit refused")
}
