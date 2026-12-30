package com.yyh.aimeeting

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aimeeting.cloudv2.CloudV2Root
import com.yyh.aimeeting.cloudv2.CloudV2ViewModel
import com.yyh.aimeeting.meeting.MeetingNotification
import com.yyh.aimeeting.meeting.MeetingRepository
import com.yyh.aimeeting.ui.meeting.MeetingDetailScreen
import com.yyh.aimeeting.ui.meeting.MeetingHomeScreen
import com.yyh.aimeeting.ui.meeting.MeetingSessionScreen
import com.yyh.aimeeting.ui.theme.AiMeetingTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private val navigationIntents = MutableStateFlow<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        navigationIntents.value = consumeNavigationIntent(intent)
        setContent {
            AiMeetingTheme {
                if (BuildConfig.APP_EDITION == "cloud") {
                    val cloudViewModel: CloudV2ViewModel = viewModel()
                    CloudV2Root(viewModel = cloudViewModel)
                    return@AiMeetingTheme
                }
                val snackbarHostState = remember { SnackbarHostState() }
                var route by rememberSaveable { mutableStateOf(ROUTE_HOME) }
                val navigationIntent by navigationIntents.collectAsStateWithLifecycle()

                LaunchedEffect(navigationIntent) {
                    val target = navigationTarget(navigationIntent) ?: return@LaunchedEffect
                    route = target
                    navigationIntents.value = null
                }

                BackHandler(enabled = route != ROUTE_HOME) {
                    route = ROUTE_HOME
                }

                when {
                    route == ROUTE_MEETING_SESSION ||
                        route.startsWith(ROUTE_MEETING_SESSION_PREFIX) -> {
                        val meetingId = route
                            .removePrefix(ROUTE_MEETING_SESSION_PREFIX)
                            .takeIf { route != ROUTE_MEETING_SESSION }
                        MeetingSessionScreen(
                            meetingId = meetingId,
                            onBack = { route = ROUTE_HOME },
                            onOpenDetail = { id -> route = meetingDetailRoute(id) },
                        )
                    }

                    route.startsWith(ROUTE_MEETING_DETAIL_PREFIX) -> {
                        val meetingId = route.removePrefix(ROUTE_MEETING_DETAIL_PREFIX)
                        MeetingDetailScreen(
                            meetingId = meetingId,
                            snackbarHostState = snackbarHostState,
                            onBack = { route = ROUTE_HOME },
                        )
                    }

                    else -> MeetingHomeScreen(
                        snackbarHostState = snackbarHostState,
                        onOpenSession = { meetingId ->
                            route = if (meetingId.isNullOrBlank()) {
                                ROUTE_MEETING_SESSION
                            } else {
                                meetingSessionRoute(meetingId)
                            }
                        },
                        onOpenDetail = { meetingId -> route = meetingDetailRoute(meetingId) },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        navigationIntents.value = consumeNavigationIntent(intent)
        setIntent(intent)
    }

    private fun consumeNavigationIntent(intent: Intent): Intent {
        val copy = Intent(intent)
        intent.removeExtra(MeetingNotification.EXTRA_MEETING_ID)
        intent.removeExtra(MeetingNotification.EXTRA_OPEN_MODE)
        return copy
    }

    private fun navigationTarget(intent: Intent?): String? {
        if (intent == null) return null
        val meetingId = intent.getStringExtra(MeetingNotification.EXTRA_MEETING_ID)
        if (meetingId.isNullOrBlank() || !MeetingRepository.isValidMeetingId(meetingId)) {
            return null
        }
        return when (intent.getStringExtra(MeetingNotification.EXTRA_OPEN_MODE)) {
            OPEN_MODE_DETAIL -> meetingDetailRoute(meetingId)
            else -> meetingSessionRoute(meetingId)
        }
    }

    private companion object {
        const val ROUTE_HOME = "home"
        const val ROUTE_MEETING_SESSION = "meeting_session"
        const val ROUTE_MEETING_SESSION_PREFIX = "meeting_session/"
        const val ROUTE_MEETING_DETAIL_PREFIX = "meeting_detail/"
        const val OPEN_MODE_DETAIL = "detail"

        fun meetingSessionRoute(meetingId: String): String =
            "$ROUTE_MEETING_SESSION_PREFIX$meetingId"

        fun meetingDetailRoute(meetingId: String): String =
            "$ROUTE_MEETING_DETAIL_PREFIX$meetingId"
    }
}
