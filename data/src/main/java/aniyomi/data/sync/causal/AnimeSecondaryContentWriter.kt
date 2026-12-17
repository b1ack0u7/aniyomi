package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalMembershipParentBinding
import aniyomi.domain.sync.causal.LocalMembershipSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler

class AnimeSecondaryContentWriter(private val handler: AnimeDatabaseHandler) : SecondaryContentWriter {
    override suspend fun validateMembershipParent(
        identity: SecondaryContentIdentity,
        expectedBinding: LocalMembershipParentBinding?,
        isCurrent: () -> Boolean,
    ) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category membership view has expired" }
            val parent = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
            require(parent.source_id == identity.sourceId && parent.remote_url == identity.url) {
                "Category membership parent identity changed"
            }
            val bindings = syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId)
            require(
                if (expectedBinding == null) {
                    bindings.isEmpty()
                } else {
                    bindings.any {
                        it.collectionId == expectedBinding.collectionId &&
                            it.dataEpoch == expectedBinding.dataEpoch &&
                            it.stableId == expectedBinding.stableId &&
                            it.sourceId == identity.sourceId &&
                            it.urlFingerprint == ItemKey("fingerprint", identity.url).urlHash
                    }
                },
            ) { "Category membership parent binding changed" }
            check(isCurrent()) { "Category membership view has expired" }
        }
    }

    override suspend fun observeMemberships(
        identity: SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ): LocalMembershipSnapshot = handler.await(inTransaction = true) {
        check(isCurrent()) { "Category membership view has expired" }
        require(identity.itemId == -1L)
        val parent = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
        require(parent.source_id == identity.sourceId && parent.remote_url == identity.url) {
            "Category membership parent identity changed"
        }
        val bound = syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId).isNotEmpty()
        val categories = categoryQueries.getCategories().executeAsList().map { it.id }.filter { it > 0 }.toSet()
        val owned = categories.filter {
            syncOrganizationQueries.getCategoryOwners(it).executeAsList().isNotEmpty()
        }.toSet()
        check(isCurrent()) { "Category membership view has expired" }
        LocalMembershipSnapshot(identity, bound, owned, categories)
    }

    override suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Secondary view has expired" }
            require(mutations.map { it.identity.editionId to it.identity.itemId }.distinct().size == mutations.size)
            mutations.forEach { mutation ->
                validateHistoryLibraryObservation(mutation)
                mutation.observedMemberships?.let { observed ->
                    require(
                        categoryQueries.getCategoriesByAnimeId(mutation.identity.editionId)
                            .executeAsList().map { it.id }.filter { it != 0L }.toSet() == observed,
                    ) {
                        "Observed history memberships changed"
                    }
                }
                val identity = mutation.identity
                if (mutation.observedCategoryLifetimes != null) {
                    require(
                        syncQueries.legacyHistoryIdentityBlocked(
                            identity.sourceId,
                            ItemKey("fingerprint", identity.url).urlHash,
                        ).executeAsOne() == 0L,
                    ) { "A previously enrolled history identity cannot use legacy persistence" }
                }
                identity.editionGeneration?.let {
                    require(
                        syncIncorporationQueries.generation("edition", identity.editionId).executeAsOneOrNull() == it,
                    ) {
                        "Secondary parent lifetime changed"
                    }
                }
                identity.itemGeneration?.let {
                    require(syncIncorporationQueries.generation("item", identity.itemId).executeAsOneOrNull() == it) {
                        "Secondary item lifetime changed"
                    }
                }
                val addedAt = mutation.favoriteAddedAtUtcMs
                require(addedAt == null || mutation.favorite == true && addedAt >= 0) {
                    "Invalid local favorite metadata"
                }
                require(syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId).isEmpty()) {
                    "An enrolled edition cannot use the legacy secondary writer"
                }
                val parent = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
                require(parent.source_id == identity.sourceId && parent.remote_url == identity.url) {
                    "Secondary parent identity changed"
                }
                if (identity.itemId != -1L) {
                    require(syncQueries.getBindingSnapshotsForLocal("item", identity.itemId).isEmpty()) {
                        "An enrolled item cannot use the legacy secondary writer"
                    }
                    val child = requireNotNull(episodeQueries.getEpisodeById(identity.itemId).executeAsOneOrNull())
                    require(child.anime_id == identity.editionId && child.remote_url == identity.itemUrl) {
                        "Secondary item identity changed"
                    }
                } else {
                    require(mutation.completion == null && mutation.bookmark == null && mutation.filler == null)
                }
                val isLocalOnly = identity.sourceId == 0L
                mutation.localMembershipSnapshot?.let { observed ->
                    require(observed.identity == identity && !observed.parentPreviouslyBound) {
                        "An observed enrolled parent cannot use legacy membership persistence"
                    }
                    val selected = mutation.memberships.orEmpty().filter { it != 0L }
                    require(
                        selected.all {
                            it in observed.categoryIds && (isLocalOnly || it !in observed.boundCategoryIds)
                        },
                    ) {
                        "An observed enrolled or unknown category cannot use legacy membership persistence"
                    }
                    require(
                        observed.boundCategoryIds.all {
                            syncOrganizationQueries.getCategoryOwners(it).executeAsList().isNotEmpty()
                        },
                    ) { "Observed category ownership changed" }
                }
                mutation.memberships.orEmpty().filter { it != 0L }.forEach { categoryId ->
                    if (!isLocalOnly) {
                        require(syncOrganizationQueries.getCategoryOwners(categoryId).executeAsList().isEmpty()) {
                            "An enrolled category cannot use the legacy secondary writer"
                        }
                    }
                    require(categoryQueries.getCategory(categoryId).executeAsOneOrNull() != null) {
                        "Secondary category is missing"
                    }
                }
            }
            check(isCurrent()) { "Secondary view has expired" }
            mutations.forEach { mutation ->
                val identity = mutation.identity
                mutation.completion?.let {
                    syncQueries.projectCompletion(it, identity.itemId)
                    if (!it) syncQueries.projectPosition(0, identity.itemId)
                }
                mutation.bookmark?.let { syncQueries.projectBookmark(it, identity.itemId) }
                mutation.filler?.let { syncQueries.projectFiller(it, identity.itemId) }
                mutation.favorite?.let { value ->
                    val addedAt = mutation.favoriteAddedAtUtcMs
                    if (addedAt != null) {
                        syncQueries.projectLocalFavorite(value, addedAt, identity.editionId)
                    } else {
                        syncQueries.projectFavorite(value, identity.editionId)
                    }
                }
                mutation.memberships?.let { categories ->
                    anime_categoryQueries.deleteAnimeCategoryByAnimeId(identity.editionId)
                    categories.filter { it != 0L }.forEach { anime_categoryQueries.insert(identity.editionId, it) }
                }
            }
            check(isCurrent()) { "Secondary view has expired" }
        }
    }
}
