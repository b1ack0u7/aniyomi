package aniyomi.domain.sync.causal

/** Local ownership is a deny proof, never an authority or an instruction to enroll a row. */
data class LocalMembershipSnapshot(
    val identity: SecondaryContentIdentity,
    val parentPreviouslyBound: Boolean,
    val boundCategoryIds: Set<Long>,
    val categoryIds: Set<Long>,
)

data class LocalMembershipParentBinding(val collectionId: String, val dataEpoch: String, val stableId: String)

/** Checked local-only persistence for a public secondary decision without an enrolled scope. */
fun interface SecondaryContentWriter {
    suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean)

    suspend fun validateMembershipParent(
        identity: SecondaryContentIdentity,
        expectedBinding: LocalMembershipParentBinding?,
        isCurrent: () -> Boolean,
    ): Unit = error("Local parent validation is unavailable")

    suspend fun observeMemberships(
        identity: SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ): LocalMembershipSnapshot = error("Local category ownership observation is unavailable")
}
