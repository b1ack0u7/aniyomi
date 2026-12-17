package tachiyomi.domain.category.model

import java.io.Serializable

data class Category(
    val id: Long,
    val name: String,
    val order: Long,
    val flags: Long,
    val hidden: Boolean,
    @Transient val referenceIdentity: String? = null,
) : Serializable {

    val isSystemCategory: Boolean = id == UNCATEGORIZED_ID

    companion object {
        // Existing serialized screen arguments remain readable; lifetime proofs never survive serialization.
        private const val serialVersionUID = -1819100668531565676L
        const val UNCATEGORIZED_ID = 0L
    }
}
