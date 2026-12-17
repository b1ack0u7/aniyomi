package aniyomi.domain.sync.causal

/** Catalog maintenance cannot turn a projected personal field into a new automatic effect. */
class CatalogMutationPolicy private constructor(private val provider: ContentSyncProvider?) {
    private val generation = ContentSessions.providerGeneration

    val permitsLegacyPersonalInheritance: Boolean
        get() = provider == null && ContentSessions.provider == null && ContentSessions.providerGeneration == generation

    val permitsAutomaticDownloads: Boolean
        get() = permitsLegacyPersonalInheritance

    fun requireStableCatalog(removingItems: Boolean) {
        check(ContentSessions.provider === provider && ContentSessions.providerGeneration == generation) {
            "Catalog context changed"
        }
    }

    companion object {
        fun capture(): CatalogMutationPolicy = CatalogMutationPolicy(ContentSessions.provider)
    }
}
