package eu.kanade.tachiyomi.ui.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

internal fun showMissingIncorporatedSource(context: Context, sourceName: String) {
    Handler(Looper.getMainLooper()).post {
        context.toast(context.stringResource(MR.strings.source_not_installed, sourceName))
    }
}
