package io.github.vipemee.pond

/** The colours that tell the groups of a phone apart, by index; how they look is in the screens' part. */
object GroupColors {
    val ALL = 0 until 8

    /**
     * For a new group: the id gives the first choice, so that the members' phones mostly agree, then the next one
     * that no other group has. With more groups than colours, one of the least used.
     */
    fun pick(groupId: String, taken: List<Int>): Int {
        val first = Math.floorMod(groupId.hashCode(), ALL.count())
        return ALL.map { (first + it) % ALL.count() }.minByOrNull { c -> taken.count { it == c } }!!
    }
}
