package eu.kanade.tachiyomi.data.notification

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.NotificationNavigation
import eu.kanade.domain.sync.showNotificationActionBlocked
import eu.kanade.tachiyomi.core.common.Constants
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class NotificationNavigationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (savedInstanceState != null ||
            uri?.scheme != "aniyomi" ||
            uri.host != "secondary-navigation" ||
            uri.pathSegments.size != 1 ||
            uri.query != null ||
            uri.fragment != null
        ) {
            showNotificationActionBlocked()
            finish()
            return
        }
        val token = uri.lastPathSegment
        val action = intent.action
        lifecycleScope.launch {
            try {
                val opened = withContext(Dispatchers.IO) {
                    NotificationNavigation.dispatch(token, action) { origin ->
                        withContext(Dispatchers.Main.immediate) main@{
                            val selection = origin.selection ?: return@main false
                            NotificationNavigation.handoff(origin, isAlive = { !isFinishing && !isDestroyed }) {
                                val identity = selection.identities.single()
                                val target = if (action == NotificationNavigation.OPEN_ITEM) {
                                    when (origin.stack) {
                                        Stack.MANGA -> ReaderActivity.newIntent(
                                            this@NotificationNavigationActivity,
                                            origin.parentId,
                                            identity.itemId,
                                        )
                                        Stack.ANIME -> PlayerActivity.newIntent(
                                            this@NotificationNavigationActivity,
                                            origin.parentId,
                                            identity.itemId,
                                        )
                                    }
                                } else {
                                    val manga = origin.stack == Stack.MANGA
                                    val type = if (manga) LibraryUpdateType.MANGA else LibraryUpdateType.ANIME
                                    Intent(this@NotificationNavigationActivity, MainActivity::class.java)
                                        .setAction(if (manga) Constants.SHORTCUT_MANGA else Constants.SHORTCUT_ANIME)
                                        .putExtra(
                                            if (manga) Constants.MANGA_EXTRA else Constants.ANIME_EXTRA,
                                            origin.parentId,
                                        )
                                        .putExtra("notificationId", origin.parentId.hashCode())
                                        .putExtra("notificationTag", type.notificationTag(origin.parentId))
                                        .putExtra("groupId", origin.groupId)
                                }
                                startActivity(target.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                                true
                            }
                        }
                    }
                }
                if (!opened) {
                    if (action == NotificationNavigation.OPEN_TITLE &&
                        !isFinishing &&
                        !isDestroyed &&
                        !ContentPrivacyBoundary.isChanging &&
                        !Injekt.get<BasePreferences>().incognitoMode().get()
                    ) {
                        startActivity(
                            Intent(this@NotificationNavigationActivity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        )
                    }
                    showNotificationActionBlocked()
                }
            } catch (_: Exception) {
                showNotificationActionBlocked()
            } finally {
                finish()
            }
        }
    }
}
