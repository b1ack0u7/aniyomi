package eu.kanade.domain.sync

/** Reference equality keeps equal-looking replacement observations visible to Compose and StateFlow. */
class BrowseResult<T>(val entry: T)
