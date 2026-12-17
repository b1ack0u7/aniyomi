package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import tachiyomi.core.common.preference.Preference

internal fun <T> Preference<T>.withContentPrivacyBoundary(onChanging: () -> Unit = {}): Preference<T> {
    val delegate = this
    return object : Preference<T> by delegate {
        override fun set(value: T) {
            if (value == delegate.get()) {
                delegate.set(value)
            } else {
                ContentPrivacyBoundary.change {
                    onChanging()
                    delegate.set(value)
                }
            }
        }

        override fun delete() {
            if (delegate.get() == delegate.defaultValue()) {
                delegate.delete()
            } else {
                ContentPrivacyBoundary.change {
                    onChanging()
                    delegate.delete()
                }
            }
        }
    }
}
