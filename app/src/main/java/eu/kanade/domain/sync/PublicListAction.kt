package eu.kanade.domain.sync

/** A public secondary callback cannot adopt a newer view or a private origin. */
class PublicListAction(
    val context: SecondaryContentContext,
    private val selection: SecondaryContentContext.Selection,
) {
    val isCurrent: Boolean get() = !selection.isPrivate && context.current(selection)
    suspend fun validate(): Boolean = isCurrent && context.validate(selection) && isCurrent
}
