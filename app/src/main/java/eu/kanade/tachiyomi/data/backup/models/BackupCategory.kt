package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import tachiyomi.domain.category.model.Category

@Serializable
class BackupCategory(
    @ProtoNumber(1) var name: String,
    @ProtoNumber(2) var order: Long = 0,
    @ProtoNumber(3) var id: Long = 0,
    // @ProtoNumber(3) val updateInterval: Int = 0, 1.x value not used in 0.x
    // Bump by 100 to specify this is a 0.x value
    @ProtoNumber(100) var flags: Long = 0,
    @ProtoNumber(101) var hidden: Boolean? = null,
) {
    fun toCategory(id: Long) = Category(
        id = id,
        name = this@BackupCategory.name,
        flags = this@BackupCategory.flags,
        order = this@BackupCategory.order,
        hidden = this@BackupCategory.hidden ?: false,
    )
}

val backupCategoryMapper = { category: Category ->
    BackupCategory(
        id = category.id,
        name = category.name,
        order = category.order,
        flags = category.flags,
        hidden = category.hidden,
    )
}

internal class BackupCategoryLayout(source: List<BackupCategory>) {
    // The portable format stores membership references in the order field.
    val categories = source.sortedWith(compareBy(BackupCategory::order, BackupCategory::name, BackupCategory::id))
        .let { ordered ->
            if (ordered.distinctBy { it.order }.size == ordered.size) {
                ordered
            } else {
                ordered.mapIndexed { order, category ->
                    BackupCategory(category.name, order.toLong(), category.id, category.flags, category.hidden)
                }
            }
        }
    val ordersById = categories.associate { it.id to it.order }

    init {
        require(ordersById.size == categories.size)
    }

    fun orders(ids: List<Long>): List<Long> = ids.mapNotNull(ordersById::get).distinct().sorted()
}
