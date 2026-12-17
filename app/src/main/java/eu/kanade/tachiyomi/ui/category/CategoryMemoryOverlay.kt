package eu.kanade.tachiyomi.ui.category

import tachiyomi.domain.category.model.Category

/** Only fields deliberately changed in this view overlay the current public rows. */
class CategoryMemoryOverlay {
    private val created = mutableMapOf<Long, Category>()
    private val names = mutableMapOf<Long, String>()
    private val hidden = mutableMapOf<Long, Boolean>()
    private val removed = mutableSetOf<Long>()
    private var order: List<Long>? = null
    private var nextId = -1L

    fun create(name: String) {
        val id = nextId--
        created[id] = Category(id, name, Long.MAX_VALUE, 0, false)
    }

    fun rename(id: Long, name: String) {
        if (id != 0L) names[id] = name
    }

    fun delete(id: Long) {
        if (id != 0L) removed += id
    }

    fun hide(id: Long, value: Boolean) {
        if (id != 0L) hidden[id] = value
    }

    fun reorder(ids: List<Long>) {
        order = ids.filter { it != 0L }
    }

    fun project(public: List<Category>): List<Category> {
        val live = public.map { it.id }.toSet() + created.keys
        names.keys.retainAll(live)
        hidden.keys.retainAll(live)
        removed.retainAll(live)
        val rows = (public + created.values).filter { it.id != 0L && it.id !in removed }.map {
            it.copy(name = names[it.id] ?: it.name, hidden = hidden[it.id] ?: it.hidden)
        }
        val indices = order?.withIndex()?.associate { it.value to it.index }.orEmpty()
        return rows.sortedWith(compareBy<Category> { indices[it.id] ?: Int.MAX_VALUE }.thenBy { it.order })
    }

    fun clear() {
        created.clear()
        names.clear()
        hidden.clear()
        removed.clear()
        order = null
    }
}
