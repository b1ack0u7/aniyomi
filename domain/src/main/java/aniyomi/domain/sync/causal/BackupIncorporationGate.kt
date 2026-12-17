package aniyomi.domain.sync.causal

/** The legacy backup importer has no sync preview or association context yet. */
class BackupIncorporationGate {
    private val generation = ContentSessions.providerGeneration

    fun requireLegacy() {
        check(ContentSessions.provider == null && ContentSessions.providerGeneration == generation) {
            "Backup incorporation requires preview while sync is installed"
        }
    }
}
